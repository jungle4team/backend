# 한투 실전계좌 연결과 읽기 전용 조회

[최초 연결과 실패 복구·과거 거래 선택·삭제 확인](account-privacy.md)을 함께 적용한다. `local,google`과 `prod,google`에서 계좌 해제와 앱키 삭제는 같은 동작이다.

[12월 26일 설계 변경](https://app.notion.com/p/441c061d385081d1a470f7933b9b00e1)에 따라 본인 실전계좌의 조회만 지원한다. 계좌 API, 인증 클라이언트와 갱신 작업은 로컬과 [운영 프로필](production-runtime.md)에서 사용한다.

- 환경은 `REAL`로 고정한다. 기존 `MOCK` 요청은 400으로 거부한다. V2의 `is_mock` 컬럼은 유지하고 기존 모의 행과 암호문은 변환하거나 삭제하지 않는다. 목록·중복 확인·조회·갱신·해제에는 활성 실전계좌만 사용한다.
- 기존 DB 암호화 키 파일은 그대로 쓴다. 한투 실전 앱키와 시크릿은 실전계좌 연결 시 새로 제출한다. 모의투자 키를 재사용하거나 기존 행의 플래그만 바꾸지 않는다. 신규 Flyway 마이그레이션은 없다.
- 이 문서의 계좌 조회 API에는 주문 전송 기능이 없다. [실전 주문](krx-live-frontend.md)은 별도 설정과 당일 권한이 필요하다. 팀 주문 Mock Server에는 가상 계좌와 가상 잔고만 사용한다. 이 클라이언트와 실제 키·토큰·계좌번호를 연결하지 않는다. 서버 장애 시에도 실전으로 우회하지 않는다.

## 프로필별 접근 범위

| 실행 조건 | 계좌 연결·잔고·당일 주문·주문 가능 수량 | 실전 주문 전송 경로 |
| --- | --- | --- |
| `local` 또는 `local,google` | 등록 | `orders.live.enabled=true`일 때 등록 |
| `local,mock-orders` | 실계좌 조회 경로 등록 | 미등록 |
| `local,order-mock` | 실계좌 조회 경로 등록 | 미등록 |
| `prod,google` | 등록 | `orders.live.enabled=true`일 때 등록 |
| `prod` 단독, `demo` 포함, 운영과 로컬·모의 혼용 | 미등록 | 미등록 |

`GET /api/trading/status`는 실전 주문 설정이 없는 환경에서도 등록된다. 접근이 허용된 요청에는 `DISABLED`를 반환하며 한투에 접속하지 않는다. `google` 단독으로는 계좌 API가 등록되지 않는다. 운영 활성화에는 인증, 계좌 자격 증명 처리, 한투 클라이언트, 개인 통보와 주문 설정을 함께 검토해야 한다.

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

[구글 로그인](google-login.md)에 성공하면 새 서버 세션에 `AccountSession`이 생성된다. `local,google`과 `prod,google`에서는 가입 완료 회원만 계좌 경로를 사용할 수 있다. 로그인 직후와 새로고침 시 `GET /api/auth/me`로 `data.csrfToken`을 받는다. `POST /api/auth/signup`으로 가입을 완료하면 세션 ID와 CSRF 토큰이 바뀌므로 내 상태를 다시 조회한 뒤 계좌 연결과 로그아웃에 사용한다. 계좌 연결만으로 실전 주문 권한이 생기지 않는다.

브라우저는 세션 쿠키를 전송한다. 계좌 경로에서 GET·HEAD·OPTIONS를 제외한 모든 메서드는 `X-CSRF-TOKEN`도 필요하다. 사용자 ID는 요청에서 받지 않는다. 계좌 경로의 MVC 인터셉터에서 거부한 401·403은 [공통 오류](runtime.md) 본문이 있다. 계좌 응답은 `Cache-Control: no-store`를 사용한다.

## API

| 메서드·경로 | 성공 | 동작 |
|---|---|---|
| POST `/api/accounts` | 201 또는 200 | 토큰과 전체 잔고 조회를 검증한다. 같은 계좌를 다시 연결하면 ID를 유지하고 인증 정보를 갱신한다. |
| GET `/api/accounts` | 200 | 본인 활성 실전계좌 목록을 반환한다. 없으면 `{"data":[]}`이다. |
| GET `/api/accounts/{accountId}/balance` | 200 | 예수금, D+2 추정 예수금, 총자산과 종목별 평가금액·비중을 조회한다. |
| GET `/api/accounts/{accountId}/asset-snapshots?from=2026-12-01&to=2026-12-28` | 200 | [장마감 계좌 요약](#장마감-스냅샷-조회)을 거래일 오름차순으로 조회한다. |
| GET `/api/accounts/{accountId}/asset-snapshots/2026-12-28` | 200 | 해당 거래일의 계좌 요약과 보유 종목을 조회한다. |
| GET `/api/accounts/{accountId}/holdings/screen` | 200 | [보유 종목 조건검색](holding-screen.md)으로 시가총액·등락률·거래대금 조건에 맞는 종목과 시세 시각을 조회한다. |
| GET `/api/accounts/{accountId}/target-average` | 200 | [목표 평단](#목표-평단-계산)에 필요한 최소 추가 매수 수량과 금액을 계산한다. |
| GET `/api/accounts/{accountId}/portfolio` | 200 | [포트폴리오](portfolio.md)의 총자산 대비 종목·업종·현금 비중을 조회한다. |
| POST `/api/accounts/{accountId}/portfolio/simulations` | 200 | [추가 매수 가정](portfolio.md#추가-매수-가정)별로 한 번 읽은 잔고에서 출발해 비중 변화를 비교한다. 주문과 이력을 생성하지 않는다. |
| GET `/api/accounts/{accountId}/orders/today` | 200 | 한국 시간으로 오늘의 국내주식 주문과 누적 체결 내역을 조회한다. |
| GET `/api/accounts/{accountId}/orders?from=2026-12-01&to=2026-12-28` | 200 | [기간별 주문](trading-history.md)과 누적 체결. 종목·매매 방향·주문 상태 필터를 지원한다. |
| GET `/api/accounts/{accountId}/trade-profits?from=2026-12-01&to=2026-12-28` | 200 | [매매 내역과 실현손익](trading-history.md). 매매일·종목별 내역과 일별·종목별·기간 합계를 반환한다. |
| GET `/api/accounts/{accountId}/asset-changes?from=2026-12-01&to=2026-12-28` | 200 | [계좌 변동](#계좌-변동). 전 거래일 대비 총자산 차액, 평가손익 변화, 매매 및 입출금을 구분한다. |
| GET `/api/accounts/{accountId}/performance-reports?from=2026-12-29&to=2026-12-30` | 200 | [성과 리포트](performance-reports.md). 실현 수익률, 종목별 손익 기여도, 매도 원가·비용 검증, 일별 잔고와 회원 한도 기록을 반환한다. |
| GET `/api/accounts/{accountId}/loss-limit` | 200 | [계좌별 하루 손실 한도](#계좌별-하루-손실-한도)와 상향 예약, 오늘의 최종·최대 사용률을 조회한다. |
| PUT `/api/accounts/{accountId}/loss-limit` | 200 | 하루 손실 한도를 최초 설정하거나 변경한다. 세션의 `X-CSRF-TOKEN`이 필요하다. |
| GET `/api/accounts/{accountId}/loss-limit/history?beforeVersion=12` | 200 | 변경 이력을 최신 요청부터 10개씩 조회한다. 첫 페이지는 커서를 생략한다. |
| GET `/api/accounts/{accountId}/order-capacity?symbol=005930` | 200 | 매수 가능 금액·수량과 매도 가능 수량을 조회한다. 추가 쿼리 `limitPriceKrw`는 선택이다. |

가상 연결 요청과 성공 응답 예시다. 계좌번호와 상품코드는 문자열로 전달한다. HTS ID는 형식만 검사한다.

```json
{"environment":"REAL","appKey":"example","appSecret":"example-secret","accountNumber":"00000000","productCode":"01","htsId":"example-id"}
```

```json
{"data":{"accountId":42,"broker":"KIS","environment":"REAL","status":"CONNECTED"}}
```

잔고 조회에서는 [한투 주식잔고조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_balance/inquire_balance.py)의 첫 페이지 요약에서 자산과 예수금을 함께 읽는다. 추가 한투 요청이나 DB 저장은 없다. 공통 조회 `KisReadRequest.Balance`와 REST 응답은 같은 필드명을 사용한다.

| 응답 필드 | 계좌 화면 표시 | [한투 잔고 요약](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_balance/chk_inquire_balance.py) |
|---|---|---|
| `depositKrw` | 예수금 | `output2[0].dnca_tot_amt` |
| `d2EstimatedDepositKrw` | D+2 추정 예수금 | `output2[0].prvs_rcdl_excc_amt` (가수도정산금액) |
| `totalAssetsKrw` | 국내주식 계좌 총자산 | `output2[0].tot_evlu_amt` (총평가금액) |
| `netAssetsKrw` | 국내주식 계좌 순자산금액 | `output2[0].nass_amt`가 없거나 null 또는 공백이면 `null` |
| `totalPurchaseAmountKrw` | 보유 종목 매입금액 합계 | `output2[0].pchs_amt_smtl_amt` |
| `holdingsValueKrw` | 종목 평가금액 합계 | `output2[0].evlu_amt_smtl_amt` |
| `evaluationPnlKrw` | 종목 평가손익 합계 | `output2[0].evlu_pfls_smtl_amt` |
| `holdings[].purchaseAmountKrw` | 개별 종목 매입금액 | `output1[].pchs_amt` |
| `holdings[].evaluationAmountKrw` | 개별 종목 평가금액 | `output1[].evlu_amt` |
| `holdings[].weightPct` | 총자산 대비 비중(%) | 종목 평가금액 × 100 ÷ 총평가금액 |

총자산은 국내주식 잔고 응답의 총평가금액을 사용한다. 예수금을 다시 더하지 않는다. 비중은 소수점 셋째 자리에서 반올림하고 총평가금액이 0 이하면 `null`로 표시한다. 현금 비중 때문에 보유 종목의 비중 합계는 100%와 다를 수 있다.

예수금과 D+2 추정 예수금은 원 단위 숫자다. D+2는 국내주식 잔고 기준의 추정치로, 펀드 결제분과 융자금 자동상환분은 별도 반영하지 않는다. 0원과 음수도 그대로 표시한다. 두 값 모두 출금 한도나 매수 가능 금액으로 사용하지 않는다. 매수 가능 금액은 [별도 조회](#매수매도-가능량-조회)를 사용한다.

순자산이 제공되지 않아도 총자산을 조회하고 저장한다. 그 밖의 필수 금액이 누락되거나 순자산을 포함해 제공된 금액이 숫자로 해석되지 않으면 502 `BAD_GATEWAY`를 반환한다. 보유 종목은 각 페이지에서 수량이 양수인 종목만 합친다. 반복 커서·중복 종목·100페이지 초과·중간 실패 시 부분 응답을 버린다. `fetchedAt`은 조회 완료 시각이며 비율 5는 5%다.

```json
{"data":{"accountId":42,"environment":"REAL","fetchedAt":"2026-12-25T06:30:00Z","depositKrw":1250000,"d2EstimatedDepositKrw":1200000,"totalAssetsKrw":1935000,"netAssetsKrw":1935000,"totalPurchaseAmountKrw":700000,"holdingsValueKrw":735000,"evaluationPnlKrw":35000,"holdings":[{"symbol":"005930","name":"삼성전자","quantity":10,"averagePriceKrw":70000,"purchaseAmountKrw":700000,"currentPriceKrw":73500,"dayChangePct":-0.4,"evaluationPnlKrw":35000,"returnPct":5.0,"evaluationAmountKrw":735000,"weightPct":37.98}]}}
```

### 장마감 스냅샷 조회

본인의 연결된 한투 실전계좌에서 [장마감 자동 저장](#장마감-자동-저장)으로 남긴 기록만 조회한다. 자동 저장 설정과 무관하게 조회할 수 있으며, 누락된 날짜에 한투를 호출하거나 현재 잔고로 값을 채우지 않는다.

- 목록의 `from`과 `to`는 필수다. 한국 날짜(`YYYY-MM-DD`) 기준 오늘까지 양끝 포함 최대 366일이다. `data`에는 `accountId`, `environment`(`REAL`), `from`, `to`, `snapshots`가 있다. 저장된 날만 오름차순으로 반환하고, 기간 안에 기록이 없으면 `snapshots`는 빈 배열이다.
- 상세의 `tradingDate`는 한국 거래일이다. `data.summary`는 목록의 한 항목과 같은 구조이며, `data.positions`는 종목코드 오름차순이다. 기록은 있지만 보유 종목이 없으면 200과 빈 배열을 반환한다. 해당 날짜의 계좌 기록 자체가 없으면 404다.
- 누락된 날짜 파라미터, 잘못된 날짜 형식, 역순·미래·366일 초과 기간은 400이다. 타인·해제·모의계좌는 404다.
- 금액은 원 단위다. `valuationAt`은 평가 기준 시각, `fetchedAt`은 잔고 조회 완료 시각이다. 시각은 UTC로 반환한다. 순자산·평가 기준 시각·종목 ID가 미확인인 경우 해당 값은 `null`이다. `valuationPriceKrw`는 당시 잔고의 평가단가다.
- `status`는 계좌 요약과 종목 합계의 대조 결과다. 대조 전(`PENDING`), 일치(`CONFIRMED`), 불일치(`MISMATCH`) 모두 당시 값으로 반환한다.

상세 응답 예시

```json
{
  "data": {
    "accountId": 42,
    "environment": "REAL",
    "summary": {
      "tradingDate": "2026-12-28",
      "totalAssetsKrw": 1935000, "netAssetsKrw": null,
      "depositKrw": 1250000, "d2EstimatedDepositKrw": 1200000,
      "holdingsValueKrw": 735000, "totalPurchaseAmountKrw": 700000,
      "evaluationPnlKrw": 35000, "status": "CONFIRMED",
      "valuationAt": null, "fetchedAt": "2026-12-28T06:35:00Z"
    },
    "positions": [
      {
        "stockId": 17, "symbol": "005930", "quantity": 10,
        "averagePriceKrw": 70000, "purchaseAmountKrw": 700000,
        "valuationPriceKrw": 73500, "evaluationAmountKrw": 735000,
        "evaluationPnlKrw": 35000
      }
    ]
  }
}
```

### 목표 평단 계산

`GET /api/accounts/42/target-average?symbol=005930&targetAveragePriceKrw=90000&assumedPriceKrw=80000`

로그인한 회원의 활성 실전계좌에서 잔고를 한 번 조회한다. 보유 수량·평단·현재가는 서버에서 확인한다. 수수료와 세금은 제외하고 전량을 같은 가격에 산다고 가정한다. 주문 가능액을 확인하지 않으며 주문 초안·체결·분석 이력을 만들지 않는다.

| 쿼리 | 필수 | 입력 |
| --- | --- | --- |
| `symbol` | 예 | 보유 중인 국내 종목 코드, 영문 대문자·숫자 6자리 |
| `targetAveragePriceKrw` | 예 | 양수, 정수부 최대 16자리, 소수부 최대 8자리 |
| `assumedPriceKrw` | 아니요 | 양의 정수 원, 최대 16자리. 직접 지정하면 `USER_INPUT`, 생략하면 잔고 현재가 `BALANCE`를 쓴다. |

평단 10만 원에 10주를 보유할 때 8만 원에 9주를 더 사면 평단은 약 90,526.32원이다. 10주를 더 사면 9만 원에 도달한다.

```json
{
  "data": {
    "accountId": 42, "environment": "REAL", "fetchedAt": "2026-12-30T01:00:00Z",
    "symbol": "005930", "currentQuantity": 10, "currentAveragePriceKrw": 100000,
    "targetAveragePriceKrw": 90000, "assumedPriceKrw": 80000, "priceSource": "USER_INPUT",
    "costsIncluded": false, "status": "POSSIBLE",
    "requiredQuantity": 10, "requiredAmountKrw": 800000, "projectedAveragePriceKrw": 90000
  }
}
```

| HTTP 200의 `status` | 의미 | 추가 수량·대금·예상 평단 |
| --- | --- | --- |
| `ALREADY_MET` | 현재 평단이 목표 이하다. 매수가를 확인할 수 없어도 먼저 판정한다. | 0주, 0원, 현재 평단 |
| `PRICE_UNAVAILABLE` | 평단을 더 내려야 하지만 가정 매수가를 생략했고 잔고 현재가가 0 이하다. | 모두 null, `assumedPriceKrw`도 null |
| `UNREACHABLE` | 현재 평단이 목표보다 높고 매수가가 목표 이상이다. 같은 가격에 아무리 많이 사도 목표에 도달할 수 없다. | 모두 null |
| `POSSIBLE` | 매수가가 목표보다 낮아 목표 이하로 내려갈 수 있다. | 최소 정수 주수, 매수가 × 주수, 변경 후 평단 |

최소 수량은 `기존 수량 × (현재 평단 − 목표 평단) ÷ (목표 평단 − 매수가)`를 정수로 올린다. 예상 평단만 표시할 때 소수 8자리까지 반올림한다. 수량과 금액은 큰 수가 될 수 있어 클라이언트에서 정밀도를 확인한다. 실제 매수 가능 여부는 별도 [주문 가능량](#실전계좌-주문-가능량) 조회로 확인한다.

잘못된 입력은 400, 타인·미연결·해제 계좌와 미보유 종목은 404다. 필수 잔고 필드 누락이나 현재 평단이 0 이하이면 502다. [공통 오류 규격](runtime.md#mvc-오류-응답)을 따른다.

#### 공통 입력과 검산용 계좌

[AccountSnapshot](../src/main/java/com/stock/api/analysis/AccountSnapshot.java)은 한 번의 조회 결과를 종목코드별로 고정한다. `fetchedAt`은 조회 완료 시각이다. 잔고만으로 모르는 시장 기준 시각(`asOf`), 시가총액, 거래대금, 업종은 null로 둔다. 예수금과 D+2 추정 예수금도 따로 유지한다.

`fromVirtual`은 가상 잔고와 같은 시각의 시세를 받아 예약분을 포함한 현금과 보유 수량을 유지한다. 한 종목이라도 해당 시점 가격이 없으면 주식 평가액 합계와 총자산을 미확인으로 둔다. 이 변환은 실전 API와 분리해 사용한다.

[고정 샘플](../src/test/resources/analysis/sample-account.json)은 테스트 전용 가상 수치다. 실전 조회나 녹화 시연에 자동으로 주입되지 않는다. 총자산 2,000만 원, 예수금 300만 원, 반도체 800만 원(삼성전자 50주 × 78,000원과 SK하이닉스 410만 원)이다. 샘플의 현대차(`005380`)로 위 10주 검산을 재현할 수 있다.

### 당일 주문 내역

`GET /api/accounts/42/orders/today`는 `Asia/Seoul`의 달력 날짜를 조회 시작 시 한 번 확정한다. 국내 전체 시장에서 매수·매도와 체결·미체결을 모두 조회한다. 휴장일에도 전 거래일로 바꾸지 않는다. 주문이 없으면 `orders`는 빈 배열이다. 주문번호는 앞자리 0을 유지한다. 원주문번호가 없으면 `originalOrderNo`는 `null`이다.

```json
{"data":{"accountId":42,"environment":"REAL","history":{"date":"2026-12-24","fetchedAt":"2026-12-24T06:30:00Z","orders":[{"orderNo":"00007","orderId":null,"clientOrderId":null,"cancelable":false,"originalOrderNo":null,"orderRole":"ORIGINAL","orderedAt":"2026-12-24T09:30:05+09:00","symbol":"005930","venue":"KRX","name":"삼성전자","side":"BUY","orderType":"지정가","status":"PARTIALLY_FILLED","orderPriceKrw":70000,"quantity":10,"filledQuantity":3,"remainingQuantity":7,"cancelledQuantity":0,"rejectedQuantity":0,"filledAmountKrw":210000,"unfilledAmountKrw":490000}]}}}
```

- `data.history.orders[].venue`는 한투의 주문별 `excg_id_dvsn_cd`가 `KRX`, `NXT` 또는 `SOR`일 때 해당 값을 반환한다. 누락·공백·미지원 코드는 `null`로 표시한다. 이 경우 거래소를 추정하지 않는다.
- 같은 회원·계좌·거래일의 원장과 지점·주문번호 및 주문 조건을 대조한 행에만 서버 `orderId`와 요청 `clientOrderId`를 제공한다. 외부 주문 등 식별 불가 시 둘 다 `null`이다.
- `cancelable`은 잔량을 대조할 수 있고 진행 중인 변경 요청이 없는 KRX·NXT·SOR 원주문에 대한 취소 후보 표시다. 실제 권한과 장 상태는 요청 시 재검증한다. [취소 초안](krx-live-frontend.md)에는 같은 행의 `clientOrderId`와 **`orderNo`**를 사용한다. 외부 주문은 `clientOrderId`가 비어 있어도 취소 후보가 될 수 있다. 원주문 행의 `originalOrderNo`는 비어 있다.
- 원장과 연결되지 않은 주문의 체결·잔량·취소·거절 수량이 모두 0이고 취소 여부도 비어 있으면 취소를 추정하지 않고 `UNKNOWN`으로 표시한다.
- `orderRole`은 주문 상태와 별개다. 원주문번호가 비었거나 0으로만 이루어지면 `ORIGINAL`, 값이 있으면 `AMEND_OR_CANCEL`이다. 예를 들어 주문 `00008`의 `originalOrderNo`가 `00007`이면 `00007`의 정정·취소 요청으로 표시한다. 두 행의 상태가 모두 취소여도 원주문 수는 한 건이다. 두 행은 모두 보존하며 번호만으로 정정과 취소를 세분하지 않는다.
- 종목명 `name`과 주문구분명 `orderType`은 없거나 공백이면 `null`이다. 종목 코드, 주문번호, 날짜, 수량 등 필수 값은 계속 검증한다.
- `unfilledAmountKrw`는 주문단가 × 미체결 잔량이다. 잔량이 없으면 0원, 잔량이 있지만 시장가 등으로 주문단가가 0원이면 `null`이다. 실제 예약 금액과 다를 수 있다. 한투에서 조회한 주문 가능 금액에서 다시 빼지 않는다.
- `orderedAt`은 주문시각이고 체결 수량·금액은 주문별 누계다. 개별 체결시각이나 앱·예약·외부 주문 출처를 추측하지 않는다. 실전계좌 이력에 Mock Server의 체결 내역을 합산하지 않는다.
- `side`는 `BUY` 또는 `SELL`이다. 상태는 미체결 `PENDING`, 부분체결 `PARTIALLY_FILLED`, 체결 `FILLED`, 취소 `CANCELLED`, 거부 `REJECTED`, 판별 불가 `UNKNOWN`이다. 부분체결 후 잔량을 취소하면 상태는 취소이고 누적 체결 수량은 유지된다.
- 응답 날짜 불일치, 중복 주문번호, 반복 커서, 100페이지 초과나 중간 실패 시 부분 결과를 버린다. 토큰 만료 시 같은 날짜의 첫 페이지부터 한 번 재시도한다.

### 실전계좌 주문 가능량

`GET /api/accounts/42/order-capacity?symbol=005930&limitPriceKrw=70000`은 시장가 매수, 지정가 매수(단가 입력 시), 매도 가능량 순서로 조회한다. 기준 시점은 조금씩 다를 수 있다. 한 요청이라도 실패하면 부분 결과를 반환하지 않는다. `fetchedAt`은 모든 조회를 마친 시각이다.

```json
{"data":{"accountId":42,"environment":"REAL","fetchedAt":"2026-12-24T06:30:00Z","symbol":"005930","limitPriceKrw":70000,"buyableAmountKrw":80000,"buyableQuantity":1,"sellableQuantity":3,"limitReference":{"limitPriceKrw":70000,"buyableAmountKrw":140000,"buyableQuantity":2}}}
```

최상위 `buyableAmountKrw`와 `buyableQuantity`는 항상 시장가 기준이다. 이 예에서 시장가 기준은 1주이고, 지정가 기준 참고 수량은 2주다. 수동 지정가 매수 제출 시 두 응답의 현금과 미수 없는 금액, 지정가 기준 수량을 재검증한다. 지정가를 생략하면 `limitPriceKrw`와 `limitReference`는 모두 `null`이다.

### 오류 응답

타인·미존재·해제·기존 모의계좌는 같은 응답을 사용한다. 한투 원문은 반환하지 않는다.

401이면 기존 CSRF 토큰을 버리고 다시 로그인한다. 다른 세션에서 가입을 완료한 뒤 가입 전 세션으로 계좌를 요청할 때도 401이다.

403이면 `code`에 따라 처리한다. `CONSENT_REQUIRED`는 필수 약관 동의, `CSRF_INVALID`는 세션과 CSRF 토큰 확인, `KIS_AUTH_FAILED`는 한투 인증 정보와 접근 권한 확인이 필요하다. `HISTORY_CONSENT_REQUIRED`는 거래 이력·실현손익·성과 리포트·계좌 변동의 요청 기간이 허용 범위를 벗어났다는 뜻이다. 연결일 이후로 기간을 좁히거나 [과거 거래 동의](account-privacy.md)를 확인한다.

```json
{"status":404,"code":"NOT_FOUND","message":"요청한 대상을 찾을 수 없습니다."}
```

```json
{"status":504,"code":"GATEWAY_TIMEOUT","message":"요청을 처리하지 못했습니다."}
```

## 공통 REST 인증 클라이언트

서비스에서 [KisAuthenticatedClient](../src/main/java/com/stock/api/kis/KisAuthenticatedClient.java)를 생성자로 주입한다. 호출 측은 세션에서 확인한 회원 ID, 연결 목록의 내부 계좌 ID, [KisReadRequest](../src/main/java/com/stock/api/kis/KisReadRequest.java)만 넘긴다. 현재가는 내부 Java 호출만 제공한다. 시세 화면에 노출할 REST API와 WebSocket 구독은 시세 담당이 구현한다.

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
| `new KisReadRequest.TodayOrders()` | `KisOrderHistory` | [주식일별주문체결조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_daily_ccld/inquire_daily_ccld.py) · `TTTC0081R` |
| `new KisReadRequest.PeriodOrders(period)` | `List<KisOrderHistory.Entry>` | 국내 주문과 누적 체결 · 최근 `TTTC0081R`, 이전 `CTSC9215R` |
| `new KisReadRequest.PeriodProfits(period)` | `KisPeriodProfit` | [기간별 매매손익](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_period_trade_profit/inquire_period_trade_profit.py) · `TTTC8715R` |
| `new KisReadRequest.CurrentPrice(market, "005930")` | `KisReadRequest.Price(market, symbol, currentPriceKrw)` | [주식현재가](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/inquire_price.py) · `FHKST01010100` |
| `new KisReadRequest.DetailedQuote(market, "005930")` | `KisReadRequest.Quote` | [주식현재가 상세 필드](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/chk_inquire_price.py) · `FHKST01010100` |
| `new KisReadRequest.BuyableAmount("005930")` | `BuyingPower(symbol, buyableAmountKrw, buyableQuantity, limitReference)` | [매수가능조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_psbl_order/inquire_psbl_order.py) · `TTTC8908R` |
| `new KisReadRequest.SellableQuantity("005930")` | `SellingPower(symbol, sellableQuantity)` | [매도가능수량조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_psbl_sell/chk_inquire_psbl_sell.py) · `TTTC8408R` |

현재가와 매매 가능량 조회는 영문 대문자와 숫자로 이루어진 6자리 문자열을 받는다. `GET /api/stocks?query=덕양` 같은 종목 검색 결과의 `symbol`(예시 `0001A0`)을 사용한다. `Market.KRX`, `Market.NXT`, `Market.INTEGRATED`는 각각 `J`, `NX`, `UN`으로 변환한다. 잘못된 시장이나 종목 코드는 요청 생성 시 `IllegalArgumentException`으로 거부하므로 시세 API에서는 외부 입력을 먼저 검증한다.

KRX·NXT·통합 현재가 모두 한투 응답의 `output.stck_shrn_iscd`가 요청한 `symbol`과 일치할 때만 `stck_prpr`를 반환한다. 응답 종목코드가 없거나 공백이거나 요청과 다르면 가격이 유효해도 `502 BAD_GATEWAY`로 처리한다. 이 경우 토큰을 다시 발급하거나 시세를 재조회하지 않는다.

### 상세 시세 조회

시세 화면에서 당일 정보와 52주 범위가 필요할 때는 `DetailedQuote`만 호출한다. 이 요청에 현재가도 포함되므로 `CurrentPrice`를 먼저 호출할 필요가 없다. 두 요청은 소유권 검증과 토큰 캐시를 공유한다. 기존 `CurrentPrice`의 반환 타입과 필수 필드는 그대로 유지한다.

| 구분 | `Quote` 필드 |
|---|---|
| 거래소, 종목, 영업일 | `market`, `symbol`, `tradingDay` |
| 현재가, 시가, 당일 고가·저가, 누적 거래량 | `currentPriceKrw`, `openKrw`, `highKrw`, `lowKrw`, `volume` |
| 52주 최고가, 기록일, 최고가 대비 현재가 변동률 | `week52High`, `week52HighDate`, `changeFrom52WeekHighPct` |
| 52주 최저가, 기록일, 최저가 대비 현재가 변동률 | `week52Low`, `week52LowDate`, `changeFrom52WeekLowPct` |

가격은 원, 거래량은 주, 비율은 부호가 있는 백분율이다. 영업일과 52주 필드는 미제공 시 null이다. 52주 가격 0과 날짜 `00000000`은 null로 처리하고 변동률 0%는 유지한다. 빈 시세 객체나 현재가 0은 404로, 요청 종목 불일치·잘못된 값·미완료 연속 조회는 502로 처리한다.

계좌 ID를 받는 기존 내부 시세 요청은 계좌 소유권을 확인한 뒤 `KisServerQuotes`로 조회한다. 시세 REST는 세션과 필수 동의를 검증한 뒤 계좌 연결 없이 서버 시세 인증을 사용한다. 한투 원문이나 인증 정보는 전달하지 않는다.

### 매수·매도 가능량 조회

```java
var buy = kis.executeRead(userId, accountId, new KisReadRequest.BuyableAmount("005930"));
var limit = kis.executeRead(userId, accountId, new KisReadRequest.BuyableAmount("005930", 72000L));
var sell = kis.executeRead(userId, accountId, new KisReadRequest.SellableQuantity("005930"));
```

- 매수는 국내 현금 기준이다. CMA 평가금액과 해외 재사용 금액을 제외한다. 미수 없는 매수 금액(`nrcvb_buy_amt`, 원 단위 `BigDecimal`)과 수량(`nrcvb_buy_qty`, 주 단위 `long`)을 함께 반환한다. 예수금으로 매수 가능 금액을 추정하지 않는다.
- [한투 공식 예제](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_psbl_order/inquire_psbl_order.py#L39-L45)에 따라 먼저 시장가(`ORD_DVSN=01`, `ORD_UNPR=0`)로 조회한다. 지정가(`00`)에는 종목 증거금률이 반영되지 않으므로 양의 정수 단가를 주면 한 번 더 조회해 `limitReference`에만 담는다.
- 주문 쪽에서 실전 조회 결과를 연결할 때 `AccountReader.Capacity.buyingPower`와 `maxBuyQuantity`에는 각각 `BuyingPower.buyableAmountKrw()`와 `buyableQuantity()`를 사용한다. 지정가 참고값이 필요 없으면 단가를 생략해 한투 호출을 줄인다. 가상 주문은 Mock Server의 가상 잔고로만 검증한다.
- 매도는 종목이 일치하는 응답의 `ord_psbl_qty`만 사용한다. 보유량과 달라질 수 있다. 가능 수량이 0이면 그대로 반환한다. 응답 누락, 종목 불일치, 음수·소수 수량, 불완전한 연속 조회는 502로 처리한다.
- 두 요청은 인증된 GET 조회만 실행한다. 실전 조회 결과는 주문 Mock Server의 가상 한도나 잔고에 적용하지 않는다.

### 주문 테스트용 가상 계좌

주문 담당자는 `local,order-mock` 프로필에서 [MockOrderAccount](../src/main/java/com/stock/api/account/MockOrderAccount.java)를 주입해 가상 계좌를 초기화한다. `prod`에서는 사용할 수 없다. 이 서비스는 실제 계좌 ID, 계좌번호, 인증 정보와 한투 클라이언트에 접근하지 않는다. 실전 조회 API는 그대로 실전 전용이며 브라우저에서 테스트 대상을 고를 수 없다.

```java
var seed = mockOrderAccount.initialSnapshot("005930", 70000L);
```

```json
{"environment":"MOCK","symbol":"005930","depositKrw":1000000,"heldQuantity":10,"buyableAmountKrw":800000,"buyableQuantity":11,"sellableQuantity":8}
```

가상 예수금 100만 원 중 20만 원은 미체결 주문에 묶여 있다. 매수 가능 수량은 80만 원을 가상 단가로 나눈 정수 몫이다. 보유 종목은 `005930` 10주이고 2주가 매도 대기 중이다. 나머지 종목은 0주다. 초기값은 계좌당 한 번 적용하며 주문 이후의 변동은 팀 Mock Server가 별도 관리한다. 실전 조회 실패를 이 가상 응답으로 대체하지 않는다.

이 예시는 미체결 주문이 이미 있는 상태다. 예약 금액·수량이 0이어야 하는 Mock 서버에서는 총액과 보유 수량으로 초기화한 뒤 주문을 접수해 예약을 만든다. 예시의 예약분을 초기 잔고에 직접 넣거나 이중으로 차감하지 않는다.

### 가상 체결 전후 잔고 대조

[VirtualBalanceReconciliationTest](../src/test/java/com/stock/api/integration/VirtualBalanceReconciliationTest.java)는 로컬 Mock Server의 주문별 누적 체결 내역과 계좌 잔고를 HTTP로 각각 조회한다. 한투 인증 정보, DB, 녹화 파일 없이 실행할 수 있다.

```sh
./gradlew --offline test --tests 'com.stock.api.integration.VirtualBalanceReconciliationTest'
```

매수와 매도는 각각 위 예시와 같은 새 계좌에서 시작한다. 기존 미체결 주문으로 20만 원과 2주를 예약한 뒤, 같은 방향으로 7만 원에 2주와 4주를 주문한다. 두 주문에서 총 4주를 체결하고 같은 주문과 호가를 다시 보낸다. 이후 1주를 추가 체결하고 마지막 1주를 취소한다.

| 시점 | 매수 시 예수금 / 보유량 | 매도 시 예수금 / 보유량 |
|---|---|---|
| 주문 전과 접수 직후 | 1,000,000원 / 10주 | 1,000,000원 / 10주 |
| 4주 체결 후와 중복 전송 후 | 720,700원 / 14주 | 1,280,700원 / 6주 |
| 5주 체결 후와 잔량 취소 후 | 650,800원 / 15주 | 1,350,800원 / 5주 |

매수 체결가는 69,800원 3주와 69,900원 2주, 매도 체결가는 70,200원 3주와 70,100원 2주다. 수수료와 세금은 제외한다. 각 단계에서 주문별 최신 누적 내역을 한 번씩만 합산해 주문 전 잔고와 비교한다. 마지막 취소는 해당 주문의 예약만 풀고 기존 20만 원과 2주는 유지해야 한다.

불일치가 발생하면 테스트 보고서의 주문 방향·단계·누적 체결량·예상값·실제값을 기준으로 아래 항목을 확인한다. 원인이 확인되면 재현 단계와 수정 범위를 함께 기록한다.

| 차이가 난 항목 | 확인할 원인과 보정 범위 |
|---|---|
| 예수금 | 지정가로 대금을 계산했는지 확인하고 해당 가상 체결의 가격별 대금 합산을 점검한다. |
| 보유 수량 | 주문별 체결 ID 중복·누락을 확인한다. 서로 다른 주문에서 같은 ID를 쓸 수 있다. |
| 예약금·예약 수량·매매 가능량 | 미체결 잔량과 취소한 주문의 예약 해제분을 확인한다. 다른 주문의 예약은 유지한다. |

테스트는 잔고를 직접 덮어쓰지 않는다. 검증 결과와 가상 체결은 실전계좌 조회나 총자산 저장에 사용하지 않는다.

### 인증 흐름

```mermaid
sequenceDiagram
    participant C as 잔고·매매 가능량 서비스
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

- 연결 시 `KisBalanceClient.verifyAndConnect`는 제출한 키와 계좌로 전체 잔고 조회를 검증한다. 계좌번호를 고쳐 재시도하면 같은 회원·환경·앱키·시크릿의 HMAC으로 찾은 연결용 토큰을 발급 후 최대 60초까지 재사용한다. 매번 잔고 검증을 다시 하며 재시도로 기한이 연장되지 않는다. 토큰이 먼저 만료되면 재사용하지 않는다.
- 연결용 토큰은 일반 계좌 조회와 예약 갱신에서 사용하지 않는다. 신규 연결과 재연결 모두 DB 커밋 후 계좌별 캐시에 등록하고 연결용 캐시에서 제거한다.
- 연결 후에는 [KisAccountResolver](../src/main/java/com/stock/api/auth/KisAccountResolver.java)가 매 요청마다 회원과 계좌를 함께 확인한다. 캐시 적중 시에도 소유권과 암호문을 검증한다. `users.kis_connected_at`으로 권한을 판단하지 않는다.
- [KisGateway](../src/main/java/com/stock/api/kis/KisGateway.java)가 [실전 호스트](https://github.com/koreainvestment/open-trading-api/blob/main/kis_devlp.yaml) `https://openapi.koreainvestment.com:9443`와 인증 헤더를 관리한다. 호출자가 URL, 헤더, 거래 ID를 지정할 수 없다. REST 접근 토큰과 WebSocket 접속키는 별개다. 실시간 접속키와 호출량 제어는 민희 담당이다.
- 조회를 추가할 때는 `KisReadRequest` 안에 결과 타입과 요청 레코드를 선언한다. `KisGateway`에 고정된 GET 경로·거래 ID를 추가하고 `KisReadSession`에서 도메인 값으로 변환한다. HTTP 대역으로 경로, 토큰 재사용, 권한 거부와 오류 처리를 확인한다. 주문 요청을 이 목록에 추가하지 않는다.

## 계좌별 하루 손실 한도

국내주식 실전계좌의 성과 분석에 사용한다. 회원 공통 매수 한도의 `loss_limit_reached`와 별도로 관리한다. 이 설정은 실전 주문의 허용·차단에 관여하지 않는다. 계좌 연결과 같은 세션·필수 동의·소유권 검사를 적용한다. 설정·이력·리포트 요청 자체로는 한투에 접속하지 않는다.

1. GET에서 `data.latestVersion`과 현재 한도 `current`, 상향 예약 `scheduled`를 확인한다. 최초에는 버전 0이며 두 한도 모두 `null`이다.
2. PUT 본문에 양의 정수 원화 금액과 조회한 최신 버전을 넣는다. 최초 설정의 예는 `{"limitKrw":100000,"expectedVersion":0}`이다. 응답은 GET과 같다. 409가 발생하면 다시 조회해 다른 화면에서 저장한 변경을 확인한다.
3. `version`은 요청 순서, `changedAt`은 변경 시각, `effectiveAt`은 적용 시작 예정 시각이다. 최초 설정과 하향은 즉시, 현재 적용 금액보다 높은 요청은 한국 시간 다음 날 0시부터 적용한다. 적용 시각이 지난 버전 중 가장 큰 버전이 유효하다.
4. 예를 들어 현재 10만 원이고 내일 20만 원 예약이 있으면 15만 원으로 바꿔도 내일 적용한다. 10만 원을 선택하면 예약을 취소하고 8만 원을 선택하면 즉시 낮춘다. 마지막 요청과 같은 금액은 버전을 추가하지 않는다.
5. 이력의 `items`는 대체된 예약을 포함해 보관한다. `nextBeforeVersion`이 있으면 다음 요청의 `beforeVersion`에 넣는다. 해당 버전 미만의 기록만 반환한다.

`today`는 한국 날짜 기준 오늘의 [손실 한도 관측값](performance-reports.md#손실-한도-근접일과-도달일)이다. 관측이 없으면 `null`이다. 한도 변경 뒤 첫 관측 전에는 `today.latest.policyVersion`이 `current.version`과 다를 수 있다. 이때 이전 관측의 잔여액을 새 한도의 잔여액으로 표시하지 않는다.

### 장중 관측

- [환경 변수](runtime.md) `LOSS_LIMIT_OBSERVATION_ENABLED`의 기본값은 `false`다. 과거 매매 이력 수집과 별개로 동작한다. `local` 또는 `prod,google`에서 명시적으로 켜야 한다. 시연·모의 프로필이나 운영과 로컬을 함께 켜면 실행하지 않는다.
- [등록한 정규장 시간표](../src/main/resources/krx-regular-sessions.properties)에 있는 날만 개장부터 폐장 5분 뒤까지 5분 간격으로 확인한다. 시간표에 없는 날짜에는 동작하지 않는다. 유효한 한도가 있는 활성 실전계좌마다 개인 인증으로 당일 주문과 매매손익을 조회한다. 페이지가 여러 개면 추가 호출이 발생한다.
- 조회 중 날짜 또는 적용 버전이 바뀌거나 계좌가 해제되면 해당 관측을 저장하지 않는다. 조회 실패나 자료 불일치는 다음 주기에 재시도한다. 한 계좌의 실패로 다른 계좌의 수집을 중단하지 않는다. 누락된 시각의 기록을 사후에 생성하지 않는다.

## 계좌 변동

`GET /api/accounts/{accountId}/asset-changes?from=2026-12-28&to=2026-12-30`

한국 날짜 양끝 포함 최대 366일, 오늘까지 조회한다. 로그인과 필수 동의가 필요하며 본인의 연결된 한투 실전계좌만 조회할 수 있다. 잘못된 기간은 400, 타인·모의·해제 계좌는 404다. 한투 호출이나 저장 작업을 일으키지 않는다.

`data`는 `accountId`, `environment`(`REAL`), `from`, `to`, `changes`를 담는다. 기록이 없는 기간은 빈 배열이다. `changes`에는 스냅샷이 있는 날만 오름차순으로 들어간다. 조회 시작일 직전 기록은 계산에만 사용한다.

| 일별 필드 | 의미 |
| --- | --- |
| `tradingDate`, `fetchedAt`, `snapshotStatus`, `totalAssetsKrw` | 거래일, 잔고 조회 완료 시각, 종목 합계 대조 상태, 총자산 |
| `comparisonStatus` | `AVAILABLE`은 직전 거래일 기록 있음, `NO_PREVIOUS_SNAPSHOT`은 과거 기록 없음, `SNAPSHOT_GAP`은 직전 거래일인지 확인 불가 |
| `previousTradingDate`, `previousSnapshotStatus`, `previousTotalAssetsKrw` | 비교한 거래일과 대조 상태, 이전 총자산. 비교 불가 시 모두 null |
| `totalAssetsChangeKrw`, `evaluationPnlChangeKrw` | 총자산과 평가손익 각각의 당일 값에서 직전 거래일 값을 뺀 금액. 비교 불가 시 null |
| `orderFills` | 해당 날짜의 매수·매도 체결 수량과 대금. 잔량 취소 주문도 실제 체결분만 합산한다. 체결 행이 없으면 null |
| `trades` | 같은 날짜의 [증권사 매매손익 합계](trading-history.md#실현손익과-거래-금액). 주문 체결 대금과 중복 합산하지 않는다. |
| `tradeStatus` | `UNCOLLECTED`는 미수집, `NO_TRADES`는 수집 완료 후 거래 없음, `INCOMPLETE`는 매도 손익 누락 또는 주문 체결과 손익 자료 불일치, `REPORTED`는 증권사 매매손익 집계 |
| `cashFlow` | 두 잔고 조회 완료 시각 사이의 외부 입금(`depositsKrw`), 출금(`withdrawalsKrw`), 순입금(`netFlowKrw`). 확인된 0건은 `VERIFIED`와 0원, 근거 부족은 `UNVERIFIED`와 금액 세 개 모두 null |
| `changeExcludingCashFlowKrw` | 총자산 차액 − 순입금. 비교 불가 또는 입출금 미확인 시 null |
| `unexplainedChangeKrw` | 입출금 제외 변동액 − 평가손익 변화 − 실현손익. 계산 자료가 부족하거나 매매 자료가 불일치하면 null |

예를 들어 총자산이 82,000원 늘고 입금 100,000원, 출금 30,000원이 확인되면 순입금은 70,000원이고 입출금 제외 변동은 12,000원이다. 평가손익이 5,000원 늘고 실현손익이 7,000원이면 잔차는 0원이다. 입출금을 확인할 수 없다면 총자산 차액 82,000원은 그대로 제공하고 입출금 제외 변동과 잔차를 비워 둔다.

- 직전 거래일은 등록된 KRX 시간표를 사용한다. 시간표 밖에서는 주말만 건너뛴 인접 평일을 비교하며 그 외 공백은 미확인으로 둔다. 누락일에 현재 잔고를 채우지 않는다.
- 매매는 해당 거래일의 최신 수집 버전 기준이다. 장마감 이후 체결, 배당, 이자, 결제 시차 등으로 잔차가 생길 수 있다. 잔차를 입출금으로 추정하지 않는다. 평가손익 변화에는 매도로 사라진 미실현손익도 반영된다. 매매대금을 수익으로 더하거나 증권사 실현손익에서 비용을 다시 빼지 않는다.
- [입출금 자료](database.md#계좌-입출금-명세)는 별도 수집기가 확인한 구간만 사용한다. 이 버전은 내부 저장 경로만 제공하며 실전 입출금 자동 수집은 연결되어 있지 않다. 따라서 기존 잔고와 매매 이력만 있는 계좌의 입출금은 미확인으로 표시된다.

## 기간별 매매 내역 보관

[매매 이력 수집](trading-history.md#과거-매매-이력-자동-저장)과 잔고 저장은 별도 설정이다. 기간별 주문과 매매손익의 `source`는 요청한 모든 날짜가 저장되어 있으면 `STORED`, 한투 직접 조회면 `BROKER`다. 두 경로 모두 연결된 본인 계좌에서만 사용할 수 있다.

## 장마감 자동 저장

`local` 또는 [운영 `prod,google`](production-runtime.md)에서 `ASSET_SNAPSHOT_ENABLED=true`일 때 [예약 작업](../src/main/java/com/stock/api/account/AssetSnapshotJob.java)이 동작한다. 기본값은 `false`이고 시연·모의 환경에서는 실행하지 않는다. 활성화하면 로그인 세션 없이 실제 계좌 조회가 발생할 수 있다.

1. [날짜별 KRX 정규장 시간표](../src/main/resources/krx-regular-sessions.properties)에 한국 날짜가 있고 선택한 공급자의 개장일 조회에서도 당일 개장이 확인돼야 한다. 시간표는 확인된 날짜를 계속 추가해야 한다. 미등록일과 휴장일에는 저장하지 않는다.
2. 마감 5분 후부터 30분이 되기 전까지 한국 시각 5분 단위로 실행한다. 15시 30분 마감일이면 15시 35분부터 15시 55분까지 최대 5회다. 서버가 꺼져 있던 날은 다음 날 잔고로 채우지 않는다.
3. 가입을 마친 회원(`ACTIVE`)의 연결된 한투 실전계좌 중 인증 정보가 있고 당일 기록이 없는 계좌가 있으면 [공용 시세 공급자](production-runtime.md)로 개장일을 한 번 확인한다. 서버 시세 설정이 없거나 개장일 확인에 실패하면 개인 키로 대체하지 않고 이번 실행을 건너뛴다. 키움 모드는 [실전 개장 확인 기록](kiwoom-ingest.md#거래일과-장마감-저장)을 사용한다. 한투 모드에서는 개장 여부가 비어 있는 응답을 4분만 캐시해 다음 5분 주기에 재조회한다.
4. 개장일이 확인되면 각 회원의 계좌 인증으로 잔고를 조회한다. 가상 체결과 가상 잔고는 사용하지 않는다. 조회가 허용 시간을 넘기거나 계좌 연결이 해제되면 저장하지 않는다.
5. 조회 완료 후 [계좌 요약과 종목 내역](database.md#일별-실전계좌-잔고)을 계좌별 한 트랜잭션으로 저장한다. 활성 종목 하나로 연결할 수 없는 보유 종목도 `stock_id`만 비우고 종목코드와 수량·금액을 남긴다. 저장 실패 시 해당 계좌만 취소하고 다음 실행 때 다시 시도한다. 동시 실행 시 먼저 커밋된 기록을 보존한다.

보유 종목의 매입금액·평가금액·평가손익 합계를 한투 계좌 요약의 세 값과 각각 대조한다. 일치하면 `CONFIRMED`, 다르면 `MISMATCH`로 원본을 보존하고 스냅샷 ID와 불일치 항목을 로그에 남긴다. 이 상태는 같은 응답 안의 합계 검증만 나타낸다. 전일 대비 체결·입출금 검증은 포함하지 않는다.

총자산은 한투 총평가금액을 그대로 사용한다. 마감 뒤 조회한 잔고라서 마감과 조회 사이의 변동이 반영될 수 있다. `fetched_at`에는 마지막 페이지 조회 완료 시각을 저장하고, 한투 평가 기준 시각이 제공되지 않아 `valuation_at`은 비워 둔다.

## 저장과 갱신

- 재연결하면 같은 회원·계좌번호·상품코드의 기존 `account_ref`로 새 인증 정보를 암호화한다. DB 커밋 후 이전 토큰을 캐시에서 지우고 검증에 쓴 토큰을 등록한다. 새 키 검증이나 저장이 실패하면 기존 인증 정보를 유지한다.

- AES-256-GCM으로 앱키·시크릿·계좌번호·상품코드·HTS ID를 함께 암호화한다. 매번 12바이트 nonce를 생성하고 128비트 인증 태그를 암호문과 함께 저장한다. 회원 ID, 증권사, 환경, 계좌 UUID, 키 버전을 추가 인증 데이터로 사용한다. [Java Cipher 규격](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/Cipher.html)과 [OWASP 키 관리 지침](https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html)을 참고한다.
- 중복 확인은 별도 키로 회원·증권사·환경·계좌번호·상품코드의 HMAC-SHA-256을 계산한다. 외부 검증 후 회원 행을 잠가 동시 등록을 직렬화한다. 사용자 해제 요청은 해당 계좌의 서비스 기록까지 한 트랜잭션에서 삭제하고 커밋 후 토큰 캐시와 체결 구독을 정리한다.
- 한투 시세 모드의 시세와 개장일 조회는 `KisServerQuotes`가 별도로 관리하는 서버 토큰을 사용한다.
- 개인 계좌 접근 토큰은 단일 서버 메모리에만 둔다. 회원·환경·계좌번호·상품코드·앱키·시크릿으로 만든 HMAC 참조를 캐시 키로 사용한다. 같은 계좌의 잔고·매매 가능량 조회는 토큰과 갱신 잠금을 공유한다. [한투 인증 응답](https://github.com/koreainvestment/open-trading-api/blob/main/examples_user/kis_auth.py)의 만료 시각을 한국 시간으로 읽는다. 재시작 후 첫 조회에서 다시 발급한다. 30초 간격으로 캐시를 검사해 만료 5분 전부터 갱신한다. 갱신 중 일시 장애가 발생하면 아직 유효한 토큰만 재사용한다.
- 한투 조회가 무효 토큰(`EGW00121`) 또는 만료 토큰(`EGW00123`)을 반환하면 해당 토큰을 제거하고 한 번만 재시도한다. 공통 조회는 소유권 확인부터, 연속 조회는 첫 페이지부터 다시 시작한다. 두 코드가 번갈아 와도 총 재시도 횟수는 한 번이며 두 번째 거부는 502다. 발급 요청 자체의 거부, 시간 초과, 일반 인증 실패는 자동 재시도하지 않는다. 호출 제한은 503으로 전달한다.
- 한투 오류 응답은 거래 식별자 `tr_id`와 형식을 확인한 `msg_cd`만 기록한다. 토큰 발급은 `tr_id=TOKEN`이며 발급 오류의 `error_code`도 같은 방식으로 처리한다. 오류 코드를 확인할 수 없으면 `UNKNOWN`으로 남긴다. `msg1`, 헤더, 요청 URL, 본문, JDBC 바인딩 값은 기록하지 않는다.
- 전체 검증은 분리된 PostgreSQL을 지정하고 `./gradlew build`로 실행한다. `BrokerAccountTests`는 테스트 전용 세션과 루프백 HTTP 서버를 사용한다. 실제 한투 키와 구글 계정은 필요 없다.
