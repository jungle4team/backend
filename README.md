# backend

Java 21, Spring Boot 4.2, PostgreSQL

```bash
# backend와 infra를 같은 상위 폴더에 클론한 뒤 backend에서 실행
docker compose -f ../infra/compose.yml up -d --wait
./gradlew bootRun     # http://localhost:8080
./gradlew build       # 테스트까지. PostgreSQL이 켜져 있어야 한다
```

JDK 21이 없으면 DB를 띄운 후 backend 폴더에서 아래 명령으로 실행한다.
테스트할 때는 마지막 `bootRun`을 `build`로 바꾼다.

```bash
docker run --rm --network infra_default -p 127.0.0.1:8080:8080 \
  -e DB_URL=jdbc:postgresql://postgres:5432/stock \
  -v "$PWD:/app" -v stock-gradle:/root/.gradle -w /app \
  eclipse-temurin:21-jdk ./gradlew --no-daemon bootRun
```

## 로그인 개발 시작

- `GET /api/health`로 기동을 확인한다. 프론트에서는 Vite 프록시를 통해 상대 경로 `/api/...`를 호출한다.
- `auth`에서 요청 DTO에 Jakarta Validation 제약을 지정하고 컨트롤러에 `@Valid @RequestBody`를 사용한다.
- 공통 `PasswordEncoder`를 주입한다. 가입 시 `encode(raw)` 결과를 접두사까지 그대로 저장하고 로그인 시 `matches(raw, stored)`로 검증한다. 비밀번호 원문과 해시는 응답이나 로그에 남기지 않는다.
- 회원 테이블은 `src/main/resources/db/migration`에 다음 빈 버전으로 추가한다. 로컬 기본 DB는 `localhost:5432/stock`이며 계정과 비밀번호는 모두 `stock`이다.
- 현재는 비밀번호 해시만 제공한다. 로그인 API, 세션 또는 토큰 발급, 보호 경로에 대한 접근 제어는 auth 작업에서 추가한다.

## 담당 범위

| 패키지 | 담당 | 내용 |
| --- | --- | --- |
| `kis` | 민희 | 한국투자증권 API 호출만. 토큰, 실시간 접속키, 호출 제한. 한투 응답 이름은 이 폴더 밖으로 내보내지 않는다 |
| `market` | 민희 | 현재가, 봉, 호가, 수급. 종목 검색·관심 종목은 동연, 재무·기업 개요는 민서 |
| `order` | 민희 | 주문 검사, 제출, 취소, 예약. 주문 내역은 동연. AI 서버와 alert를 직접 부르지 않는다 |
| `alert` | 민희 | 체결·가격 알림, 알림함. 텔레그램·웹 푸시 발송은 동연 |
| `auth` | 동연 | 가입, 로그인, 앱키 저장 |
| `account` | 동연 | 잔고, 총자산 |
| `analysis` | 동연 | 내 분석, 구매 이유 점검 |
| `activity` | 동연 | 행동 로그 |
| `screener` | 동연 | 조건검색 |
| `briefing` | 민서 | 시장 지표, 순위, 이슈 카드 |
| `agent` | 민서 | 대화창 요청을 AI 서버로 넘기기 |
| `workspace` | 명준 | 내 탭 저장 |
| `common` | 공통 | 상태 확인, 공통 설정 |

지금은 폴더만 있다. 필요한 라이브러리와 안쪽 구조는 담당자가 넣는다.

## 규칙

- 한투 응답 이름(`stck_prpr` 등)은 `kis` 밖으로 내보내지 않는다. `currentPrice`처럼 바꿔서 넘긴다.
- 다른 패키지를 쓸 때는 서비스만 부른다. 남의 테이블은 직접 조회하지 않는다.
- `order`는 `account`를 부를 수 있지만 `account`는 `order`를 부르지 않는다.
- `order`는 `alert`를 부르지 않고 "체결됨" 이벤트를 내보낸다. AI 서버도 부르지 않는다.
- 테이블은 `db/migration`에 `V1__설명.sql`처럼 번호를 붙인 새 파일로 바꾼다. 이미 올린 파일은 고치지 않는다.
