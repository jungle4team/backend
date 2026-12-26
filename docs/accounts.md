# 한투 실전계좌 연결과 읽기 전용 조회

[12월 26일 설계 변경](https://app.notion.com/p/441c061d385081d1a470f7933b9b00e1)에 따라 본인 실전계좌의 조회만 지원한다. 계좌 API, 인증 클라이언트와 갱신 작업은 `local`에서만 등록하며 `prod`가 함께 활성화되면 꺼진다.

- 환경은 `REAL`로 고정한다. 기존 `MOCK` 요청은 400으로 거부한다. V2의 `is_mock` 컬럼은 유지하고 기존 모의 행과 암호문은 변환하거나 삭제하지 않는다. 목록·중복 확인·조회·갱신·해제에는 활성 실전계좌만 사용한다.
- 기존 DB 암호화 키 파일은 그대로 쓴다. 한투 실전 앱키와 시크릿은 실전계좌 연결 시 새로 제출한다. 모의투자 키를 재사용하거나 기존 행의 플래그만 바꾸지 않는다. 신규 Flyway 마이그레이션은 없다.
- 실전 주문 제출·정정·취소와 실계좌 매매 시험은 지원하지 않는다. 팀 주문 Mock Server에는 가상 계좌와 가상 잔고만 사용한다. 이 클라이언트와 실제 키·토큰·계좌번호를 연결하지 않는다. 서버 장애 시에도 실전으로 우회하지 않는다.

## 로컬 설정

1. PostgreSQL에 `V1__create_users.sql`과 [V2 계좌 테이블](../src/main/resources/db/migration/V2__create_broker_accounts.sql)을 순서대로 적용한다. 서버를 시작하면 Flyway가 처리한다.
2. 각자 개인 로컬 DB를 사용할 때는 JDK 21이 설치된 환경에서 `backend` 폴더로 이동해 [설정 스크립트](../scripts/SetupKisKeys.java)를 실행한다.

```sh
java scripts/SetupKisKeys.java
```

- 사용자 홈에 `stock-kis-keys.properties`를 만든다. 암호화 키와 중복 확인 키는 각각 32바이트 난수다. 새 파일은 소유자만 읽고 쓸 수 있게 설정한다.
- `backend/.env`가 없으면 생성하고 `KIS_KEYS_FILE`에 키 파일의 절대 경로를 기록한다. 이미 있는 다른 설정은 유지한다. 실행 중인 백엔드는 `local` 프로필로 다시 시작한다.
- 재실행하면 기존 키를 검사해 재사용한다. 지정된 키 파일이 사라졌거나 손상됐으면 새 키를 만들지 않는다. 경로를 확인하고 기존 키를 백업에서 복구한다. OS의 `KIS_KEYS_FILE`과 `.env` 경로가 다르면 두 설정을 먼저 맞춘다.
- 공유 DB를 쓰는 서버는 같은 키 세트를 사용해야 한다. 개인용 키를 별도로 생성하지 않는다. Docker에서 실행하는 경우 기존 키 파일을 읽기 전용으로 마운트하고 컨테이너 안의 경로를 환경변수로 지정한다.
- 키와 `.env`는 Git에 올리지 않는다. 키 경로가 없으면 다른 기능은 기동되지만 계좌 연결과 복호화는 실패한다. 파일을 지정했는데 값이 잘못됐으면 기동을 중단한다.

키 파일은 재시작 후에도 그대로 사용한다. DB와 별도로 보호하고 백업한다. 암호화 키를 교체할 때 새 `aes.2`를 추가하고 `activeVersion=2`로 바꾸면 신규 연결부터 적용된다. 이전 데이터와 백업이 해당 키를 사용하는 한 `aes.1`을 유지한다. 기존 행 일괄 재암호화와 중복 확인 키 교체 도구는 제공하지 않는다. `fingerprint`를 임의로 변경하면 기존 계좌 검증에 실패한다.

## 로그인 연동 조건

현재 브랜치에는 구글 로그인 성공 후 세션을 만드는 흐름이 없다. `auth`에서 로그인 검증과 필수 동의 확인을 마친 뒤 세션 ID를 교체하고 서버가 만든 `AccountSession(userId, consented)`을 `AccountSession.ATTRIBUTE`에 저장해야 한다. 로그인 응답에서 `csrfToken()`을 전달하고, 로그아웃 시 세션을 무효화한다. 향후 공통 인증 필터와 통합할 때 이 검사를 한 곳으로 모은다.

브라우저는 세션 쿠키를 전송하고 POST에는 `X-CSRF-TOKEN`도 보낸다. 사용자 ID는 요청에서 받지 않는다. 계좌 경로의 MVC 인터셉터에서 거부한 401·403은 [공통 오류](runtime.md) 본문이 있다. 계좌 응답은 `Cache-Control: no-store`를 사용한다.

## API

| 메서드·경로 | 성공 | 동작 |
|---|---|---|
| POST `/api/accounts` | 201 또는 200 | 토큰 발급과 전체 잔고 조회를 검증한다. 기존 계좌의 인증 정보는 덮어쓰지 않는다. |
| GET `/api/accounts` | 200 | 본인 활성 실전계좌 목록을 반환한다. 없으면 `{"data":[]}`이다. |
| GET `/api/accounts/{accountId}/balance` | 200 | 본인 활성 실전계좌의 예수금, D+2 추정 예수금과 보유 종목을 함께 조회한다. |

가상 연결 요청과 성공 응답 예시다. 계좌번호와 상품코드는 문자열로 전달한다. HTS ID는 형식만 검사한다.

```json
{"environment":"REAL","appKey":"example","appSecret":"example-secret","accountNumber":"00000000","productCode":"01","htsId":"example-id"}
```

```json
{"data":{"accountId":42,"broker":"KIS","environment":"REAL","status":"CONNECTED"}}
```

잔고 조회에서는 [한투 주식잔고조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_balance/inquire_balance.py)의 첫 페이지 요약에서 두 금액을 함께 읽는다. 추가 한투 요청이나 DB 저장은 없다. 공통 조회 `KisReadRequest.Balance`와 REST 응답은 같은 필드명을 사용한다.

| 응답 필드 | 계좌 화면 표시 | [한투 잔고 요약](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_balance/chk_inquire_balance.py) |
|---|---|---|
| `depositKrw` | 예수금 | `output2[0].dnca_tot_amt` |
| `d2EstimatedDepositKrw` | D+2 추정 예수금 | `output2[0].prvs_rcdl_excc_amt` (가수도정산금액) |

두 값 모두 원 단위 숫자다. D+2는 국내주식 잔고 기준의 추정치로, 펀드 결제분과 융자금 자동상환분은 별도 반영하지 않는다. 0원과 음수도 그대로 표시한다. 두 값 모두 출금 한도나 매수 가능 금액으로 사용하지 않는다. 매수 가능 금액은 [별도 조회](#매수매도-가능량-조회)를 사용한다.

금액이 누락되거나 숫자로 해석되지 않으면 502 `BAD_GATEWAY`를 반환한다. 보유 종목은 각 페이지에서 수량이 양수인 종목만 합친다. 반복 커서·중복 종목·100페이지 초과·중간 실패 시 부분 응답을 버린다. `fetchedAt`은 조회 완료 시각이며 비율 5는 5%다.

```json
{"data":{"accountId":42,"environment":"REAL","fetchedAt":"2026-12-25T06:30:00Z","depositKrw":1250000,"d2EstimatedDepositKrw":1200000,"holdings":[{"symbol":"005930","name":"삼성전자","quantity":10,"averagePriceKrw":70000,"currentPriceKrw":73500,"dayChangePct":-0.4,"evaluationPnlKrw":35000,"returnPct":5.0}]}}
```

타인·미존재·해제·기존 모의계좌는 같은 응답을 사용한다. 한투 원문은 반환하지 않는다.

```json
{"status":404,"code":"NOT_FOUND","message":"요청한 대상을 찾을 수 없습니다."}
```

```json
{"status":504,"code":"GATEWAY_TIMEOUT","message":"요청을 처리하지 못했습니다."}
```

## 공통 REST 인증 클라이언트

서비스에서 [KisAuthenticatedClient](../src/main/java/com/stock/api/kis/KisAuthenticatedClient.java)를 생성자로 주입한다. 호출 측은 세션에서 확인한 회원 ID, 연결 목록의 내부 계좌 ID, [KisReadRequest](../src/main/java/com/stock/api/kis/KisReadRequest.java)만 넘긴다. 현재가와 매매 가능 금액·수량은 내부 Java 호출만 제공한다. 시세 화면에 노출할 REST API와 WebSocket 구독은 시세 담당이 구현한다.

```java
import com.stock.api.kis.KisAuthenticatedClient;
import com.stock.api.kis.KisReadRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("local & !prod")
class QuoteService {
    private final KisAuthenticatedClient kis;

    QuoteService(KisAuthenticatedClient kis) {
        this.kis = kis;
    }

    KisReadRequest.Price price(long userId, long accountId, String symbol) {
        return kis.executeRead(userId, accountId,
                new KisReadRequest.CurrentPrice(KisReadRequest.Market.KRX, symbol));
    }

    KisReadRequest.Quote quote(long userId, long accountId, KisReadRequest.Market market, String symbol) {
        return kis.executeRead(userId, accountId, new KisReadRequest.DetailedQuote(market, symbol));
    }
}
```

| 요청 | 반환 | 내부 한투 요청 |
|---|---|---|
| `new KisReadRequest.Balance()` | `KisBalanceClient.Balance` | [주식잔고조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_balance/inquire_balance.py) · `TTTC8434R` |
| `new KisReadRequest.CurrentPrice(market, "005930")` | `KisReadRequest.Price(market, symbol, currentPriceKrw)` | [주식현재가](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/inquire_price.py) · `FHKST01010100` |
| `new KisReadRequest.DetailedQuote(market, "005930")` | `KisReadRequest.Quote` | [주식현재가 상세 필드](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/chk_inquire_price.py) · `FHKST01010100` |
| `new KisReadRequest.BuyableAmount("005930")` | `BuyingPower(symbol, buyableAmountKrw, buyableQuantity)` | [매수가능조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_psbl_order/inquire_psbl_order.py) · `TTTC8908R` |
| `new KisReadRequest.SellableQuantity("005930")` | `SellingPower(symbol, sellableQuantity)` | [매도가능수량조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_psbl_sell/chk_inquire_psbl_sell.py) · `TTTC8408R` |

현재가와 매매 가능량 조회는 국내주식 6자리 숫자 코드를 문자열로 받는다. `Market.KRX`, `Market.NXT`, `Market.INTEGRATED`는 각각 `J`, `NX`, `UN`으로 변환한다. 잘못된 시장이나 종목 코드는 요청 생성 시 `IllegalArgumentException`으로 거부하므로 시세 API에서는 외부 입력을 먼저 검증한다.

### 상세 시세 조회

시세 화면에서 당일 정보와 52주 범위가 필요할 때는 `DetailedQuote`만 호출한다. 이 요청에 현재가도 포함되므로 `CurrentPrice`를 먼저 호출할 필요가 없다. 두 요청은 소유권 검증과 토큰 캐시를 공유한다. 기존 `CurrentPrice`의 반환 타입과 필수 필드는 그대로 유지한다.

| 구분 | `Quote` 필드 |
|---|---|
| 거래소, 종목, 영업일 | `market`, `symbol`, `tradingDay` |
| 현재가, 시가, 당일 고가·저가, 누적 거래량 | `currentPriceKrw`, `openKrw`, `highKrw`, `lowKrw`, `volume` |
| 52주 최고가, 기록일, 최고가 대비 현재가 변동률 | `week52High`, `week52HighDate`, `changeFrom52WeekHighPct` |
| 52주 최저가, 기록일, 최저가 대비 현재가 변동률 | `week52Low`, `week52LowDate`, `changeFrom52WeekLowPct` |

가격은 원, 거래량은 주, 비율은 부호가 있는 백분율이다. 영업일과 52주 필드는 미제공 시 null이다. 52주 가격 0과 날짜 `00000000`은 null로 처리하고 변동률 0%는 유지한다. 빈 시세 객체나 현재가 0은 404로, 요청 종목 불일치·잘못된 값·미완료 연속 조회는 502로 처리한다.

이 조회는 서버 내부용이다. 시세 REST 연동 시 세션과 필수 동의를 검증한 다음 서버에서 선정한 소유 계좌로 호출하고, 반환된 필드를 시세 응답에 매핑한다. 한투 원문이나 인증 정보는 전달하지 않는다.

### 매수·매도 가능량 조회

```java
var buy = kis.executeRead(userId, accountId, new KisReadRequest.BuyableAmount("005930"));
var limit = kis.executeRead(userId, accountId, new KisReadRequest.BuyableAmount("005930", 72000L));
var sell = kis.executeRead(userId, accountId, new KisReadRequest.SellableQuantity("005930"));
```

- 매수는 국내 현금 기준이다. CMA 평가금액과 해외 재사용 금액을 제외한다. 미수 없는 매수 금액(`nrcvb_buy_amt`, 원 단위 `BigDecimal`)과 수량(`nrcvb_buy_qty`, 주 단위 `long`)을 함께 반환한다. 예수금으로 매수 가능 금액을 추정하지 않는다.
- 단가를 생략하면 시장가 기준(`ORD_DVSN=01`, `ORD_UNPR=0`)이다. 양의 정수 단가를 주면 지정가 기준(`00`)으로 조회한다. 한투 가이드에 따르면 지정가 조회에는 종목 증거금률이 반영되지 않으므로 전량 매수 가능 수량은 시장가 기준을 사용한다.
- 매도는 종목이 일치하는 응답의 `ord_psbl_qty`만 사용한다. 보유량과 달라질 수 있다. 가능 수량이 0이면 그대로 반환한다. 응답 누락, 종목 불일치, 음수·소수 수량, 불완전한 연속 조회는 502로 처리한다.
- 두 요청은 인증된 GET 조회만 실행한다. 실전 조회 결과는 주문 Mock Server의 가상 한도나 잔고에 적용하지 않는다.

### 인증 흐름

```mermaid
sequenceDiagram
    participant C as 잔고·시세 서비스
    participant A as KisAuthenticatedClient
    participant R as KisAccountResolver
    participant V as KisVault
    participant T as KisTokenProvider
    participant G as KisGateway
    C->>A: executeRead(userId, accountId, request)
    A->>R: 본인 소유 활성 실전계좌 확인
    R-->>A: 소유자 참조와 암호문
    A->>V: 복호화 및 무결성 검증
    A->>T: 유효 토큰 조회
    opt 신규 발급 또는 갱신 필요
        T->>G: POST /oauth2/tokenP
    end
    A->>G: KisReadSession에서 허용한 GET 실행
    G-->>A: 한투 응답
    A-->>C: 변환된 조회 결과
```

- 연결 전에는 조회할 계좌 ID가 없으므로 `KisBalanceClient.verifyAndConnect`가 제출한 키와 계좌로 전체 잔고 조회를 먼저 검증한다. 성공 후 저장하고 신규 연결의 DB 커밋 이후에만 토큰을 캐시에 등록한다.
- 연결 후에는 [KisAccountResolver](../src/main/java/com/stock/api/auth/KisAccountResolver.java)가 매 요청마다 회원과 계좌를 함께 확인한다. 캐시 적중 시에도 소유권과 암호문을 검증한다. `users.kis_connected_at`으로 권한을 판단하지 않는다.
- [KisGateway](../src/main/java/com/stock/api/kis/KisGateway.java)가 [실전 호스트](https://github.com/koreainvestment/open-trading-api/blob/main/kis_devlp.yaml) `https://openapi.koreainvestment.com:9443`와 인증 헤더를 관리한다. 호출자가 URL, 헤더, 거래 ID를 지정할 수 없다. REST 접근 토큰과 WebSocket 접속키는 별개다. 실시간 접속키와 호출량 제어는 민희 담당이다.
- 조회를 추가할 때는 `KisReadRequest` 안에 결과 타입과 요청 레코드를 선언한다. `KisGateway`에 고정된 GET 경로·거래 ID를 추가하고 `KisReadSession`에서 도메인 값으로 변환한다. HTTP 대역으로 경로, 토큰 재사용, 권한 거부와 오류 처리를 확인한다. 주문 요청을 이 목록에 추가하지 않는다.

## 저장과 갱신

- AES-256-GCM으로 앱키·시크릿·계좌번호·상품코드·HTS ID를 함께 암호화한다. 매번 12바이트 nonce를 생성하고 128비트 인증 태그를 암호문과 함께 저장한다. 회원 ID, 증권사, 환경, 계좌 UUID, 키 버전을 추가 인증 데이터로 사용한다. [Java Cipher 규격](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/Cipher.html)과 [OWASP 키 관리 지침](https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html)을 참고한다.
- 중복 확인은 별도 키로 회원·증권사·환경·계좌번호·상품코드의 HMAC-SHA-256을 계산한다. 외부 검증 후 회원 행을 잠가 동시 등록을 직렬화한다. 연결 해제는 내부 서비스에서 인증 정보 삭제와 캐시 무효화까지 처리한다. 공개 해제 API와 예약·감시 중단은 후속 연동 대상이다.
- 접근 토큰은 단일 서버 메모리에만 둔다. 회원·환경·계좌번호·상품코드·앱키·시크릿으로 만든 HMAC 참조를 캐시 키로 사용한다. 같은 계좌의 잔고·시세·매매 가능량 조회는 토큰과 갱신 잠금을 공유한다. [한투 인증 응답](https://github.com/koreainvestment/open-trading-api/blob/main/examples_user/kis_auth.py)의 만료 시각을 한국 시간으로 읽는다. 재시작 후 첫 조회에서 다시 발급한다. 30초 간격으로 캐시를 검사해 만료 5분 전부터 갱신한다. 갱신 중 일시 장애가 발생하면 아직 유효한 토큰만 재사용한다.
- 한투가 토큰 만료(`EGW00123`)를 명시하면 사용한 토큰만 무효화한다. 공통 조회는 소유권 확인부터 한 번만 재시도하고 잔고는 첫 페이지부터 다시 읽는다. 시간 초과나 일반 인증 실패는 자동 재시도하지 않는다. 호출 제한은 503으로 전달한다. 공통 호출량 제어와 주문 우선 처리는 별도 작업이다. HTTP 헤더·본문·URL, JDBC 바인딩 값에 대한 추적 로그는 사용하지 않는다.
- 전체 검증은 분리된 PostgreSQL을 지정하고 `./gradlew build`로 실행한다. `BrokerAccountTests`는 테스트 전용 세션과 루프백 HTTP 서버를 사용한다. 실제 한투 키와 구글 계정은 필요 없다.
