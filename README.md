# backend

[DB 설계와 ERD](docs/database.md) · [환경변수와 오류 응답](docs/runtime.md)

Java 21, Spring Boot 4.2, PostgreSQL

```bash
# infra 레포에서 docker compose up -d 를 먼저 한다
./gradlew bootRun     # http://localhost:8080
./gradlew build       # 테스트까지. PostgreSQL이 켜져 있어야 한다
```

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
