# KRX·NXT 실전 주문과 개인 체결 알림 연동

이 문서의 경로는 로그인·필수 동의가 완료된 로컬 및 [운영 환경](production-runtime.md)에서 사용한다. 운영에서는 실전 전송을 꺼도 기존 주문 상세·복구와 개인 SSE를 제공한다. [활성화 조건](after27-integration.md)과 [시세 구독 규격](market-websocket.md)을 함께 확인한다. 아래 예시 값은 모두 테스트용이다.

검색·관심종목·차트·음성·계좌 연동 순서와 실전 화면의 예시 데이터 제거 기준은 [프론트 실전 연동 명세](frontend-integration.md)를 따른다.

## 연결과 계좌 범위

먼저 [GET /api/trading/status](trading-status.md)로 주문 계좌와 검토 가능 여부를 확인한다. 주문 상세 API의 오류로 서버 모드를 추정하지 않는다.

- 탭에서 같은 출처의 `/ws/market`에 연결해 `{"type":"subscribe","symbol":"005930","venue":"KRX"}`를 보낸다. 계좌 ID나 한투 키를 이 요청에 담지 않는다.
- `subscribed.data.latestTrade`가 있으면 `receivedAt`, `freshness`, `tick`을 초기 표시용으로 사용한다. 없으면 다음 `trade`를 기다린다. 초기값은 분봉 거래량에 더하지 않는다. 호가와 체결은 현재 `revision`, 종목, 거래소, 거래일이 일치할 때만 표시한다.
- 시세의 `trade`는 시장 체결이다. 내 계좌의 체결은 아래 SSE와 주문 상세로 확인한다. 서버가 공통 시세 키와 회원별 개인 체결통보 연결을 분리한다. 다른 회원이 구독한 호가만으로 내 주문을 승인할 수 없다. 개인 통보 기능이 켜져 있으면 본인 계좌의 알림 SSE만으로도 한투 구독을 시작하고 유지한다. 인증된 시세 탭과 알림 SSE는 회원별 개인 연결 하나를 공유한다. SSE 연결 성공만으로 한투 구독 성공을 추정하지 않는다.
- REST와 SSE는 `/api/accounts/{accountId}`를 공통 경로로 쓴다. `accountId`는 서비스 내부 계좌 ID다. 세션 쿠키를 전송하고 POST에는 `X-CSRF-TOKEN`을 포함한다. 계좌를 바꾸거나 로그아웃하면 기존 EventSource와 이전 계좌의 대기 중인 요청을 정리한다.

## 주문 거래소 선택

- KRX와 NXT 모두 기존 주문 경로를 쓴다. 신규 주문은 시세 구독의 `venue`와 주문 초안 본문의 `venue`를 같은 값으로 명시한다. 기존 클라이언트가 주문 거래소를 생략하면 KRX로 처리한다. `INTEGRATED`는 시세 전용이다.
- NXT는 [애프터마켓 접속매매 시간](https://www.nextrade.co.kr/transactionSys/content.do)인 한국 시간 15:40 이상 20:00 미만에 신규 현금 지정가 매수·매도만 지원한다. NXT 미체결 주문은 취소할 수 있다. 정정은 지원하지 않는다. 시장가나 KRX로 자동 전환하지 않는다.
- `orderEnabled`는 계좌 상태다. [종목별 권한 조회](trading-status.md#종목과-거래소별-권한-확인)에 현재 차트의 `symbol`과 `venue`를 함께 보내면 `data.instrument.permitted`와 `maxQuantity`를 확인할 수 있다. NXT는 [서버의 별도 종목 권한과 장 상태](live-order-guard.md#nxt-애프터마켓)도 확인한다. 시세 구독에서 받은 거래소 이름만으로 주문을 활성화하지 않는다.
- 확인창에 `data.review.terms.venue`를 표시하고 선택한 거래소와 일치할 때만 제출한다. NXT를 선택했는데 거래소가 응답에 없다면 제출하지 않는다. 거래소를 변경할 때는 새 `clientOrderId`로 초안을 다시 만든다. 제출 시 원본 `review`를 그대로 유지한다.
- `X-Order-Venue` 헤더는 필요 없다. 기존 연동이 보낼 경우 본문 및 원장과 일치해야 한다. 헤더만으로는 NXT를 선택할 수 없다.
- 주문 상세는 `data.review.terms.venue`, 알림 목록과 SSE는 각 알림의 `venue`를 읽는다. 당일 주문내역은 `data.history.orders[].venue`를 사용하고 `null`은 미확인으로 표시한다. 같은 종목의 다른 주문은 `orderId`로 구분한다.

## 미체결 매도 취소 후 전량 매도

기준 경로는 `/api/accounts/{accountId}/live-orders`이다. 조회는 주문을 전송하지 않는다. 각 POST에 기존 세션과 CSRF 토큰이 필요하다.

1. `GET /sell-all?symbol=010140`로 당일 주문, 보유량 `heldQuantity`, 매도 가능 수량 `sellableQuantity`, 미체결 매도 목록 `pendingSells`, 다음 단계 `step`을 확인한다.
2. `REVIEW_CANCEL`이면 사용자가 선택한 `cancelable=true` 행 하나의 잔량에 대해 `POST /sell-all/drafts`를 호출한다. 원주문 경로와 주문번호를 그대로 보낸다. 외부 주문에는 로컬 원주문 ID가 필요 없다.
3. 사용자가 취소 내역을 확인한 뒤에만 기존 `POST /{review.id}/submit`에 서버가 반환한 `review`와 `confirmed=true`를 보낸다. `OPEN`은 취소 접수다. 주문 상세와 1번을 다시 조회한다. 취소보다 체결이 빨랐다면 변경된 보유량을 확인한다.
4. `REVIEW_SELL`이면 `heldQuantity`와 `sellableQuantity`가 일치한다. 사용자가 선택한 매도 방식과 수량으로 새 `POST /sell-all/drafts`를 호출한다. KRX는 `MARKET` 또는 `LIMIT`, NXT는 지원 시간에 `LIMIT`만 받는다. 시장가는 가격을 생략한다. SOR 원주문을 취소해도 신규 매도 경로는 별도로 선택한다.
5. 새 매도 확인창에서 최종 확인 후 3번과 같은 제출 경로를 사용한다. 반환된 승인 내용을 재사용하거나 수량을 자동으로 변경하지 않는다. 보유량·잔량이 달라졌다면 다시 조회한다. 주문 상세의 `FILLED`와 1번의 `NO_POSITION`을 함께 확인한다. 주식 잔고가 0이라는 사실로 출금 가능 여부를 판단할 수 없다.

두 초안의 요청 예시다. 각 단계에서 새 UUID와 실제 거래일을 쓴다. 취소는 해당 주문의 잔량, 전량 매도는 현재 보유량을 `expectedQuantity`에 넣는다.

```json
{"clientOrderId":"73d241ac-b620-41b5-9b9c-a1a3f0bab749","tradingDay":"2026-12-24","symbol":"010140","kind":"CANCEL","venue":"SOR","originalOrderNo":"0000000007","expectedQuantity":1}
```

```json
{"clientOrderId":"f1356a20-ee08-4171-bdc5-aee472276ce9","tradingDay":"2026-12-24","symbol":"010140","kind":"MARKET","venue":"KRX","expectedQuantity":3}
```

| 다른 step 값 | 화면 처리 |
| --- | --- |
| WAIT_FOR_CANCEL | 취소 결과 대기. 주문 내역에서 사라졌다는 이유로 매도하지 않는다. |
| WAIT_FOR_SELL | 이미 전량 매도가 접수됐거나 부분 체결됐다. 주문 상세를 확인한다. |
| CHECK_REQUIRED | 응답 불명, 수량 불일치, 다른 매수·정정 진행 등으로 주문 상태 확인이 필요하다. 자동 재전송하지 않는다. |
| LOCKED | 세션과 주문 권한을 확인한다. |
| NO_POSITION | 현재 조회한 보유량과 미체결 주문이 없다. |

## 주문 확인

| 메서드와 상대 경로 | 동작 |
| --- | --- |
| [`GET /limit-reference?symbol=005930&side=BUY&quantity=1&venue=KRX`](voice-limit-reference.md) | 현재 로그인 세션의 차트에서 지정가 후보를 읽는다. 주문 초안 생성과 제출은 별도다. |
| `GET /order-capacity?symbol=005930&limitPriceKrw=70000` | `buyableAmountKrw`와 `buyableQuantity`는 시장가 기준이다. 지정가를 주면 `limitReference`에 해당 가격의 금액과 수량도 온다. `sellableQuantity`는 매도 가능 수량이다. |
| `POST /live-orders/drafts` | 주문 조건을 보내고 `data.review` 전체와 `data.state`를 받는다. |
| `POST /live-orders/{id}/submit` | 사용자의 최종 확인 후 원본 `data.review`를 `review`에 그대로 담고 `confirmed`를 true로 보낸다. |
| `GET /live-orders/{id}` | 저장된 `data.review`와 `data.state`를 읽는다. 한투로 주문을 보내지 않는다. |
| `POST /live-orders/{id}/recover` | 접수 불명 주문을 본문 없이 대조한다. [접수 복구 조건](live-receipt-recovery.md)을 따른다. |
| `GET /orders/today`, `GET /balance` | 당일 주문 내역 및 잔고를 갱신한다. 한투 조회를 유발하므로 같은 계좌의 연속 알림은 묶어서 처리한다. |

신규 지정가 초안 예시

```json
{
  "clientOrderId": "b373d32b-11c1-4cc0-9080-a625eedfd003",
  "tradingDay": "2026-12-24",
  "kind": "LIMIT",
  "venue": "NXT",
  "symbol": "005930",
  "side": "BUY",
  "quantity": 1,
  "limitPrice": 70000
}
```

- `clientOrderId`는 요청별 UUID다. 주문 상세와 제출에 쓰는 `id`는 서버가 반환한 `review.id`이며 SSE의 `orderId`와 같다. 정정·취소의 `originalClientOrderId`에는 원주문을 생성한 클라이언트 UUID를 쓴다.
- **KRX·NXT·SOR 취소**는 [당일 주문](accounts.md)의 `cancelable=true`인 원주문 행을 기준으로 한다. 차트와 무관하게 행의 `venue`, `side`, `symbol`과 조회일을 그대로 사용한다. SOR은 기존 주문 조회·취소만 지원한다.
- `kind=CANCEL`, 새 `clientOrderId`, `originalOrderNo=orderNo`(선행 0을 유지한 문자열), `originalClientOrderId=clientOrderId`를 보낸다. 외부 주문은 마지막 필드를 생략하거나 null로 보낸다. 전량 취소는 `quantity=remainingQuantity`이고 가격은 보내지 않는다. 예시 값은 실제 주문에 사용하지 않는다.

```json
{
  "clientOrderId": "2934ad52-1027-4d5f-8bbb-d3ee6902afa3",
  "tradingDay": "2026-12-24",
  "kind": "CANCEL",
  "symbol": "005930",
  "venue": "SOR",
  "side": "SELL",
  "quantity": 1,
  "originalOrderNo": "0000000007",
  "originalClientOrderId": null
}
```

- 초안과 최종 제출은 기존 경로를 사용한다. 확인창에서 계좌, 주문번호, 경로, 매매 방향과 취소 수량을 확인하고 사용자의 최종 확인 후에만 원본 `review`와 `confirmed=true`를 제출한다.
- 외부 주문 및 NXT 취소는 당일 내역과 취소 가능 수량을 다시 확인한다. KRX 정규장 중 장 상태를 확인하고, NXT·SOR은 NXT 애프터마켓도 확인한다. 경로가 달라지거나 잔량이 바뀌면 제출하지 않는다.
- 취소 접수 `OPEN` 이후 `review.id`로 주문 상세와 당일 내역을 다시 조회한다. 주문 상세 `CANCELED`와 내역 `CANCELLED`를 구분한다. 외부 주문에 앱 주문 ID나 체결 SSE가 있다고 가정하지 않는다. 접수 불명 시 자동 재전송하지 않는다.
- `review`에는 `id`, `accountId`, `terms`, `riskPrice`, `expiresAt`, `estimatedPrice`, `expectedAmount`, `projectedWeightPercent`가 있다. 예상 금액과 실제 체결 대금은 다를 수 있다. 미확인 값은 0으로 표시하지 않는다.
- 빈 가격을 1원으로 채우지 않는다. 초안은 당일 가격 범위, 권한, 호가 단위를 확인한다. 제출 시 서버가 장 상태·시세·한도·잔고를 다시 확인한다. 수동 신규 지정가는 호가 지연이나 한쪽 호가 부재만으로 버튼을 잠그지 않는다. 유효한 최우선 호가로 최초 지정가를 채울 수 있다. 호가가 비거나 지연되면 임의의 가격을 넣지 않고 사용자가 수정한 가격은 이후 시세로 덮어쓰지 않는다. 시세 채널 단절, 종목·시장 불일치, 체결 복구 중에는 차단한다. 이 기준을 시장가·정정·취소에 적용하지 않는다.
- 사용자가 확인한 신규 지정가 매수는 입력한 가격으로 조회한 가능 수량과 현금으로 살 수 있는 수량 중 작은 값을 적용한다. 현금은 시장가·지정가 응답의 주문 가능 현금과 미수 없는 금액 중 최솟값이다. 시장가 수량이 0이면 상한가 기준 계산 때문에 0인지 추가 확인한다. 프론트는 수량을 임의로 줄이거나 늘리지 않는다. 매도는 한투의 매도 가능 수량을 사용한다.

## SSE와 재연결

운영 연결은 기본 30분, 로컬은 기본 5분 후 종료된다. 운영에서는 `LIVE_NOTIFICATIONS_STREAM_TIMEOUT_MS`로 양수 밀리초를 지정한다. 알림이 없을 때 약 15초마다 보내는 `keepalive` 주석은 프록시 유휴 종료를 예방하며 전체 연결 제한과 알림 ID는 바꾸지 않는다. 연결 제한에 도달해도 같은 계좌의 마지막 ID부터 이어 받는다.

1. `GET /live-notifications`로 최근 100건을 읽는다. `data`는 최신순 배열이다. 이전 페이지는 `?before={최소 id}`로 받는다.
2. `GET /live-notifications/stream?after={최대 id}`에 EventSource를 연결하고 `live-notification` 이벤트를 구독한다. 최초 목록이 비면 0을 쓴다. 연결이 잠시 끊기면 브라우저가 보낸 `Last-Event-ID`가 쿼리보다 우선한다. 새 객체를 만들 때는 해당 계좌에서 처리한 마지막 ID를 쓴다.
3. 아래 이벤트의 `data`는 알림 객체 하나다. REST 응답의 `data` 래퍼가 없다. 계좌별로 SSE ID를 중복 제거하고 `orderId`로 주문 상세를 다시 읽는다. 동시 요청이 있다면 완료 후 최신 상태를 한 번 더 확인한다. 늦게 도착한 응답으로 완료 상태를 되돌리지 않는다.
4. 읽음 처리는 `POST /live-notifications/{id}/read`로 요청한다. 성공 시 204다. 세션이 만료되면 재로그인하고 계좌 권한을 다시 확인한다.

```text
id: 42
event: live-notification
data: {"id":42,"orderId":"6c958edf-c5c2-4b20-a7fb-4279aaae9c08","symbol":"005930","venue":"NXT","kind":"FILL","side":"BUY","cumulative":1,"remainingQuantity":0,"averageFillPriceKrw":70000,"createdAt":"2026-12-24T01:00:02Z","readAt":null}

```

`FILL`은 누적 체결 수량, `REJECTION`은 누적 거부 수량이다. 전송 전 차단은 거부 수량이 0일 수 있다. 누계는 합산하지 않는다. 알림 목록과 SSE에 `side`, 해당 시점 잔량 `remainingQuantity`와 누적 평균 체결가 `averageFillPriceKrw`를 포함한다. 체결 대금 ÷ 누적 체결 수량을 소수점 이하 4자리로 반올림한다. 과거 기록이나 대금 미확인 시 평균가는 `null`이다. 수수료와 세금은 [정산 조회](live-order-rehearsal.md)에서 확인한다. `createdAt`은 알림 기록 시각이다. SSE는 약 1초마다 서버 DB에 커밋된 알림을 읽는다. 한투 REST를 매초 호출하지 않는다.

## 상태와 오류

| 결과 | 화면 처리 |
| --- | --- |
| `DRAFT` | 검토 단계. 조건을 바꾸면 새 초안을 요청한다. |
| 503 `ORDER_DRAINING` | 새 초안·제출 중단. 재접속 후 주문 상세를 조회하고 자동 재제출하지 않는다. |
| `SUBMITTING`, `UNKNOWN`, 409 `OUTCOME_UNKNOWN`, 전송 중 연결 유실 | 재전송을 막고 기존 주문 ID로 조회한다. 대조 결과의 `manualReviewRequired`가 true면 별도 확인이 필요하다. |
| `OPEN`, `PARTIALLY_FILLED` | 접수·부분 체결로 표시한다. 재연결 시 미완료 주문을 다시 읽는다. |
| `FILLED`, `CANCELED`, `REJECTED` | 해당 주문의 최종 상태를 반영한다. 취소와 접수는 별도 SSE 이벤트가 보장되지 않는다. |
| 409 `ORDER_UNAVAILABLE` | 신규 지정가 초안에서 호가 단위가 맞지 않으면(예: 70,001원) 잔고 조회 전 `requireLimit()`에서 차단한다. 초안은 저장되지 않는다. 이 경우 선택 필드 `reason`은 `INVALID_TICK`이다. 가격을 수정하고 다시 검토한다. |
| 409 `NXT_LIMIT`, `NXT_PRICE`, `NXT_CALENDAR`, `NXT_SESSION`, `NXT_TIME`, `NXT_STALE` | 가격·거래일·거래 시간과 NXT 시세를 확인한다. |
| 409 `NXT_DISCONNECTED`, `NXT_WRONG_VIEW`, `NXT_TRADE_UNSAFE` | 해당 계좌의 NXT 차트 구독과 애프터마켓 체결 채널의 동기화를 확인한다. |
| 409 `KRX_LIMIT`, `KRX_PRICE`, `KRX_CALENDAR`, `KRX_SESSION`, `KRX_TIME`, `KRX_STALE` | 전송 전 차단. 가격·거래일·장 상태와 데이터 시각을 확인한다. |
| 409 `KRX_DISCONNECTED`, `KRX_WRONG_VIEW`, `KRX_TRADE_UNSAFE` | 본인 차트의 종목과 거래소를 확인하고 시세 복구를 기다린다. |
| 409 `VI_ACTIVE`, `VI_UNCONFIRMED`, `ORDER_UNAVAILABLE` | 서버 메시지와 기존 주문 상태를 확인한다. 다른 주문 유형으로 자동 전환하지 않는다. |
| 403 `ORDER_LOCKED` | 다시 인증한다. |
| 503 또는 시간 초과 | 조회는 간격을 늘려 재시도한다. 제출 결과가 불명확하면 기존 주문을 확인한다. |

일반 오류 본문은 `status`, `code`, `message`로 구성된다. 서버가 주문을 자동 재전송하지 않으므로 프론트에서도 제출 요청에 자동 재시도를 설정하지 않는다.

## 프론트 연동 변경점

기존 응답의 HTTP 상태, `code`, `message`와 SSE 이벤트 이름은 유지한다. 배포 전에도 기존 응답을 처리할 수 있도록 `reason`을 선택 필드로 읽는다.

- `executionFeedConnected=false`는 개인 구독이 확인되지 않은 상태다. 주문 결과는 SSE와 주문 상세에서 갱신한다. 프론트에서 한투를 직접 폴링하거나 자동 주문을 재전송하지 않는다.
- `ORDER_UNAVAILABLE`은 상태 조회가 필요한 경우도 포함한다. `reason`이 없거나 알 수 없는 값이면 기존 오류 처리와 서버 메시지를 사용한다. 오류 코드만으로 미전송이나 재시도 가능 여부를 판단하지 않는다.
- `OUTCOME_UNKNOWN`, `SUBMITTING`, `UNKNOWN`은 종전과 같이 재전송을 차단하고 원주문을 조회한다. 동일 주문 ID의 늦은 알림이 와도 체결 수량을 이중 가산하지 않는다.

| 선택 필드 `reason` | 확인 항목 |
|---|---|
| `INVALID_TICK`, `PRICE_RANGE` | 지정가 호가 단위, 일일 가격 범위 |
| `SYMBOL_NOT_ALLOWED`, `QUANTITY_LIMIT`, `BUY_LIMIT` | 종목 허용 여부, 수량 및 매수 한도 |
| `INSUFFICIENT_BUYING_POWER`, `INSUFFICIENT_SELLABLE`, `CAPACITY_STALE` | 최신 주문 가능 금액과 수량 |
| `ROUTE_UNAVAILABLE` | 거래소 불일치, 지원하지 않는 주문 유형 또는 원주문 거래소 확인 |
| `MARKET_UNAVAILABLE` | 거래 시간, 거래소, 시세 및 적용 정책 |
| `REVIEW_MISMATCH`, `DRAFT_EXPIRED` | 확인한 조건과 초안 유효 시간 |
| `ORDER_STATE_CHANGED` | 기존 주문 상태 우선 조회 |
