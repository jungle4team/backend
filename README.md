# backend

[DB 설계와 ERD](docs/database.md) · [환경변수와 오류 응답](docs/runtime.md) · [다중 종목·시장 구독](docs/market-subscriptions.md) · [실시간 시세 복구](docs/market-recovery.md) · [가상 주문과 잔고 계약](docs/virtual-order-contract.md) · [브리핑 뉴스·공시 조회](docs/briefing-news.md)

[운영 프로필·배포 및 주문 복구](docs/production-runtime.md) · [로컬 시연](docs/local-web.md)

## 협업 기준

- [팀 기능명세서](https://app.notion.com/p/43fc061d38508015b7fbed7085b4188b)에서 사용자 흐름과 기능 범위를 관리한다. 로그인 방식이나 온보딩 순서가 바뀌면 이 페이지를 갱신한다.
- 레포에는 모듈별 책임과 공통 규격을 남긴다. 요청·응답 변경은 구현과 Swagger에 함께 반영하고 PR에서 영향을 받는 호출 측을 명시한다.
- [공통 응답 예시](docs/runtime.md#rest-응답)와 [ERD](docs/database.md)는 각각 통신 형식과 데이터 관계를 확인할 때 사용한다.

## MVC 패키지 구조

도메인을 먼저 나누고 필요한 계층만 추가한다. Spring은 JSON을 반환하고 화면은 React가 담당한다.

```text
com.stock.api
├── common
│   ├── config       OpenApiConfig
│   ├── controller   HealthController
│   ├── exception    ApiExceptionHandler
│   └── response     ApiResponse<T>, ApiError
├── order            아래는 기능 구현 시 사용할 구조 예시
│   ├── controller   OrderController
│   ├── service      OrderService
│   ├── repository   OrderRepository
│   ├── entity       Order
│   ├── dto
│   │   ├── request  OrderCreateRequest
│   │   └── response OrderResponse
│   └── event        OrderFilledEvent
└── kis              client, dto, config, websocket
```

기존 브랜치에서 `common.ApiResponse`를 사용했다면 import를 `com.stock.api.common.response.ApiResponse`로 변경한다. HTTP 응답 형식은 그대로 유지한다.

| 계층 | 책임 |
| --- | --- |
| Controller | 경로와 HTTP 상태 지정, `@Valid` 요청 검증, 서비스 호출, 성공 응답 포장. Repository 직접 호출 금지 |
| Service | 업무 규칙과 권한 검사, 트랜잭션, 응답 DTO 변환. 조회 전용 작업은 `@Transactional(readOnly = true)` 권장 |
| Repository | 해당 도메인의 DB 조회·저장. 다른 도메인은 공개된 Service를 통해 접근 |
| Entity | JPA 테이블 매핑과 상태 관리. API 응답으로 직접 반환하지 않음 |
| DTO | 요청과 응답을 분리하고 불변 값은 Java `record` 사용 권장 |
| Event | 도메인 사이에서 발생한 사실 전달. 예를 들어 주문 체결 후 알림 처리 |
| Client | 외부 API 요청과 응답 변환. 한투 연동은 `kis` 안에서 처리 |

생성자로 의존성을 주입한다. 구현이 하나인 서비스는 구체 클래스로 시작한다. 공통 예외 응답은 `ApiExceptionHandler`가 처리한다. 외부 API를 호출할 때는 DB 트랜잭션을 불필요하게 오래 유지하지 않는다.

### 예시 도메인 · 종목 태그

[등록·조회 예제](src/test/java/com/stock/example/tag)는 테스트 전용이다. 기능을 개발할 때는 `src/main/java/com/stock/api/{도메인}` 아래에 필요한 클래스만 만들고, 실제 테이블은 Flyway 마이그레이션으로 추가한다.

1. [TagController](src/test/java/com/stock/example/tag/controller/TagController.java)가 [TagCreateRequest](src/test/java/com/stock/example/tag/dto/request/TagCreateRequest.java)의 공백과 최대 길이를 검사한다.
2. [TagService](src/test/java/com/stock/example/tag/service/TagService.java)가 이름을 정리하고 [TagRepository](src/test/java/com/stock/example/tag/repository/TagRepository.java)를 통해 [Tag](src/test/java/com/stock/example/tag/entity/Tag.java)를 저장한다.
3. [TagResponse](src/test/java/com/stock/example/tag/dto/response/TagResponse.java)로 변환한 결과를 컨트롤러가 `ApiResponse<T>`에 담아 반환한다.

| 예시 요청 | 결과 |
| --- | --- |
| `POST /api/tags` · `{"name":" 반도체 "}` | 201 · `{"data":{"id":1,"name":"반도체"}}` |
| `GET /api/tags/1` | 200 · 저장된 태그 |
| 공백 이름으로 등록 | 400 · `VALIDATION_FAILED` |
| 없는 ID 조회 | 404 · `NOT_FOUND` |

PostgreSQL을 켜고 backend 폴더에서 [TagMvcTests](src/test/java/com/stock/example/tag/TagMvcTests.java)를 실행한다.

```bash
./gradlew test --tests 'com.stock.example.tag.TagMvcTests'
```

테스트마다 PostgreSQL 임시 테이블을 만들고 트랜잭션을 롤백한다. 예시의 필터 비활성화와 스키마 검증 제외는 테스트에만 적용된다. 일반 실행과 Swagger에는 `/api/tags`가 등록되지 않는다.

## API 명세 작성 규칙

실제 요청·응답은 Swagger에서 확인한다. 예시에는 가상 데이터만 쓰고 실제 계좌번호, 키, 토큰은 넣지 않는다.

| 구분 | 작성 기준 |
| --- | --- |
| REST | 브라우저 → Spring. HTTP 메서드와 경로, 파라미터, 본문, 성공·실패 상태를 명시한다 |
| WebSocket | 구독·해제·수신 이벤트를 구분한다. 방향, 메시지 예시, 사용자별 구독 범위와 재연결 동작을 적는다 |
| AI 서버 | Spring → FastAPI. 호출 경로, 입출력, 제한 시간, 실패 시 동작을 적는다. 주문은 초안까지만 허용한다 |

### REST 규칙

- 기본 경로는 `/api`다. 리소스는 복수형을 쓰고 여러 단어는 하이픈으로 연결한다. 예시 경로는 `/api/price-alerts/{alertId}`다.
- JSON 필드는 camelCase로 쓴다. 시각은 시간대가 있는 ISO 8601 형식으로 전달한다. 예시는 `2026-12-24T09:00:00+09:00`이다.
- JSON 성공 본문은 공통 타입 `ApiResponse<T>`로 한 번만 감싼다. 본문이 없는 성공은 204로 처리한다. 실패는 [공통 오류 응답](docs/runtime.md#mvc-오류-응답)을 따른다.
- 보호된 API는 세션 쿠키를 사용한다. 변경 요청에는 `GET /api/auth/me`에서 받은 `X-CSRF-TOKEN`을 보낸다. 인증 필터의 401·403은 본문이 없을 수 있다.
- 컨트롤러에 `@Operation(summary = "서버 상태 확인", tags = "공통")`처럼 기능과 도메인을 적고, 응답 필드는 구체적인 DTO로 선언한다.

### 국내 종목 검색과 관심종목

- [관심종목 API](docs/watchlists.md)는 로그인한 회원의 목록을 조회하고 종목 검색 결과의 `id`로 추가·삭제한다. 한투 계좌 연결은 필요 없다.
- `GET /api/stocks?query=삼성전자`, `GET /api/stocks?stockType=ETF&limit=20&offset=0`으로 활성 종목을 검색한다. `market`, `stockType`, `sectorCode` 필터를 조합할 수 있다. [요청·응답 및 갱신 규칙](docs/stocks.md)을 참고한다.
- 최초 실행 시 한투의 공개 코스피·코스닥 마스터를 내려받아 일반 종목 섹터 자료와 [ETF 분류표](docs/stocks.md#etf-분류표)를 PostgreSQL에 저장한다. 매일 한국 시간 07시에 갱신한다. 검색 요청은 DB만 조회하며 로그인·개인 키가 필요 없다.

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

## 구글 로그인과 회원 등록

- `GET /api/health`로 기동을 확인한다. 프론트에서는 Vite 프록시를 통해 상대 경로 `/api/...`를 호출한다.
- `auth`에서 요청 DTO에 Jakarta Validation 제약을 지정하고 컨트롤러에 `@Valid @RequestBody`를 사용한다.
- `auth`의 `SocialUserService.findOrCreateGoogleUserId`는 검증된 구글 ID 토큰의 `sub`로 회원을 찾는다. 처음이면 회원을 등록하고 이후에는 같은 내부 회원 ID를 반환한다. 클라이언트가 보낸 식별자를 직접 전달하지 않는다.
- [구글 로그인 설정과 API](docs/google-login.md)를 참고해 `local,google` 또는 `prod,google`로 실행한다. 프론트의 Google 버튼은 `/oauth2/authorization/google`로 이동한다.
- [마이그레이션 순서](#flyway-마이그레이션-순서)에 따라 V13과 V14를 적용한다. 최초 운영 배포에는 HTTPS 콜백과 `TERMS_VERSION=v1.0`을 설정한다. `GET /api/auth/me`의 `termsVersion`에 맞는 약관을 보여 주고 `POST /api/auth/signup`으로 동의와 프로필을 저장한다.

## 공용 시세와 개인 거래

[운영 프로필](docs/production-runtime.md)은 키움 KRX 시세와 한투 개인 계좌를 분리한다. Windows 수집기 전송 어댑터는 아직 제공하지 않는다. 기본 설정에서는 시세 수신과 실전 주문 전송이 꺼져 있다. 로컬 한투 시세 설정은 아래와 같다.

## 한투 서버 시세

`local` 프로필에서 [환경설정 예시](.env.example)의 다음 항목을 로컬 `.env`에 설정한다. 시세 공유 권한이 있는 서버 전용 키를 사용하고 실제 키는 커밋하지 않는다.

| 설정 | 기본값 | 용도 |
|---|---|---|
| `market.server.sharing-enabled` | `false` | 공통 REST 시세와 실시간 시세에 서버 인증을 사용하려면 `true`로 바꾼다. |
| `market.server.app-key`, `market.server.app-secret` | 빈 값 | 시세 전용 앱키와 비밀키를 함께 입력한다. |
| `market.websocket.enabled` | `false` | 실시간 차트가 필요하면 `true`로 설정한다. |
| `market.executions.enabled` | `false` | 개인 체결통보를 별도 소켓으로 받는 선택 기능이다. |

공유 설정이 꺼져 있거나 시세 인증 정보가 누락되면 서버 시세 조회가 HTTP 503으로 실패하고 LIVE 구독도 열리지 않는다. 휴장일·현재가를 확인할 수 없어 [실전 주문 전 검사](docs/live-order-guard.md)도 통과할 수 없다. 개인 키로 자동 전환하지 않는다.

**활성 시세 앱키와 개인 앱키가 같으면** 해당 계좌 연결과 개인 토큰이 필요한 조회를 HTTP 403으로 거절하며 개인 체결통보 소켓도 열지 않는다. 개인 계좌를 연결하지 않은 회원도 로그인과 필수 동의를 마치면 시세를 볼 수 있다. [LIVE 구독 한도와 실패 처리](docs/market-websocket.md#live-구독-한도와-실패-처리)를 참고한다.

## 한투 실전계좌 조회

개인 로컬 DB를 사용하는 팀원은 `backend` 폴더에서 한 번 실행한다. JDK 21로 키 파일을 생성하고 `.env`에 경로를 설정한다. 기존 키는 재사용한다.

```sh
java scripts/SetupKisKeys.java
```

- [계좌 설정과 API](docs/accounts.md)에서 로컬 저장 키 설정과 로그인 연동 조건을 확인한다. 기존 모의계좌는 전환하지 않는다. 본인의 실전 인증 정보로 새로 연결한다.
- [기간별 주문·매매 내역과 실현손익](docs/trading-history.md)은 한국 날짜 기준으로 조회한다. 주문별 누적 체결과 증권사의 매매일·종목별 실현손익을 구분한다. 기간·일별·종목별 합계에 매수 대금을 손실로 넣거나 비용을 중복 차감하지 않는다.
- [계좌 연결과 기록 삭제](docs/account-privacy.md)는 `local,google`과 `prod,google`에서 제공한다. 삭제 범위를 안내하고 확인받은 뒤 요청한다.
- [과거 매매 이력 자동 저장](docs/trading-history.md#과거-매매-이력-자동-저장)은 기본적으로 꺼져 있다. `local` 또는 `prod,google`에서 `TRADE_HISTORY_ENABLED=true`로 켜면 연결일 이후의 자료를 순차 수집하고 매일 한국 시각 20시 10분부터 최근 7일의 정정 여부를 확인한다. 연결일 전 자료는 과거 1년 선택 동의가 필요하다. 개인 계좌 인증으로 실제 한투 조회가 발생한다.
- 잔고와 매매 가능량은 개인 인증을 사용하고, 현재가는 서버 시세 인증으로 조회한다. [공통 REST 인증 클라이언트](docs/accounts.md#공통-rest-인증-클라이언트)가 요청별 인증을 구분한다. 시세를 설정해도 실전 주문 전송은 기본 비활성 상태다.
- `local,google`과 `prod,google`에서 본인 계좌의 잔고·총자산·종목별 비중, 당일 주문 내역과 종목별 매매 가능량을 조회한다. 구글 세션과 필수 동의가 연결되기 전에는 보호된 요청이 거부된다.
- [매수 이유](docs/buy-reasons.md)는 체결을 확인한 매수 원주문마다 하나씩 작성할 수 있다. 최초 작성과 수정 이력을 횟수 제한 없이 보관하고 최신순으로 10개씩 조회한다. 개인 계좌와 녹화 시연은 별도 원장과 스키마를 쓴다.
- [보유 종목 조건검색](docs/holding-screen.md)은 시가총액·전일 대비 등락률·누적 거래대금으로 보유 종목을 걸러낸다. 결과에서 원천 시세 시각과 서버 조회 시각을 구분한다.
- [목표 평단](docs/accounts.md#목표-평단-계산)과 [포트폴리오 비중 비교](docs/portfolio.md)는 조회한 잔고를 기준으로 계산한다. 추가 매수를 가정해도 계좌 잔고와 주문 내역은 바뀌지 않는다.
- [매매 가능량](docs/accounts.md#실전계좌-주문-가능량)의 매수 한도는 시장가 기준이며 지정가 참고값은 `limitReference`로 구분한다. 당일 주문의 `orderRole`로 원주문과 정정·취소 요청을 구분한다. 계좌 403 응답은 [오류 코드](docs/runtime.md#mvc-오류-응답)에 따라 처리한다.
- [계좌 변동](docs/accounts.md#계좌-변동)은 전 거래일 대비 총자산과 평가손익의 차이, 매매와 입출금을 구분해 조회한다. 저장된 자료만 사용하고 입출금이 미확인이면 조정 금액을 비워 둔다.
- [성과 리포트](docs/performance-reports.md)는 매도 원가·비용을 대조해 기간별 실현 수익률과 종목별 기여도를 계산한다. 계좌 전체 성과와 회원의 날짜별 매수 한도 기록을 구분하고, 근거가 부족한 지표에는 사유를 제공한다.
- [계좌별 하루 손실 한도](docs/accounts.md#계좌별-하루-손실-한도)는 설정 변경 이력과 관측 당시 사용액을 보관한다. `LOSS_LIMIT_OBSERVATION_ENABLED=true`로 켜면 한도가 있는 계좌의 주문·매매손익을 개인 인증으로 조회한다. 기본값은 꺼짐이다. [성과 리포트](docs/performance-reports.md#손실-한도-근접일과-도달일)에 사용하며 실전 주문 권한을 변경하지 않는다.
- 주문 테스트용 [가상 계좌 초기값](docs/accounts.md#주문-테스트용-가상-계좌)은 `local,order-mock`에서만 제공한다. 주문 테스트는 실전 조회와 별도 경로를 사용한다.
- [장마감 자동 저장](docs/accounts.md#장마감-자동-저장)은 기본으로 꺼져 있다. 활성화하면 [공용 시세 공급자](docs/production-runtime.md)로 KRX 개장일을 확인하고, 정규장 마감 후 개인 계좌 인증으로 조회한 잔고와 보유 종목을 하루 한 번 저장한다.
- [장마감 스냅샷 조회](docs/accounts.md#장마감-스냅샷-조회)는 저장된 기간별 계좌 요약과 날짜별 보유 종목을 제공한다. 자동 저장이 꺼져 있어도 기존 기록을 조회할 수 있다.

## 담당 범위

| 패키지 | 담당 | 내용 |
| --- | --- | --- |
| `kis` | 동연·민희 | 공통 REST 인증, 잔고·당일 주문·매매 가능량 조회는 동연, 실시간 접속키와 호출 제한은 민희. 한투 응답 이름은 이 폴더 밖으로 내보내지 않는다 |
| `market` | 민희 | 현재가·장 상태·VI, 봉, 호가, 체결, 수급, 구독 격리. 종목 검색·관심 종목은 동연, 재무·기업 개요는 민서 |
| `order` | 민희 | 주문서·한도 검사, 제출·정정·취소, 조건 예약과 중복 방지. 주문 내역은 동연. AI 서버와 alert를 직접 부르지 않는다 |
| `alert` | 민희 | 체결·거부·가격·하락률 알림, 알림함. 텔레그램·웹 푸시 발송은 동연 |
| `auth` | 동연 | 회원 인증, 계좌 연결·해제, 동의·설정 관리 |
| `account` | 동연 | 잔고, 총자산, 일별 자산과 감시용 잔고 |
| `analysis` | 동연 | 내 분석, 구매 이유 점검 |
| `activity` | 동연 | 행동 로그 |
| `screener` | 동연 | 조건검색 |
| `briefing` | 민서 | 국내외 지수·환율·금리·원자재와 기준 시각, 시장 수급, 순위·섹터, 이슈 카드, 시장 요약 |
| `agent` | 민서 | 대화창 요청을 AI 서버로 넘기기 |
| `workspace` | 명준 | 내 탭 저장 |
| `common` | 공통 | 상태 확인, 공통 설정, REST 응답과 오류 처리 |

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
| `V1` | 동연 · `auth` | `V1__create_users.sql` 회원 테이블 생성 |
| `V2` | 동연 · `auth` | `V2__create_broker_accounts.sql` 계좌와 암호화된 인증 정보. V1 선행 |
| `V3` | 동연 · `market` | `V3__create_stock_catalog.sql` 종목·섹터·시장별 동기화 기록. V2 다음 적용 |
| `V4`~`V8` | 민희 | [분봉·주문·체결·알림·실계좌 소유권](docs/minhee-storage.md) |
| `V9` | 동연 · `market` | `V9__create_etf_profiles.sql` ETF 지수·배수·분류 결과 |
| `V10` | 민희 · 실전 주문 | [주문 유형과 원주문 참조](src/main/resources/db/migration/V10__live_order_actions.sql) |
| `V11` | 민희 · 실전 주문 | [초안 예상 단가와 예상 비중](src/main/resources/db/migration/V11__live_order_preview.sql) |
| `V12` | 민희 · 실전 주문 | [계좌별 거래 잠금과 종목별 수량 한도](src/main/resources/db/migration/V12__live_trading_permissions.sql) |
| `V13` | 동연 · `auth` | `V13__split_social_accounts.sql` 회원과 로그인 수단 분리. 공유 DB 적용 전 선행 버전과 병합 순서를 다시 확인한다 |
| `V14` | 동연 · `auth` | `V14__signup_profile_and_consent.sql` 회원별 프로필과 약관 항목별 결정 저장 |
| `V15` | 민희 · 실전 주문 | [원주문 변경 전 취소 누계](src/main/resources/db/migration/V15__live_change_baseline.sql) |
| `V16` | 민희 · 실전 주문 | [접수번호 확인 전 체결통보 보관](src/main/resources/db/migration/V16__pending_execution_notices.sql) |
| `V17` | 민희 · 실전 주문 | [거래소와 원주문 거래소 일치 제약](src/main/resources/db/migration/V17__live_order_venue.sql) |
| `V18` | 민희 · 실전 주문 | [종목별 NXT 권한](src/main/resources/db/migration/V18__nxt_symbol_permission.sql) |
| `V19` | `market` | [회원별 관심종목](src/main/resources/db/migration/V19__member_watchlists.sql) |
| `V20` | 민희 · 실전 주문 | [누적 체결 대금](src/main/resources/db/migration/V20__execution_fill_amount.sql) |
| `V21` | 동연 · `account` | [실전계좌 일별 자산과 종목별 보유 이력](src/main/resources/db/migration/V21__create_asset_snapshots.sql) |
| `V22` | 민희 · 실전 주문 | [원주문 접수 내역에 연결한 취소 요청](src/main/resources/db/migration/V22__receipt_cancellations.sql) |
| `V23` | 민희 · 실전 주문 | [전량 매도 표시 및 중복 요청 방지](src/main/resources/db/migration/V23__sell_all_review.sql) |
| `V24` | 동연 · `analysis` | [매수 원주문별 이유와 버전 이력](src/main/resources/db/migration/V24__create_trade_reasons.sql) |
| `V25` | 동연 · `order` | [계좌별 매매 이력 수집일·주문 내역·실현손익](src/main/resources/db/migration/V25__create_trading_history.sql) |
| `V26` | 동연 · `account` | [장마감 사이 입출금 확인 구간과 이체 내역](src/main/resources/db/migration/V26__account_cash_flows.sql) |
| `V27` | 동연 · `analysis` | [계좌별 하루 손실 한도 버전과 사용액 관측 기록](src/main/resources/db/migration/V27__account_loss_limits.sql) |
| `V28` | 동연 · `auth` | [계좌별 과거 거래 동의와 선택 활동 자료](src/main/resources/db/migration/V28__account_privacy.sql) |
| `V29` | 동연 · `order` | [계좌 해제 후 당일 매수 한도 유지](src/main/resources/db/migration/V29__preserve_daily_buy_budget.sql) |
| `V30` | 민희 · 운영 | [계좌·거래일별 주문 대조 실행권](src/main/resources/db/migration/V30__live_reconciliation_leases.sql) |
| `V31` | 민희 · 운영 | [키움 수신 순번·분봉](src/main/resources/db/migration/V31__kiwoom_ingest.sql) |
| `V32` | 민희 · 운영 | [키움 종목 초기 적재와 ISIN 검증](src/main/resources/db/migration/V32__kiwoom_stock_seed.sql) |
| `V33` | 민희 · 운영 | [키움 실전 개장 근거](src/main/resources/db/migration/V33__kiwoom_trading_days.sql) |
| `V34` | 민희 · 운영 | [키움 종목별 과거 차트 조회 인덱스](src/main/resources/db/migration/V34__kiwoom_history_lookup.sql) |
| `V35` | 운영 | [실전 주문 권한 변경 이력](src/main/resources/db/migration/V35__live_permission_audit.sql) · [운영 도구](docs/trading-operations.md) |

V29까지 적용한 뒤 V30~V35를 순서대로 적용한다. 공유 DB 반영 전 [배포 순서](docs/production-runtime.md#db-이력-확인)를 확인한다.

공유 DB에는 [주문·시세 통합 PR #45](https://github.com/jungle4team/backend/pull/45)의 V17~V20을 먼저 적용하고, [장마감 잔고 PR #48](https://github.com/jungle4team/backend/pull/48)의 V21을 거쳐 [주문 복구 PR #49](https://github.com/jungle4team/backend/pull/49)의 V22·V23을 순서대로 적용한다.

V23 이후 V24, V25를 차례로 적용한다. 녹화 시연은 독립된 Flyway 이력에서 [V3](src/main/resources/db/replay/V3__create_trade_reasons.sql)를 적용한다.

V26은 [#52](https://github.com/jungle4team/backend/pull/52)의 V25 적용 후 사용한다. 계좌 변동 조회에 필요한 실전계좌 확인 트리거와 매매 이력 테이블을 사용한다.
V27은 [#55](https://github.com/jungle4team/backend/pull/55)의 V26까지 반영한 뒤 적용한다. 실전계좌 검증에 V25의 트리거 함수를 재사용한다.
V28과 V29는 [#56](https://github.com/jungle4team/backend/pull/56)의 V27까지 반영한 뒤 순서대로 적용한다. 선행 버전이 없는 브랜치는 전용 DB에서 검증한다.

1. **작업 시작** — 최신 `develop`과 열린 PR에서 사용 중인 번호를 확인한다. PR 설명에 버전, 파일명, 선행 PR을 적는다. 예를 들어 `V2__create_orders.sql`은 파일명 예시이며 주문 기능에 예약된 번호는 아니다.
2. **병합 순서** — `V1`을 먼저 병합하고 이후에도 낮은 번호부터 적용한다. 회원 테이블을 참조하는 작업은 로그인 PR을 선행 PR로 표시한다. 높은 번호를 먼저 적용한 DB에서는 뒤늦게 추가한 낮은 버전이 자동 적용되지 않을 수 있다.
3. **번호 충돌** — 병합 직전에 `develop`을 다시 반영한다. 같은 번호가 있으면 뒤에 병합할 PR에서 공유 DB에 아직 적용되지 않은 파일만 다음 번호로 변경한다. 설명이 달라도 번호가 같으면 충돌한다.
4. **검증** — 빈 PostgreSQL DB에서 `./gradlew build`로 전체 적용을 확인한다. 이미 병합했거나 공유 DB에 적용한 파일은 수정·삭제·재번호 지정하지 않는다. 변경 사항은 새 버전의 SQL 파일로 추가한다.
