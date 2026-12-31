# 국내주식 기간별 매매 내역과 실현손익

잔고·주문 화면은 주문별 수량과 누계가 있는 `GET /api/accounts/{accountId}/orders`를 사용한다. 성과 화면은 매매일별 내역과 실현손익이 있는 `GET /api/accounts/{accountId}/trade-profits`를 사용한다. 각 요청은 따로 실행할 수 있다.

## 공통 요청 조건

[개인 계좌 조회](accounts.md)와 같은 세션, 필수 동의, 본인 명의의 연결된 실전계좌가 필요하다. `local`에서 `prod`와 `demo`가 꺼져 있을 때 사용한다. 두 경로 모두 조회 전용이며 주문 전송, 체결 원장 갱신, 가상 자산 합산, DB 이력 적재를 하지 않는다.

| 파라미터 | 규칙 |
| --- | --- |
| `from`, `to` | 필수. 한국 날짜 `YYYY-MM-DD`로 입력한다. 양끝을 포함하며 오늘까지만 허용한다. 한 요청은 최대 366일이다. |
| `symbol` | 선택. 국내주식 코드 6자리로 숫자·영문 대문자를 허용한다. 예를 들어 `005930`이나 `0001A0`을 지정한다. 생략하면 전체 종목이다. |
| `side` | 주문 조회 전용. `BUY`, `SELL` 중 하나를 지정한다. |
| `status` | 주문 조회 전용. `PENDING`, `PARTIALLY_FILLED`, `FILLED`, `CANCELLED`, `REJECTED`, `UNKNOWN` 중 하나를 지정한다. |

응답은 `data` 안에 `accountId`, `environment`(`REAL`), `from`, `to`, `fetchedAt`과 해당 내역을 담는다. `fetchedAt`은 조회 완료 시각이다. 휴장일을 다른 날짜로 치환하지 않는다. 366일은 서비스의 요청당 제한이며 한투가 특정 기간의 기록을 모두 보관한다는 보장은 없다.

## 주문별 매매 내역

```http
GET /api/accounts/42/orders?from=2026-09-01&to=2026-12-28&symbol=005930&side=BUY&status=PARTIALLY_FILLED
```

- `data.orders`는 주문 시각 최신순의 배열이다. [당일 주문의 필드 정의](accounts.md#당일-주문-내역)를 그대로 쓴다. 기존 당일 API의 `data.history.orders` 경로도 유지한다.
- 한 주문이 2주와 3주로 나뉘어 체결되면 `filledQuantity`는 누적 5주다. `orderedAt`은 주문 시각이다. 부분 체결 후 잔량이 취소되면 `CANCELLED`에도 체결 대금이 있을 수 있다. 실제 매매가 있는 행을 고르려면 `filledQuantity > 0`을 확인한다.
- 주문번호는 거래일이 다르면 반복될 수 있다. 회원·계좌·거래일·지점·주문번호와 주문 조건이 원장에 맞는 건만 `orderId`, `clientOrderId`를 돌려준다. 외부 주문처럼 매칭할 수 없으면 둘 다 null이다. 기간 조회의 `cancelable`은 항상 false다.
- [한투 주식일별주문체결조회 공식 예제](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_daily_ccld/inquire_daily_ccld.py)의 실행 코드를 따른다. 한국 기준 조회일에서 달력상 3개월을 뺀 날부터 `TTTC0081R`, 그 전날까지 `CTSC9215R`을 사용한다. 경계를 넘으면 두 구간의 연속조회 키를 따로 관리한다.

## 실현손익과 거래 금액

```http
GET /api/accounts/42/trade-profits?from=2026-12-01&to=2026-12-28&symbol=005930
```

[한투 기간별 매매손익](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_period_trade_profit/inquire_period_trade_profit.py)의 [종목별 응답](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_period_trade_profit/chk_inquire_period_trade_profit.py)을 사용한다. 조회 기간 전에 산 주식을 기간 중 매도한 경우에도 해당 매도일의 증권사 실현손익을 사용한다. 현재 잔고나 현재 평단을 과거 거래에 대입하지 않는다.

| 응답 필드 | 사용처 |
| --- | --- |
| `data.trades[]` | 매매일·종목·매매 구분·대출일별 집계. `tradingDay`, `symbol`, `name`, `tradeType`, `loanDate`, `purchasePriceKrw`, `sellPriceKrw`, `profitRatePct`와 아래 금액·수량 필드를 제공한다. |
| `data.daily[]` | 거래가 있는 날의 `tradingDay`와 `totals`. 최신순으로 반환한다. 매수만 한 날은 `sellQuantity`가 0이다. |
| `data.bySymbol[]` | 종목별 `symbol`, `name`, `totals`. 현재 잔고에 없는 종목도 포함하며 종목코드 오름차순이다. |
| `data.totals` | 요청 범위 전체의 매수·매도 수량, 금액, 실현손익, 수수료, 세금 합계다. |

예를 들어 지난달에 산 주식 2주를 이번 달에 팔고 다른 주식을 추가 매수했다면 `data.totals`는 다음처럼 표시될 수 있다.

```json
{
  "buyQuantity": 3,
  "buyAmountKrw": 210000,
  "sellQuantity": 2,
  "sellAmountKrw": 144000,
  "realizedProfitKrw": 3900,
  "feeKrw": 40,
  "taxKrw": 60
}
```

증권사가 반환한 실현손익은 3,900원이다. 매수 대금 210,000원을 손실로 처리하거나, 수수료·세금 100원을 3,900원에서 자동으로 다시 빼지 않는다. 해당 종목·매매일에 여러 주문이 있어도 실현손익을 각 주문에 복제하지 않는다. 이 값에 배당·이자·평가손익·입출금은 합산하지 않는다.

### 누락과 합계 검증

- 합계는 상세 행에서 계산한다. 매도 행의 실현손익이 빠지면 해당 합계는 null이다. 매수만 한 행의 미제공 손익은 합계를 막지 않는다. 수수료와 세금도 하나라도 누락되면 해당 비용 합계가 null이다. 실제 0원과 구분해 표시한다.
- 단일 응답에서 매수·매도 수량과 대금이 모두 일치하면 증권사 합계로 누락된 기간 전체 값만 보완한다. 각 날짜나 종목에 임의로 배분하지 않는다. 여러 페이지의 합계를 더하지 않는다.
- 거래가 없는 정상 응답은 빈 배열과 0 합계다. 증권사 조회 실패나 응답 불일치를 빈 배열로 처리하지 않는다.
- 두 API 모두 페이지당 한 번의 조회를 사용하고 구간별 최대 100페이지까지 읽는다. 토큰 만료 시 같은 기간의 첫 요청부터 한 번 재시도한다. 날짜·종목 불일치, 중복 행, 반복 커서, 한도 초과 또는 중간 실패 시 부분 결과를 반환하지 않는다. 계좌가 도중에 해제되면 404다. [공통 응답과 오류 코드](runtime.md#mvc-오류-응답)를 참고한다.
