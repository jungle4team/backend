# backend

[DB 설계와 ERD](docs/database.md) · [환경변수와 오류 응답](docs/runtime.md)

## API 명세 작성 규칙

1. 구현 전에 Notion의 **4팀 주식 투자 플랫폼 · API 명세**에서 작성 양식을 선택한다. 한 행에 요청 또는 이벤트 하나를 등록하고 담당자, 상태, 인증 조건을 적는다.
2. 요청·응답 예시에는 가상 데이터만 쓴다. 필드별 타입, 필수 여부, 단위, 오류 코드, 재시도 조건을 기록한다. 실제 계좌번호, 앱키, 토큰은 넣지 않는다.
3. 구현 후 로컬 Swagger에서 요청과 응답을 확인한다. 형식이 바뀌면 Notion과 관련 PR에 변경 내용을 남기고 영향을 받는 팀원에게 공유한다.

| 구분 | 작성 기준 |
| --- | --- |
| REST | 브라우저 → Spring. HTTP 메서드와 경로, 파라미터, 본문, 성공·실패 상태를 명시한다 |
| WebSocket | 구독·해제·수신 이벤트를 구분한다. 방향, 메시지 예시, 사용자별 구독 범위와 재연결 동작을 적는다 |
| AI 서버 | Spring → FastAPI. 호출 경로, 입출력, 제한 시간, 실패 시 동작을 적는다. 주문은 초안까지만 허용한다 |

### REST 규칙

- 기본 경로는 `/api`다. 리소스는 복수형을 쓰고 여러 단어는 하이픈으로 연결한다. 예시 경로는 `/api/price-alerts/{alertId}`다.
- JSON 필드는 camelCase로 쓴다. 시각은 시간대가 있는 ISO 8601 형식으로 전달한다. 예시는 `2026-12-24T09:00:00+09:00`이다.
- 성공 시 응답 DTO를 그대로 반환한다. 본문이 없는 성공은 204로 처리한다. 실패는 [공통 오류 응답](docs/runtime.md#mvc-오류-응답)을 따른다.
- 로그인 병합 후 보호된 API는 세션 쿠키를 사용한다. 변경 요청에는 `X-CSRF-TOKEN`을 보낸다. 인증 필터의 401·403은 본문이 없을 수 있다.
- 컨트롤러에 `@Operation(summary = "서버 상태 확인", tags = "공통")`처럼 기능과 도메인을 적고, 응답 필드는 구체적인 DTO로 선언한다.

### Swagger 실행

PostgreSQL을 켜고 backend 폴더에서 `./gradlew bootRun --args='--spring.profiles.active=local'`을 실행한다.

- [Swagger UI](http://localhost:8080/swagger-ui/index.html)에서 등록된 Spring MVC API를 확인한다. 화면에서 실행 가능한 메서드는 GET, HEAD, OPTIONS로 제한한다.
- [OpenAPI JSON](http://localhost:8080/v3/api-docs)을 도구로 가져올 수 있다. 포트를 바꿨다면 URL도 맞춘다.
- 기본 및 운영 프로필에서는 문서가 꺼져 있다. WebSocket 이벤트와 FastAPI 명세는 이 화면에 자동 등록되지 않는다.

## 개발 환경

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

## 패키지 간 협업 규칙

- 한투 응답 이름(`stck_prpr` 등)은 `kis` 밖으로 내보내지 않는다. `currentPrice`처럼 바꿔서 넘긴다.
- 다른 패키지를 쓸 때는 서비스만 부른다. 남의 테이블은 직접 조회하지 않는다.
- `order`는 `account`를 부를 수 있지만 `account`는 `order`를 부르지 않는다.
- `order`는 `alert`를 부르지 않고 "체결됨" 이벤트를 내보낸다. AI 서버도 부르지 않는다.

## 회원 ID 규칙

| 위치 | 이름과 타입 |
| --- | --- |
| 회원 테이블 기본 키 | `users.id` · PostgreSQL `BIGINT` |
| 회원을 참조하는 컬럼 | `user_id BIGINT REFERENCES users(id)` |
| Java 서비스와 DTO | `Long userId` |
| JSON | `userId` · 숫자 |

- `auth`가 `users`를 관리한다. 소셜 계정의 `(provider, provider_user_id)`는 회원을 찾는 데만 사용한다. 다른 패키지에는 내부 회원 ID를 전달한다.
- 내 계좌·주문·알림을 처리할 때는 서버가 인증된 세션에서 회원을 확인한다. 요청 본문의 `userId`를 권한 판단에 사용하지 않는다. 개별 주문을 조회하거나 변경할 때도 해당 회원의 주문인지 확인한다.

## Flyway 마이그레이션 순서

경로는 `src/main/resources/db/migration/`이다. 모든 패키지가 하나의 버전 순서를 공유한다.

| 버전 | 담당 | 용도 |
| --- | --- | --- |
| `V1` | 동연 · `auth` | `V1__create_users.sql` 예약. 로그인 PR에서 회원 테이블 생성 |
| `V2`부터 | 각 기능 담당자 | 병합 순서에 맞춰 다음 번호 사용 |

1. **작업 시작** — 최신 `develop`과 열린 PR에서 사용 중인 번호를 확인한다. PR 설명에 버전, 파일명, 선행 PR을 적는다. 예를 들어 `V2__create_orders.sql`은 파일명 예시이며 주문 기능에 예약된 번호는 아니다.
2. **병합 순서** — `V1`을 먼저 병합하고 이후에도 낮은 번호부터 적용한다. 회원 테이블을 참조하는 작업은 로그인 PR을 선행 PR로 표시한다. 높은 번호를 먼저 적용한 DB에서는 뒤늦게 추가한 낮은 버전이 자동 적용되지 않을 수 있다.
3. **번호 충돌** — 병합 직전에 `develop`을 다시 반영한다. 같은 번호가 있으면 뒤에 병합할 PR에서 공유 DB에 아직 적용되지 않은 파일만 다음 번호로 변경한다. 설명이 달라도 번호가 같으면 충돌한다.
4. **검증** — 빈 PostgreSQL DB에서 `./gradlew build`로 전체 적용을 확인한다. 이미 병합했거나 공유 DB에 적용한 파일은 수정·삭제·재번호 지정하지 않는다. 변경 사항은 새 버전의 SQL 파일로 추가한다.
