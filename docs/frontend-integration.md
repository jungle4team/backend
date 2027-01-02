# 프론트 실전 연동 명세와 예시 데이터 제거 기준

[백엔드 #45](https://github.com/jungle4team/backend/pull/45) · `feat/krx-live-order-streams` · 로컬 실전 환경

**완료 기준**은 검색한 종목이 차트와 음성 주문 검토에 그대로 이어지고, 같은 Spring 세션으로 계좌·주문·체결 결과를 확인할 수 있는 것이다. 서버가 비어 있거나 응답하지 않으면 그 상태를 보여 준다. 이 문서는 기존 API의 연결 방법을 정리한다. [회원별 관심종목](watchlists.md)은 로그인 세션으로 동기화한다. 최신 [1주 음성 시연과 KRX 취소 변경 사항](live-order-rehearsal.md)을 먼저 확인한다. 아래 PR별 예시는 당시 커밋 기준이다.

## 1. 어떤 경로를 바꿀까

두 프론트 PR은 서로 다른 실행 경로를 갖는다. 아래 설명은 링크한 커밋 기준이다.

| 대상 | 확인한 경로 | 실전 화면에서 할 일 |
| --- | --- | --- |
| [#59 React](https://github.com/jungle4team/frontend/pull/59) | [종목 상수](https://github.com/jungle4team/frontend/blob/d2ccc5d000520d39b1db06d2512ba6fb74cedfbe/src/features/stock/mock.ts), `stockView.ts`, `agentActions.ts`, `features/chat/stocks.ts` | 기존 Spring 주문·SSE·시세 연동을 재사용한다. 검색, URL 진입, 채팅, 음성에서 로컬 목록에 없는 종목을 거절하는 검사를 같은 종목 API로 교체한다. [#58](https://github.com/jungle4team/frontend/pull/58)의 종목 권한·수량 제한과 거래소 전환 처리도 통합본에서 확인한다. |
| [#60 live-draft](https://github.com/jungle4team/frontend/pull/60) | [종목 로딩](https://github.com/jungle4team/frontend/blob/9b01c6612008855ea59b68d08b53ef2b50ebc69a/live-draft/artifact/app/main.js#L269), [계좌 조회](https://github.com/jungle4team/frontend/blob/9b01c6612008855ea59b68d08b53ef2b50ebc69a/live-draft/artifact/app/bank.js) | `/local/market/*`와 `/local/account/*`는 별도 서버를 거친다. 한투 실데이터가 보이더라도 Spring 연동 여부는 별도로 확인한다. 통합 화면에서는 아래 경로만 사용하고 조회 결과에 샘플 종목을 합치지 않는다. |
| 관심종목 | [#60 기본 목록과 브라우저 저장](https://github.com/jungle4team/frontend/blob/9b01c6612008855ea59b68d08b53ef2b50ebc69a/live-draft/artifact/app/core.js#L77-L83), #59 `features/stock/watch.ts` | 기본 즐겨찾기를 빼고 직접 추가한 종목만 표시한다. 목록은 `GET /api/watchlists`, 추가·삭제는 `PUT`·`DELETE /api/watchlists/{stockId}`로 처리한다. |

테스트용 데이터는 테스트·독립 시연 환경에 둘 수 있다. 실전 경로에서 빈 배열, 네트워크 오류, 로그인 만료를 샘플 응답으로 대체하지 않는다. 조회 중, 결과 없음, 조회 실패, 지원하지 않는 기능을 구분한다. 실제 0과 확인 불가도 구분한다.

## 2. 세션과 종목 검색

- [로그인](google-login.md) 환경에서 `/oauth2/authorization/google`로 시작한다. `GET /api/auth/me`의 `data.registered`, `kisConnected`, `csrfToken`을 사용한다. 401이면 로그인을 요청한다. 필요한 경우 `POST /api/auth/signup` 후 세션 정보를 다시 읽는다.
- `/api`, `/ws/market`, OAuth 진입과 콜백은 같은 Spring 서버에 연결한다. 세션 쿠키를 유지하고 POST에는 `X-CSRF-TOKEN`을 보낸다. `GET /api/accounts`로 본인 활성 계좌를 조회하고 `POST /api/accounts`로 연결한다. [계좌 요청 규격](accounts.md)을 따른다. 키와 계좌 인증값을 브라우저 저장소·로그·AI 요청에 남기지 않는다.
- [종목 검색](stocks.md)은 계좌 연결 전에도 가능하다. 검색어 또는 필터가 하나 이상 필요하다. 전체 목록이 필요하면 시장별로 `limit`과 `offset`을 사용한다. 기본 20건, 최대 100건이다.

| 용도 | 요청 |
| --- | --- |
| 이름 검색, 음성 후보 확인 | `GET /api/stocks?query=삼성중공업` |
| URL·관심종목·보유종목에서 코드로 진입 | `GET /api/stocks?query=010140` |
| 상장시장별 검색 | `GET /api/stocks?market=KOSPI&limit=100&offset=0` |

응답 `data[]`에서 `symbol`, `name`, `market`, `stockType`을 읽는다. `symbol`은 앞자리 0을 유지하는 6자리 문자열이다. `market`은 상장시장(KOSPI·KOSDAQ)이다. 시세·주문의 `venue`(KRX·NXT)와 분리한다. 부분 검색이므로 코드로 열 때는 정확히 일치하는 결과를 찾는다. 발화가 모호하면 후보를 보여 주고 다시 묻는다. 검색 결과 첫 행을 임의로 주문에 사용하지 않는다.

## 3. 차트와 주문 가능 상태

| 화면 | 데이터 출처 | 처리 |
| --- | --- | --- |
| 현재가·장 상태 | `GET /api/stocks/{symbol}/quotes?venue=KRX`, `GET /api/stocks/{symbol}/market-status?venue=KRX` | [시세 REST](market-rest.md)의 지원 시장, 기준일, 조회 시각을 확인한다. |
| 일봉·주봉 | `GET /api/stocks/{symbol}/candles` | `venue`, `period`, `basis`, `from`, `to`를 보낸다. 일봉은 `DAILY`, 주봉은 `WEEKLY`다. |
| 실시간 체결·호가·분봉 | [WebSocket](market-websocket.md) `/ws/market` | 연결 후 아래 구독을 보낸다. `source=LIVE`를 확인하고 현재 구독의 `revision`, 종목, 거래소, 거래일에 맞는 이벤트만 반영한다. |
| 계좌·종목별 주문 권한 | [주문 상태](trading-status.md) `GET /api/trading/status?symbol=010140&venue=KRX` | `mode=LIVE`, `accountConnected=true`, `orderEnabled=true`, `orderLocked=false`, `reason=READY`를 확인한다. 현재 종목·거래소의 `instrument.permitted`와 건당 `maxQuantity`도 확인한다. |

```json
{"type":"subscribe","symbol":"010140","venue":"KRX"}
```

종목·거래소를 바꾸면 이전 가격·수량 후보와 초안을 폐기하고 이전 요청의 늦은 응답은 무시한다. 같은 종목이라도 KRX와 NXT의 가격을 섞지 않는다. `INTEGRATED`는 시세 전용이다. 첫 호가 대기, 연결 단절, 구독 거절, 다른 차트 선택, 체결 복구 중에는 주문 준비 완료로 표시하지 않는다. 정상 구독 후 호가 지연·한쪽 호가 부재만으로 사용자가 직접 정한 신규 지정가를 계속 막지 않는다. 경고를 표시하고 주문 가능 여부는 서버가 다시 검증한다.

## 4. 음성에서 주문 검토까지

이하 상대 경로의 접두사는 `/api/accounts/{accountId}`다. `accountId`에는 서비스 내부 계좌 ID를 쓴다. 예시 종목과 가격은 테스트 입력이다.

1. **종목과 수량**. “삼성중공업 1주 사줘”는 종목 마스터에서 확인한 `010140`, `BUY`, `quantity=1`을 유지한다. “1주 사줘”처럼 종목을 생략했을 때만 현재 차트를 사용한다. 종목이 불명확하거나 수량이 빠졌으면 되묻는다. 수량 1주와 가격 1원을 혼동하지 않는다.
2. **가격**. 지정가를 말했으면 그 값을 유지한다. 가격을 생략했다면 `GET /limit-reference?symbol=010140&side=BUY&quantity=1&venue=SESSION`으로 후보를 조회한다. 선택한 시장이 있으면 `KRX` 또는 `NXT`를 쓴다. `SESSION`은 서버 지원 시간대에 따라 거래소를 고른다. 양 시장 최적가 비교나 신규 SOR 주문은 제공하지 않는다. 응답 거래소를 표시하고 같은 차트 구독을 확인한다. `reason=READY`이며 `expiresAt` 전인 `limitPriceKrw`만 최초 한 번 제안한다. 후보가 없으면 직접 입력을 요청하고 사용자가 편집한 값을 덮어쓰지 않는다.
3. **가능 수량**. `GET /order-capacity?symbol=010140&limitPriceKrw=15860`의 `limitReference.buyableAmountKrw`와 `limitReference.buyableQuantity`를 지정가 매수와 비율 버튼에 사용한다. 최상위 시장가 수량이 0이어도 지정가 수량을 별도로 본다. 매도는 `sellableQuantity`를 쓴다. 건당 상한도 적용하고 계산상 0주를 자동으로 1주로 올리지 않는다.
4. **검토**. `POST /live-orders/drafts`에 아래 형식으로 보낸다. 아래 NXT 예시는 앞의 KRX 차트에서 NXT로 전환해 구독과 종목 권한을 다시 확인한 경우다. 실제 거래일과 새 `clientOrderId`를 사용한다. `venue`는 구체적인 거래소로 명시한다. #45에서 NXT는 15:40 이상 20:00 미만(한국 시각) 애프터마켓 신규 지정가만 지원한다. NXT 정정은 지원하지 않는다. [KRX·NXT·SOR 취소](krx-live-frontend.md)는 원주문의 경로를 유지한다.
5. **제출**. `data.review.terms.venue`와 화면 선택을 대조하고 계좌·종목·방향·수량·가격·총액을 표시한다. 본인이 최종 확인한 경우에만 `POST /live-orders/{id}/submit`에 `review` 원본 전체와 `confirmed=true`를 보낸다. 음성 인식이나 화면 재진입으로 제출하지 않는다.

```json
{
  "clientOrderId": "b373d32b-11c1-4cc0-9080-a625eedfd003",
  "tradingDay": "2026-12-29",
  "kind": "LIMIT",
  "symbol": "010140",
  "venue": "NXT",
  "side": "BUY",
  "quantity": 1,
  "limitPrice": 15860
}
```

[음성 지정가 명세](voice-limit-reference.md)의 `request_limit_reference`는 AI와 프론트 사이에 제안한 이벤트다. Spring의 후보 조회 API는 구현돼 있다. AI는 예시 사전만으로 종목을 제한하지 않고 같은 종목 마스터로 확인하며, 프론트는 해당 이벤트 수신과 후보 조회를 연결해야 한다. 가격까지 명시한 기존 `open_order_review` 흐름은 유지한다.

## 5. 주문·알림·잔고 동기화

| 경로 | 사용 방법 |
| --- | --- |
| `GET /balance` | `data.depositKrw`, `totalAssetsKrw`, `holdings[]`로 잔고와 보유 수량을 채운다. 주문 가능 금액은 별도 조회한다. |
| `GET /orders/today` | `data.history.orders[]`에서 매수와 매도를 각각 보여 준다. 거래소가 비어 있으면 미확인으로 둔다. |
| `GET /live-notifications` → `GET /live-notifications/stream?after={id}` | 최근 목록의 최대 ID(없으면 0)부터 SSE `live-notification`을 받는다. 이벤트 `id`로 중복을 제거한다. 읽음은 `POST /live-notifications/{id}/read`다. |
| `GET /live-orders/{id}` | 알림의 `orderId`로 상세를 다시 읽고 해당 주문만 갱신한다. `cumulative`는 누적 수량이다. 같은 종목의 매수와 매도를 합치거나 알림 수량을 다시 더하지 않는다. |

체결 후 잔고·매도 가능 수량·매수 가능 금액·오늘 내역을 다시 읽는다. 알림의 `side`, `remainingQuantity`, `averageFillPriceKrw`를 표시하고 주문 상세와 대조한다. 체결가를 확인할 수 없으면 지정가로 대신 표시하지 않는다. SSE 연결과 한투 개인 체결통보 연결(`executionFeedConnected`)은 별개다. 계좌 전환·로그아웃 시 이전 연결과 계좌 캐시를 정리한다.

`OPEN`은 접수, `FILLED`는 전량 체결이다. `REJECTED` 기록만으로 이후 매도를 잠그지 않는다. `UNKNOWN`은 자동 재전송을 금지하고 [접수 대조](live-receipt-recovery.md)를 따른다. `409 ORDER_UNAVAILABLE`에는 `reason`이 있으면 활용하고 없으면 서버 메시지를 보여 준다. 자세한 상태와 오류는 [실전 주문·체결](krx-live-frontend.md)과 [오류표](runtime.md)를 따른다.

## 6. 관심종목과 화면 확인

- **[관심종목](watchlists.md)**. 종목 검색 결과의 `id`를 `stockId`로 쓴다. 두 변경 요청 모두 세션 쿠키와 `X-CSRF-TOKEN`이 필요하다. 204 응답은 JSON으로 파싱하지 않고 목록을 다시 읽는다. 기본 목록을 제거하고 빈 상태를 제공한다. 기존 브라우저 목록을 동의 없이 현재 회원에게 일괄 등록하거나 삭제하지 않는다. 보유종목·최근 조회·가격 알림을 관심종목으로 간주하지 않는다.
- **기타 화면**. 홈 뉴스·브리핑, 일부 분석·과거 수익률 등 근거 데이터가 없는 카드는 숨기거나 준비 중으로 표시한다. 보유 자산, 시세, 주문 내역 등 실제 조회할 수 있는 항목은 해당 API로 채운다.

### 실전 주문을 전송하지 않고 확인할 항목

- [ ] 종목을 추가하고 재로그인하면 유지된다. 다른 회원에게 보이지 않으며 해제 후에는 새로고침해도 사라진 상태다.
- [ ] 새 사용자에게 예시 관심종목·잔고·체결 알림이 나타나지 않는다. API 실패 시 오류와 재시도 동작을 확인한다.
- [ ] 로컬 목록에 없는 종목도 검색·차트 직접 진입·음성으로 같은 코드를 찾는다. 없는 종목을 현재 차트로 바꾸지 않는다.
- [ ] 통합 화면의 네트워크 기록에서 Spring의 종목·시세·계좌 경로를 확인한다. `/local/*` 또는 가상 주문 경로로 우회하지 않는다.
- [ ] “삼성중공업 1주 사줘”는 수량 1주를 유지한다. 호가가 없을 때 가격은 비어 있다. 최종 확인 전 `/submit` 호출은 0건이다.
- [ ] 테스트 대역에서 매수·매도 체결과 SSE 재연결을 재현한다. 알림 중복 없이 두 주문이 구분되고 잔고가 갱신된다.
