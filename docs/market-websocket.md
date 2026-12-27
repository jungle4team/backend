# 차트 WebSocket 계약

같은 출처의 `/ws/market`으로 탭마다 연결한다. 운영에서는 WSS를 사용한다. 인증된 HTTP 요청의 Principal을 사용하며 쿼리 문자열은 허용하지 않는다. 한 연결에 현재 차트는 하나다. 서버가 부여한 계좌 또는 시연 방, 공급자, 영업일을 사용한다.

## 프론트 요청

아래 각 줄은 독립적인 JSON 텍스트 메시지다. 최대 1,024바이트이며 지정된 필드만 허용한다. 계좌·공급자·영업일을 보내면 거절한다.

```jsonl
{"type":"subscribe","symbol":"005930","venue":"KRX"}
{"type":"history","before":"10:00"}
{"type":"subscribe","symbol":"005930","venue":"NXT"}
{"type":"subscribe","symbol":"000660","venue":"INTEGRATED"}
{"type":"unsubscribe"}
```

- 연결 후 `connected`를 받으면 6자리 종목코드와 시장으로 구독한다. 같은 종목의 시장 변경은 기존 세 시장 체결 구독을 유지하고 선택한 시장 호가만 바꾼다. 화면에는 선택한 시장의 체결과 호가만 전달한다.
- 구독 시 해당 영업일 최근 1분봉 최대 200개를 자동 조회한다. 이전 페이지는 첫 봉의 KST 시작 시각을 HH:mm으로 보내 조회한다. 기준 시각은 제외하며 오래된 순이다. 빈 배열이면 조회된 봉이 없다. 한 페이지 응답을 받은 뒤 다음 요청을 보낸다.
- 전환 요청 시 이전 화면을 비우고 `subscribed`의 연결별 증가 번호 `revision`과 `market`이 일치하는 결과만 그린다. 연속 전환 시 요청 순서대로 응답을 대응시킨다. 이력과 시세의 도착 순서는 고정되지 않는다. 체결은 별도로 보관하고 동일 시장·시작 시각의 봉은 통째로 교체한다. 겹치는 거래량을 중복 합산하지 않는다.
- `unsubscribe` 후 `unsubscribed`를 받으면 같은 소켓으로 다시 구독할 수 있다. 연결 종료 시 해당 탭만 해제한다. 재연결하면 이전 번호와 화면을 초기화하고 다시 구독한다.

## 서버 응답 예시

```jsonl
{"type":"connected","revision":0,"source":"REPLAY","tradingDay":"2026-12-24","data":{}}
{"type":"subscribed","revision":1,"source":"REPLAY","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{}}
{"type":"status","revision":1,"source":"REPLAY","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"book":"WAITING","trade":"UNAVAILABLE"}}
{"type":"history","revision":1,"source":"REPLAY","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"candles":[{"market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"start":"09:00:00","open":100,"high":101,"low":99,"close":100,"volume":10,"state":"PROVISIONAL"}]}}
{"type":"trade","revision":1,"source":"REPLAY","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"receivedAt":"2026-12-24T00:00:01Z","status":{"connection":"CONNECTED","phase":"REGULAR","freshness":"FRESH","canEvaluate":false},"freshness":"FRESH","tick":{"symbol":"005930","date":"2026-12-24","time":"09:00:01","price":100,"quantity":1,"changePercent":-3.45,"tradeStrengthPercent":135.24,"cumulativeVolume":11,"viReferencePrice":0,"operatingCode":"20","haltCode":"N","hourCode":"0","marketCode":"2","phase":"REGULAR"}}}
{"type":"unsubscribed","revision":2,"source":"REPLAY","tradingDay":"2026-12-24","data":{}}
```

- `source`는 LIVE 또는 REPLAY다. `tradingDay`는 공급자의 영업일이다. `receivedAt`은 공급자 수신 시각(UTC, 재생은 녹화 시각)이고 체결·호가 시각은 KST다. 봉 상태는 PROVISIONAL 또는 CONFIRMED다.
- `trade.data`의 `status`는 수신 당시 상태이며 `freshness`는 전송 시점에 다시 판단한다. `book` 메시지의 data에는 receivedAt, status와 [OrderBook](../src/main/java/com/stock/api/market/model/OrderBook.java) 전체가 book 필드로 온다. 호가는 최신 스냅샷으로 교체한다. canEvaluate는 주문 권한으로 사용하지 않는다.
- `status` 메시지의 data.trade는 UNAVAILABLE, RECOVERING, FRESH, STALE 중 하나다. `gap`의 data.detectedAt은 체결 공백 감지 시각이다. 공백 후 새 유효 체결을 기다린다. 체결 지연만으로 연결 장애를 추정하지 않는다. data.book이 READY일 때만 호가를 표시한다. WAITING, STALE, NO_CAPACITY, REJECTED, TIMED_OUT에서는 비운다. 상태는 시세 이벤트와 유휴 시 약 1초 간격으로 확인하며 변경 시 전송한다.
- `error`의 data.code는 INVALID_REQUEST, SUBSCRIPTION_UNAVAILABLE, HISTORY_BUSY, HISTORY_UNAVAILABLE 중 하나다. 구독 실패 시 기존 차트도 해제한다. 이력 오류 시 시세 구독은 유지한다. 권한 거절·철회는 1008, 서버 종료는 1001로 처리한다. 전송 실패, 단일 전송 10초 이상 지연 또는 탭 대기열 초과(512건) 시 구독을 해제하고 연결을 종료한다.

## 서버 연결 조건

기본 비활성이다. 인증 연동 후 `MarketAccess` 빈을 제공하고 `market.websocket.enabled=true`를 명시해야 한다. 활성화 시 빈이 없으면 서버 시작이 실패한다. 기본 동일 출처 검사를 유지한다.

- authorize는 서버에서 로그인과 소유권 또는 시연 참여 권한을 검증하고 거절 시 Optional.empty()를 반환한다. Scope에 같은 계좌 또는 시연 방의 ID, provider.source(), 영업일, provider.clock(), policy.channelMs(), provider::openChart, 해당 범위의 CandleHistory를 묶는다. 재생 이력은 재생 시점 이후 데이터를 제외한다. 이력 구현에는 조회 제한 시간을 둔다.
- authorized는 로그인 세션 만료·로그아웃·연결 해제·공급자 교체·영업일 변경 시 즉시 false가 되는 여러 스레드에서 동시에 호출 가능한 가벼운 검사로 구현한다. 전송 직전과 별도의 약 1초 주기 검사에서 권한 철회를 감지한다. 이미 전송을 시작한 프레임은 회수할 수 없다. 인증 만료에는 실제 서버 시계를 사용한다. 재생 시계는 시세 지연 판단에만 사용한다.
- [다중 구독](market-subscriptions.md)의 KisMarketProvider 또는 ReplayMarketProvider에 같은 Spring ApplicationEventPublisher를 전달한다. 동일 출처와 범위 ID에는 활성 공급자를 하나만 유지한다. MarketEvent와 MarketGap을 발행 순서대로 전달한다. 별도 실전 접속이나 공급자 생성은 이 모듈에서 하지 않는다.

## 체결강도와 호가 잔량

기존 구독으로 받는다. LIVE와 REPLAY 모두 선택한 종목·시장의 데이터만 사용한다.

| 메시지 | 필드 | 단위 및 처리 |
| --- | --- | --- |
| trade | `data.tick.tradeStrengthPercent` | 한투 CTTR 원값(%). 105.08은 105.08%다. 0도 유효하다. 빈 값, 형식 오류, 미기록은 null이다. |
| book | `data.book.totalAskQuantity`, `data.book.totalBidQuantity` | 매도·매수 총잔량(주). 해당 호가 스냅샷의 제공값이다. |
| book | `data.book.quantityRatio` | 예시 `{"askPercent":41.00,"bidPercent":59.00}`. 총잔량이 양쪽 모두 0이거나 음수인 항목이 있으면 객체 전체가 null이다. |

매도 비율은 매도 총잔량 ÷ (매도 총잔량 + 매수 총잔량) × 100을 소수 둘째 자리까지 반올림한다. 매수 비율은 100에서 매도 비율을 뺀다. 한쪽만 0이면 0%와 100%로 계산한다. 호가 제공 여부는 기존 READY 조건을 따른다.

체결강도는 체결 데이터가 FRESH일 때, 잔량은 호가가 READY일 때만 표시한다. 데이터가 없으면 대시로 표시하고 시장 전환·연결 종료 시 두 값을 모두 지운다. 구버전 시연 파일에서 빠진 CTTR은 원본 녹화를 다시 변환해야 복원된다.


전일 대비 등락률은 `data.tick.changePercent`로 제공한다. 부호를 포함한 퍼센트 단위이며 원본 값이 없으면 null이다.
