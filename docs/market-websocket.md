# 차트 WebSocket 계약

같은 출처의 `/ws/market`으로 탭마다 연결한다. 운영에서는 WSS를 사용한다. LIVE는 기존 HTTP 로그인 세션의 쿠키를 사용한다. [로컬 합성 시세](#로컬-합성-시세)는 서버가 연결마다 게스트 식별자를 발급한다. 두 모드 모두 쿼리 문자열을 허용하지 않는다. 한 연결에 현재 차트는 하나다. 서버가 시세 공급 범위와 영업일을 지정한다.

`subscribed.data.latestTrade`는 현재 구독의 최근 유효한 체결이 있는 경우에만 제공한다. `receivedAt`, `freshness`, `tick`을 초기 표시용으로 사용한다. 분봉 거래량에 중복 합산하지 않는다. [개인 체결 알림과 주문 연동](krx-live-frontend.md)을 참고한다.

## 연결 유지

운영 서버는 마지막 전송 이후 30초 동안 보낼 데이터가 없으면 WebSocket Ping을 보낸다. 브라우저가 같은 페이로드로 Pong을 자동 반환하므로 프론트에서 별도 JSON을 보내지 않는다. Ping을 보낸 뒤 두 주기 동안 일치하는 Pong이 없으면 연결과 구독을 정리한다. 운영 환경에서는 `MARKET_WEBSOCKET_PING_SECONDS`로 주기를 조정한다. 프록시 유휴 제한보다 짧게 설정한다.

Ping과 Pong은 체결 시각, 호가 상태, 주문 가능 여부에 영향을 주지 않는다. 수집기가 비활성화되거나 시세 공급 권한이 사라지면 이 연결 유지 규칙으로 우회할 수 없다. 재연결 후 필요한 종목과 거래소를 다시 구독한다.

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
{"type":"status","revision":1,"source":"REPLAY","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"book":"WAITING","trade":"UNAVAILABLE","lastTradeReceivedAt":null,"lastBookReceivedAt":null}}
{"type":"history","revision":1,"source":"REPLAY","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"candles":[{"market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"start":"09:00:00","open":100,"high":101,"low":99,"close":100,"volume":10,"state":"PROVISIONAL"}]}}
{"type":"trade","revision":1,"source":"REPLAY","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"receivedAt":"2026-12-24T00:00:01Z","status":{"connection":"CONNECTED","phase":"REGULAR","freshness":"FRESH","canEvaluate":false},"freshness":"FRESH","tick":{"symbol":"005930","date":"2026-12-24","time":"09:00:01","price":100,"quantity":1,"changePercent":-3.45,"tradeStrengthPercent":135.24,"cumulativeVolume":11,"viReferencePrice":0,"operatingCode":"20","haltCode":"N","hourCode":"0","marketCode":"2","phase":"REGULAR"}}}
{"type":"status","revision":1,"source":"REPLAY","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"book":"STALE","trade":"STALE","lastTradeReceivedAt":"2026-12-24T00:00:01Z","lastBookReceivedAt":"2026-12-24T00:00:00Z"}}
{"type":"unsubscribed","revision":2,"source":"REPLAY","tradingDay":"2026-12-24","data":{}}
```

- `source`는 LIVE 또는 REPLAY다. `tradingDay`는 공급자의 영업일이다. `receivedAt`은 공급자 수신 시각(UTC, 재생은 녹화 시각)이고 체결·호가 시각은 KST다. 봉 상태는 PROVISIONAL 또는 CONFIRMED다.
- `trade.data`의 `status`는 수신 당시 상태이며 `freshness`는 전송 시점에 다시 판단한다. `book` 메시지의 data에는 receivedAt, status와 [OrderBook](../src/main/java/com/stock/api/market/model/OrderBook.java) 전체가 book 필드로 온다. 호가는 최신 스냅샷으로 교체한다. canEvaluate는 주문 권한으로 사용하지 않는다.
- `status` 메시지의 data.trade는 UNAVAILABLE, RECOVERING, FRESH, STALE 중 하나다. `gap`의 data.detectedAt은 체결 공백 감지 시각이다. 공백 후 새 유효 체결을 기다린다. 체결 지연만으로 연결 장애를 추정하지 않는다. data.book이 READY일 때만 호가를 표시한다. WAITING, STALE, NO_CAPACITY, REJECTED, TIMED_OUT에서는 비운다. 상태는 시세 이벤트와 유휴 시 약 1초 간격으로 확인하며 변경 시 전송한다.
- `status.data.lastTradeReceivedAt`과 `lastBookReceivedAt`은 현재 선택에서 마지막으로 확인한 체결과 표시 가능한 호가의 UTC 수신 시각이다. 각 채널을 받기 전에는 null이다. 지연·공백이 생겨도 이전 시각은 유지한다. 화면에서 실시간으로 갱신할 때는 각 이벤트의 receivedAt을 사용한다. 시각만 바뀌면 status를 추가 발송하지 않는다. 새 구독에서는 두 값을 초기화하고 같은 시장의 유효한 캐시가 있는 경우 해당 호가 시각을 표시한다.
- `error`의 data.code는 INVALID_REQUEST, SUBSCRIPTION_UNAVAILABLE, HISTORY_BUSY, HISTORY_UNAVAILABLE 중 하나다. 구독 실패 시 기존 차트도 해제한다. 이력 오류 시 시세 구독은 유지한다. 권한 거절·철회는 1008, 서버 종료는 1001로 처리한다. 전송 실패, 단일 전송 10초 이상 지연 또는 탭 대기열 초과(512건) 시 구독을 해제하고 연결을 종료한다.

## 실시간 분봉 갱신

한투 LIVE 구독이 열리면 서버는 틱을 받으면서 별도 작업으로 당일 이력을 조회한다. 저장된 확정 봉을 재사용하고, 종료 시각이 2초 이상 지난 분 중 빠진 구간을 한투 REST에서 보충한다. 공통 공급자에서 동일한 조회 범위는 30초 동안 재확인을 생략하고 저장값을 다시 읽는다. 한 번에 최대 10페이지까지 요청하며 더 필요하면 `HISTORY_UNAVAILABLE`을 보낸다. 이력 조회에 실패해도 실시간 구독은 유지된다. 거래가 없는 분에 임의로 봉을 만들지 않는다.

아래 두 메시지는 같은 09:30 봉이 갱신되는 예시다. `data.receivedAt`은 서버가 봉을 발행한 UTC 시각이고 `data.candle.start`는 KST 기준 분 시작 시각이다.

```jsonl
{"type":"candle","revision":1,"source":"LIVE","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"receivedAt":"2026-12-24T00:30:12Z","candle":{"market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"start":"09:30:00","open":100,"high":101,"low":100,"close":101,"volume":2,"state":"PROVISIONAL"}}}
{"type":"candle","revision":1,"source":"LIVE","tradingDay":"2026-12-24","market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"data":{"receivedAt":"2026-12-24T00:31:03Z","candle":{"market":{"symbol":"005930","venue":"KRX","tradingDay":"2026-12-24"},"start":"09:30:00","open":100,"high":101,"low":100,"close":101,"volume":7,"state":"CONFIRMED"}}}
```

- 진행 중인 봉은 워커가 약 1초 간격으로 모아 변경된 값만 `PROVISIONAL`로 보낸다. 데이터 공백이나 구독 직후의 불완전한 봉은 대조가 끝날 때까지 잠정 상태를 유지할 수 있다. 확정 봉은 저장 후 `CONFIRMED`로 보낸다.
- 같은 구독에서 `market`과 `start`가 같으면 봉 전체를 교체한다. 위 예시의 최종 거래량은 7주다. 개별 `trade`의 수량을 더하지 않는다.
- `history`가 늦게 와도 이미 수신한 다른 시각의 봉을 지우지 않는다. 같은 분의 확정 봉을 잠정 봉으로 되돌리지 않는다. 구독을 바꾸면 이전 `revision`의 메시지를 버린다.

## 구독과 전송 범위

같은 시세를 구독한 탭은 공급자에서 한 번 처리한 체결과 분봉을 받는다. [MarketFanout](../src/main/java/com/stock/api/market/web/MarketFanout.java)은 공급자 종류, 서버가 승인한 시세 범위, 종목, 시장, 영업일로 연결을 찾는다. 체결, 분봉, 호가, 공백 이벤트는 해당 그룹의 전송 큐로만 들어간다. 주문·잔고·개인 체결통보는 이 경로에 넣지 않는다.

| 항목 | LIVE | 합성 DEMO |
|---|---|---|
| 시세 공급 | [공용 시세 공급자](production-runtime.md) 1개 | 한 프로세스의 공통 합성 공급자 |
| 실시간 공유 범위 | 같은 종목과 시장을 선택한 로그인·동의 완료 회원 | 같은 종목과 시장을 선택한 모든 로컬 게스트 |
| 분봉 이력 | 공급자별 `CandleHistory` | 메모리의 `ReplayCandles` |
| 주문 권한 | 시세 구독만으로 부여하지 않음 | 주문 경로 없음 |

- 키움 모드는 KRX만 허용한다. Windows 수집기 어댑터가 없으면 시세 구독을 열지 않는다.
- 한투 모드는 한 종목의 KRX·NXT·통합 체결 3개를 함께 유지한다. 같은 범위에서 같은 채널을 여러 번 열어도 처리할 원본 스트림은 하나다. 호가는 선택한 시장을 구독하고 전환 중에는 이전 호가를 잠시 유지한다.
- 구독 변경, 해제, 연결 종료 시 이전 그룹에서 빠진다. 마지막 구독이 사라지면 그룹과 해당 채널을 해제한다. 같은 채널을 다른 탭이나 주문 처리기가 쓰고 있으면 유지한다.
- 공통 DB의 키는 종목·시장·영업일·분이다. LIVE에서 여러 회원에게 개인 키의 시세를 배포하는 기능은 활성화하지 않는다. 실제 서비스 배포 전에는 저장 시세와 실시간 시세의 제공 범위를 각각 확인한다.

## 로컬 합성 시세

백엔드 작업 트리에서 다음 명령으로 시작한다.

```sh
./gradlew bootRun --args='--spring.profiles.active=demo --market.websocket.enabled=true'
```

같은 출처에서 `ws://127.0.0.1:18080/ws/market`에 연결해 위의 구독 요청을 보낸다. 합성 모드는 루프백 전용이다. 기존 녹화 주문 시연인 `demo,mock-orders`와 `prod`에서는 합성 시세를 열지 않는다. 한투 키, 시세 파일, DB가 필요 없다. 합성 시세는 `source=REPLAY`, `canEvaluate=false`로 전달한다.

첫 구독 후 09시부터 모의 시각을 초당 1초씩 진행한다. KRX와 NXT에서 번갈아 1주씩 체결되고 통합 시장에는 양쪽 체결이 들어온다. 첫 분은 잠정 상태로 두고 이후 연속성이 확인된 분은 확정한다. 합성 시세의 호가와 체결은 테스트 값이다. 마지막 구독이 끊기면 해당 시계열 이력을 해제하고, 모든 종목이 해제되면 시계가 멈춘다. 15시 30분 이후 새 시연은 프로세스를 다시 시작한다.

[부하 테스트](../src/test/java/com/stock/api/market/web/MarketFanoutLoadTest.java)는 로컬 WebSocket 96개를 열고 005930과 000660의 세 시장에 16명씩 배치한다. 60초 분량을 빠르게 전송한 뒤 전원이 000660 KRX에 다시 구독한다. 원본 체결 수와 연결별 누적 거래량·분봉·시장·구독 번호를 검증한다. 호가는 최신 스냅샷으로 합쳐질 수 있다. 지연은 각 모의 시각을 진행하기 직전부터 클라이언트가 체결 메시지를 끝까지 수신할 때까지의 시간이다. 테스트 보고서의 표준 출력에서 `FANOUT`과 `HOT_SYMBOL`을 확인한다.

### 2026-12-27 로컬 검증 결과

| 구독 분포 | 체결 원본 | 체결 수신 | 분봉 갱신 수신 |
|---|---:|---:|---:|
| 6개 그룹에 각각 16개 연결 | 240 | 3,840 | 3,840 |
| 000660 KRX 한 그룹에 96개 연결 | 10 | 960 | 960 |

첫 구간은 모의 1초를 진행할 때마다 10ms씩 쉬면서 측정했다. 체결 수신 지연의 중앙값은 4.36ms, 95백분위는 33.02ms, 최댓값은 60.92ms였다. 두 번째 구간은 20초 분량을 대기 없이 보냈다. 두 구간 모두 해제 후 남은 구독 그룹은 0개였다. 같은 머신에서 합성 입력과 클라이언트를 실행한 단기 테스트이며 한투 통신 시간, 브라우저 렌더링 시간, 장시간 운영 한계는 측정하지 않았다.

## LIVE 서버 연결 조건

아래 연결 조건과 구독 한도는 한투 모드 기준이다. 키움 모드는 [운영 공급자 설정](production-runtime.md)을 따른다.

로컬에서는 명시적으로 켠다. [운영 프로필](production-runtime.md)에서는 시세 공유 승인과 전용 키, 보호된 상위 WebSocket 주소를 지정해야 한다. 운영 시세와 개인 통보 소켓은 각각 기본 활성이다.

| 설정 | 사용 범위 |
|---|---|
| `market.server.sharing-enabled=true` | 회원에게 시세를 제공할 권한이 확보된 경우에만 켠다. REST와 실시간 시세에 공통 적용한다. |
| `market.server.app-key`, `market.server.app-secret` | 별도 시세 전용 인증 정보를 런타임에 주입한다. 개인 거래 키는 쓰지 않는다. |
| `market.websocket.enabled=true` | LIVE 차트 경로를 연다. 시세 공급 설정이 없으면 구독을 거절한다. |
| `market.executions.enabled=true` | 선택 기능인 [개인 체결통보](kis-executions.md)를 별도 소켓으로 받는다. |

1. HTTP 세션의 로그인과 필수 동의, 동일 출처를 확인한다. 로그인 없음은 HTTP 401, 동의 누락은 403, 쿼리 문자열은 400이다. 시세만 보는 회원은 연결 계좌가 없어도 된다.
2. [KisMarketAccess](../src/main/java/com/stock/api/kis/KisMarketAccess.java)는 한 프로세스에서 같은 한국 날짜의 모든 유효한 세션에 공통 공급자를 배정한다. 시세용 키가 없으면 개인 키로 대체하지 않는다. 여러 서버 사이의 중복 구독 제거는 지원하지 않는다.
3. [KisServerQuotes](../src/main/java/com/stock/api/kis/KisServerQuotes.java)는 REST 기준값·이력·상세 시세용 토큰을 공유한다. WebSocket 접속키도 같은 서버 인증 정보로 발급한다. 회원별 주문·잔고·체결통보에 이 토큰을 쓰지 않는다.
4. 로그아웃·세션 교체·만료는 해당 화면에만 적용한다. 계좌 변경 시 개인 통보 연결만 재검사한다. 마지막 수요가 사라지면 해당 채널을 해제하고 마지막 탭 종료 또는 한국 날짜 변경 시 공급자를 폐기한다.
5. 주문 시 계좌 소유권과 주문 조건을 별도로 검사한다. 로그인한 본인의 차트에 같은 거래일·종목·시장의 활성 호가 구독이 필요하다. 최초 구독이 `WAITING`이면 정상 호가 수신을 기다린다. [수동 신규 지정가](krx-live-frontend.md)는 구독이 활성화된 뒤 호가 지연이나 한쪽 호가 부재만으로 차단하지 않는다. 연결 단절, 종목·시장 불일치, 체결 채널 복구 중에는 차단한다. 다른 회원이 같은 호가를 받고 있어도 본인의 구독이 거절됐다면 직접 재구독에 성공해야 한다.

[로컬 설정](../README.md#한투-서버-시세)에서 공유를 켜고 시세 키와 비밀키를 함께 지정한다. 설정이 없으면 서버 시세 REST 조회가 503으로 실패하고 실전 주문에 필요한 휴장일·현재가 검사도 실패한다. 활성 서버 시세 앱키와 동일한 앱키로 개인 계좌를 연결하거나 개인 토큰을 발급받아 조회하면 403으로 거절된다. 해당 계좌의 개인 체결통보 소켓도 열리지 않는다.

## LIVE 구독 한도와 실패 처리

MVP는 한 프로세스의 [시세 공급자](../src/main/java/com/stock/api/kis/KisMarketProvider.java)가 관리하는 **기본 41칸을 모든 회원이 공유**한다. 실제 한투 키에 허용된 한도는 별도로 확인한다. 종목별로 KRX·NXT·통합 체결 3칸과 표시 중인 시장별 호가 1칸씩을 사용한다. 동일 채널은 여러 탭이 공유하고 개인 체결통보는 별도 소켓을 사용한다.

| 화면 구성 | 종목당 사용량 | 다른 수요가 없을 때 동시 표시 가능한 서로 다른 종목 수 |
|---|---:|---:|
| 종목마다 한 시장 호가 | 4칸 | 최대 10개 |
| 종목마다 두 시장 호가 | 5칸 | 최대 8개 |
| 종목마다 세 시장 호가 | 6칸 | 최대 6개 |

시장 전환 중에는 이전 호가와 새 호가가 잠시 공존한다. 한 시장씩 10종목을 보는 경우 40칸을 사용하므로 11번째 새 종목의 체결 3칸을 확보할 수 없다. 같은 종목·시장을 보는 96개 연결은 4칸만 사용한다.

LIVE 소켓은 등록 요청을 최소 350ms 간격으로 보낸다. 10종목을 동시에 선택하면 마지막 호가 등록 요청까지 12초 넘게 걸릴 수 있다. 전송 순서를 기다리는 동안 호가는 `WAITING`을 유지한다. 재접속하면 새 등록 요청을 보낸 시각을 사용한다.

- 한투가 호가 등록에 응답하기 전에는 같은 요청을 기다리는 모든 탭에 전송 시점부터 12초의 공통 기한을 적용한다. 늦게 합류한 탭도 함께 만료된다. 대기 탭이 모두 해제되면 해당 호가 채널만 해제 요청하고 나머지 구독은 유지한다. 해제 자체가 실패하면 연결을 다시 구성한다.
- 등록이 승인되면 첫 유효 호가 대기 기한은 각 탭의 선택 시각과 실제 전송 시각 중 늦은 쪽부터 12초다. 이미 유효한 호가가 있으면 즉시 표시한다.
- 이전 등록을 모두 해제한 뒤 같은 종목·시장에 새 등록이 대기 중이면 이전 등록에 대한 거절 응답이 새 탭의 상태를 바꾸지 않는다.

- 새 종목의 체결 구독을 확보하지 못하면 `error.data.code=SUBSCRIPTION_UNAVAILABLE`을 보낸다. 해당 탭은 기존 차트를 해제하며 다른 탭은 유지한다.
- 체결은 확보했지만 호가 자리가 없으면 `status.data.book=NO_CAPACITY`다. 등록 거절은 `REJECTED`, 대기 시간 초과는 `TIMED_OUT`이다. 화면에서 호가를 비우고, 자리가 생긴 뒤 같은 종목과 시장으로 `subscribe`를 다시 보낸다. `WAITING`과 `STALE`에서는 호가로 지정가를 자동으로 채우지 않는다. 활성 구독에서 `STALE`이 되면 지연을 안내하고 사용자가 입력한 지정가는 유지한다.

[MarketSessionTest](../src/test/java/com/stock/api/auth/MarketSessionTest.java)는 계좌가 없거나 여러 개인 회원의 차트, 세션 철회와 계좌 해제 후 시세 연결 유지를 확인한다. [LiveFanoutLoadTest](../src/test/java/com/stock/api/auth/LiveFanoutLoadTest.java)는 서로 다른 테스트 로그인 96개와 루프백 WebSocket으로 SK하이닉스 KRX를 동시에 선택한다. 한투 대역에서 시세 소켓 1개와 체결 3개·호가 1개의 중복 없는 등록을 확인한다. KRX 틱 40건을 각 화면에서 순서대로 받고, 한 명 로그아웃 뒤 95명이 다음 틱을 받으며, 마지막 해제 후 원본 소켓이 닫히는지 검사한다. 실제 한투 응답 지연과 장중 처리량은 측정하지 않는다.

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

## 12월 27일 장애 복구 검증

[KisMarketProviderTest](../src/test/java/com/stock/api/kis/KisMarketProviderTest.java)는 한투 접속·응답을 모의 처리하고 실제 공급자의 소켓 콜백과 타이머를 구동한다. 표는 장애 시작 후 경과한 **가상 시계** 시간이다. 재시도 대기 1초, 테스트의 채널별 승인 간격 350ms, 복구 후 호가 도착 간격 250ms를 포함한다. 장중 지연 실측은 별도로 진행한다.

| 입력 | 감지 | 재구독 승인 완료 | 정상 복귀 조건과 시점 |
|---|---:|---:|---|
| 서버가 연결 강제 종료 | 즉시 | 1.70초 | 기준량 대조와 새 체결·호가 후 1.95초 |
| 전체 채널 무응답 | 90초 | 91.70초 | 새 체결·호가 후 91.95초 |
| 단독 체결 구독 거부 | 즉시 | 1.35초 | 체결 표시 1.35초 |
| 체결 구독 응답 없음 | 12초 | 13.35초 | 체결 표시 13.35초 |
| 체결 유지, 호가만 중단 | 10초 | 기존 연결 유지 | 새 호가 도착 10.25초 |

- 005930과 000660을 동시에 구독하고 09시 00분 59초부터 초마다 한 종목의 호가를 NXT → 통합 → KRX로 바꿨다. 이전 연결의 틱과 누적량 999인 늦은 REST 응답을 폐기하고, 중복 전송한 18개 고유 체결을 한 번씩만 수신했다.
- 6개 종목·시장 조합에 대해 공급자 이벤트를 테스트에서 CandleTimeline에 전달했다. 첫 분의 확인된 봉은 REST에서만 확인한 체결까지 합쳐 거래량 2주, 다음 분의 진행 봉은 2주다. 조합별로 다른 가격을 주입해 시가·고가·저가·종가 모두 비교했다.
- [MarketWebSocketTest](../src/test/java/com/stock/api/market/web/MarketWebSocketTest.java)는 녹화 공급자 두 개와 탭별 소켓을 사용해 같은 종목의 계정 간 격리, 로그아웃·재접속, 지연과 복구 중 수신 시각 유지, 시장 전환 초기화를 검증한다. 로그인 세션과 실제 한투 공급자를 연결하는 운영 설정은 위의 LIVE 서버 연결 조건을 따른다.

## 인증된 실시간 공급자와 분봉 연결

서버가 생성한 공급자 ID로 첫 구독 전에 한 번만 연결한다. 이 ID는 개인 계좌를 가리키지 않는다.

```java
var charts = provider.bindCharts(feedId, feedStillActive, jdbcCandleStore, kisMinuteRepair);
return charts.scope(feedId, sessionStillValid);
```

공급자가 수락한 체결과 공백만 공통 공급자의 종목·시장별 CandleTimeline에 전달한다. 시세 콜백은 큐에 넣고, 공급자별 작업 스레드가 1초마다 처리하며 분 종료 2초 후부터 확정을 시도한다. 8,192건 큐를 넘긴 구간은 공백으로 기록해 재조회한다. 마지막 구독이 해제되면 해당 작업을 취소한다. 진행·확정 봉은 `candle`로 전달하고 이전 구간은 `history`로 조회한다.
