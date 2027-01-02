# 로그인 시세·실전 주문·개인 체결통보 통합

## ETF와 실전 주문 통합 검증

`integration/wts-v12`의 `2ada009`에서 검증했다. `develop`의 `4281130`에 #17 `90f011f`, #19~#23과 로컬 작업을 포함한 `7e86564`의 후속 변경분, #24 `302d3fe`를 합쳤다.

- 빈 일회용 PostgreSQL에서 전체 빌드 584건 중 583건이 통과했다. 실패는 없었고 실제 한투 연결이 필요한 `KisLiveTest.subscribeAndReconnect` 1건은 제외했다.
- 별도 PostgreSQL에서 `public.stocks` 없이 다른 스키마를 기본으로 설정했다. 종목 검색·ETF·거래 정책·주문 및 체결 원장 테스트 35건이 통과했다. 전체 빌드와 중복되는 테스트다.
- [업그레이드 테스트](../src/test/java/com/stock/api/auth/OrderSchemaMigrationTest.java)는 V8 지정가 초안과 V9 ETF 프로필을 순차 저장하고 V10~V12 적용 뒤 두 행과 초기 권한 상태를 확인한다. Flyway 검증이 통과했고 재실행 시 추가 적용은 0건이었다.

이전 검증 기록의 V9~V11은 각각 현재 V10~V12에 해당한다. 현재 V9는 ETF 분류다. [이전 개발 DB 주의 사항](minhee-storage.md#적용-순서)을 먼저 확인한다.

## 이전 통합 기준

기준 커밋은 `d150997`이고 통합 브랜치는 `feat/after27-final`이다. [12월 27일 1차 검증](minhee-dec27-validation.md) 이후의 변경을 정리했다. 실제 한투 접속이나 실계좌 주문 없이 검증했다.

## 연결 조건

| 경로 | 활성화 조건 | 연결 수명과 제한 |
| --- | --- | --- |
| [차트](market-websocket.md) | 로컬 또는 [운영](production-runtime.md) 시세 전용 키와 공유 설정, `market.websocket.enabled=true` | /ws/market은 기존 로그인 세션과 필수 동의를 요구한다. 회원들이 서버 공통 시세 공급자를 공유한다. 개인 계좌 연결은 필요하지 않다. |
| [개인 통보](kis-executions.md) | 위 조건에 `market.executions.enabled=true` 추가 | 활성 실계좌가 하나인 회원의 개인 소켓에 H0STCNI0을 등록한다. 서버에 저장된 HTS ID로만 요청한다. 해당 회원의 인증 시세 세션과 개인 SSE가 모두 닫히면 수신이 끝난다. |
| [실전 주문](live-order-guard.md) | 로컬 또는 운영에서 `orders.live.enabled=true` | 서버가 LiveOrderController.Server 빈을 제공하고 Rules.mode()가 LIVE여야 한다. LiveTradingConfiguration이 서버 설정과 주문 채널을 제공한다. |

실전 주문 전송은 기본적으로 꺼져 있다. 실전 주문에는 실제 로그인으로 발급한 AccountSession, 주문 거래소의 유효한 시세, 거래일별 시간표와 [서버 정책](live-order-guard.md)이 필요하다. V12 적용만으로 주문 권한을 얻을 수 없다. 거래 버튼 활성화나 운영 전환의 근거로 모의 시험 결과를 사용하지 않는다.

- [로그인 상태](google-login.md)의 `GET /api/auth/me`는 `orderLocked`를 항상 `true`로 반환한다. 주문 화면은 [GET /api/trading/status](trading-status.md)로 현재 세션의 잠금과 계좌별 주문 권한을 확인한다.
- [주문 초안](live-order-preview.md)은 예상 금액과 체결 후 비중을 저장한다. 취소 또는 잔고 정보 부족으로 값이 null이면 화면에서도 미확인으로 구분한다.
- [접수 대조](live-receipt-recovery.md)는 응답 유실 시 주문을 재전송하지 않고 사용자가 요청한 주문을 당일 내역과 비교한다.
- [실전 알림](minhee-storage.md#실전-체결거부-알림)은 확정한 체결과 거부를 알림함과 SSE로 전달한다. 알림 연결 자체가 한투 개인 통보 구독을 생성하지 않는다.

## 사용자 확인과 전송

[프론트 연동 규격과 재연결 절차](krx-live-frontend.md)에서 주문 상세, 체결 알림, 차단 사유와 요청 예시를 확인한다.

기본 경로는 `/api/accounts/{accountId}/live-orders`다. accountId는 서비스 내부 계좌 ID다. 모든 POST에 로그인 쿠키와 X-CSRF-TOKEN이 필요하다.

| 요청 | 동작 |
| --- | --- |
| POST /drafts | clientOrderId, tradingDay, kind, symbol, side, quantity를 받는다. LIMIT과 REVISE_LIMIT만 limitPrice가 필요하다. REVISE_LIMIT, REVISE_MARKET, CANCEL은 originalClientOrderId도 필요하다. CANCEL은 추가로 당일 목록에서 선택한 orderNo를 originalOrderNo 문자열로 전달한다. 신규 시장가는 MARKET이다. |
| POST /{id}/submit | 사용자가 확인한 data.review 전체를 review에 담고 confirmed를 true로 전달한다. 초안 생성 후 5분 이내에 계좌·원주문·조건·위험 평가 단가를 대조한다. |
| GET /{id} | 저장된 review와 state를 조회한다. 접수 결과가 불명확하면 이 경로로 확인한다. |

- **시장가 신규·정정은 당일 VI 해제 기록이 확인된 경우에만 가능하다.** 이력이 비어 있으면 409 `VI_UNCONFIRMED`로 차단한다. [프론트 표시와 오류 처리](live-order-preview.md#프론트-연동-시-시장가-제한)를 참고한다.
- 신규 지정가는 KisLiveOrders를 거친다. 시장가 및 정정·취소는 KisLiveActions를 거친다. KRX 현금 주문과 [NXT 애프터마켓 신규 현금 지정가](live-order-guard.md#nxt-애프터마켓)를 지원한다. 계좌별로 전송을 직렬화하고 가능 수량 확인과 호출 한도 대기가 끝난 후 권한과 시세를 재검사한다.
- 시장가는 서버가 제공한 당일 상한가로 위험 금액을 평가하고 한투 주문 단가는 0으로 전송한다. 매수 정정은 원주문과 정정분을 모두 한도에 보수적으로 반영한다. 취소 요청은 매수 한도를 추가로 사용하지 않는다. 취소도 정규장·시세·잠금 조건을 검사한다.
- [V10](../src/main/resources/db/migration/V10__live_order_actions.sql)는 원주문과 변경 주문을 연결한다. 저장된 잔량과 한투 변경 가능 수량으로 요청 수량을 검증한다. 접수되면 OPEN이다. 실제 체결과 취소 확정은 당일 조회를 대조한 후에 반영한다.
- 매도 정정에는 이미 원주문에 묶인 주식을 신규 매도 가능 수량으로 다시 요구하지 않는다. 매수 정정의 계좌 여력은 원주문에 지정가가 확인되면 `max(새 위험 단가 − 원지정가, 0) × 정정 수량`만큼의 추가 현금을 미수 없는 매수 가능 금액과 비교한다. 원주문이 시장가면 상한가를 예치 금액으로 추정할 수 없어 전체 금액과 수량을 확인한다. 서비스 자체 매수 한도는 위와 같이 별도로 적용한다.
- 매수 증액 정정은 미수 없는 매수 가능 금액과 정정 가능 수량을 조회한 뒤 전송 자리를 예약한다. 첫 조회 전부터 전송 직전까지 대기 시간을 포함해 설정한 신선도 기준에 도달하면 차단한다. 장 상태를 로컬에서 즉시 반환한 #39의 단독 테스트에서는 초당 1건, 신선도 3초로 접수됐다. 실제 장 조회 경로를 포함한 결과는 아래와 같다. 실제 계좌의 주문별 증거금과 잔고 반영 시점은 미확인이다.
- 전송 예약이 만료되거나 호출 제한이 걸려 HTTP 요청을 시작하지 않은 것이 확인되면 원장에 REJECTED와 사유 BLOCKED를 기록한다. 이미 전송을 시작한 뒤의 실패와 구분한다.
- 응답 유실 시 OUTCOME_UNKNOWN 오류와 UNKNOWN 상태를 사용한다. 결과 기록까지 실패하면 SUBMITTING이 남을 수 있다. 같은 키를 다시 전송하지 않는다. 지점과 주문번호를 독립적으로 확인할 수 없으면 추정해서 연결하지 않는다. 정정·취소 내역 중 필요한 행이 누락된 경우 대조를 보류한다.

## 신규 지정가 매수·정정과 REST 호출 제한 통합 검증

실전 주문을 활성화하면 [기동 검사](kis-rate-limit.md#실전-주문-기동-검사)가 공유 큐와 신선도 설정을 먼저 대조한다. `liveStartupChecksActualOrderLaneBeforeAnyRead`에서 초당 1·2건과 3초, 초당 3건과 2초 조합은 조회 전에 거절했고, 초당 3건과 3초 조합은 기동했다.

아래 주문 경로 테스트는 기동 검사와 별개로 전송 직전 차단을 검증하기 위해 컨트롤러를 직접 생성한다. `newLimitBuyWithSharedRestBudget`에서 70,000원 지정가 1주 매수를 확인한 뒤 제출했다. 거래일과 가격 범위를 초안에서 확인한 후 제출 시 현재가·장 상태·시장가 가능량·지정가 가능량을 조회했다. 모의 상한가는 90,000원, 주문 가능 현금은 80,000원이고 시장가 0주와 지정가 1주가 반환됐다. 초당 1건에서는 제출 시 GET 4건 뒤 시세가 만료돼 POST 없이 원장에 `REJECTED/BLOCKED`가 기록됐다. 초당 3건에서는 GET 4건과 POST 1건으로 `OPEN`이 됐다.

[주문 경로 테스트](../src/test/java/com/stock/api/auth/KisOrderFlowTest.java)의 `revisionWithRealMarketReadsSharesOneBudgetAndBlocksStaleDispatch`에서 주문 컨트롤러와 로컬 한투 대역을 연결했다. 시세 조회, 계좌 조회, 주문 전송이 한도 하나를 공유한다. 지정가 매수 3주를 70,000원에서 71,000원으로 정정하고 신선도는 3초로 고정했다.

| 초당 REST 요청 한도 | 초안 생성 | 제출 |
| --- | --- | --- |
| 1건 | 거래일·현재가·장 상태·잔고 조회 중 시세가 만료돼 차단 | 별도로 준비한 초안도 장 재검사와 정정 가능 수량 조회 후 전송 전 차단. 주문 POST 0건 |
| 3건 | 예상값이 포함된 초안 생성 | 모의 주문 POST 1건, 접수 상태 OPEN |

공유 전송기의 기본 한도는 초당 1건이다. 3건은 테스트에 주입한 조건이며 실제 사용 가능한 한도는 확인하지 않았다. 웹소켓 체결·호가 수신량과는 무관하다. 응답 지연이 있거나 다른 요청과 경합하면 3건 조건에서도 신선도 검사가 차단할 수 있다.

## 거래일·장 상태 후속 검증

`feat/order-market-session`에서 임시 PostgreSQL과 모의 한투 HTTP 서버를 사용했다. 548건 중 547건이 통과했다. 실제 한투 연결이 필요한 KisLiveTest.subscribeAndReconnect 한 건을 제외했다.

- [시세 API](../src/test/java/com/stock/api/auth/BrokerAccountTests.java)에서 로그인·동의·계좌를 확인하고, 같은 날 두 번 요청해도 휴장일 조회가 한 번만 전송됐다.
- [거래일과 시각 경계](../src/test/java/com/stock/api/auth/KrxOrderMarketTest.java)에서 휴장, 개장 여부 누락, 지연 개장, 조기 종료, 장 구분 불명, 일시 정지, 시세 단절, 과거·미래 호가와 영업일 불일치 시 전송을 차단했다.
- [주문 흐름](../src/test/java/com/stock/api/auth/KisOrderFlowTest.java)에서 주문 가능량 확인 전에는 정규장, 확인 후에는 마감 구간을 응답하게 했다. 최초 시장가 주문만 접수됐고 이후 지정가 주문은 한투 전송 전 차단됐다. 거래일과 시세는 한투 형식의 응답을 사용했고 WebSocket 상태와 서버의 잠금·종목별 한도 정책은 대역을 사용했다.

## 최초 통합 검증 결과

임시 PostgreSQL과 루프백 서버에서 전체 빌드를 실행했다. 테스트 534건 중 533건 통과, 실패 0건이다. 외부 접속이 필요한 KisLiveTest.subscribeAndReconnect 한 건은 제외했다.

- [세션 테스트](../src/test/java/com/stock/api/auth/MarketSessionTest.java)는 테스트 로그인 쿠키로 실제 로컬 WebSocket을 열고 다중 탭 공유, 세션 철회, 계좌 변경과 해제를 확인했다. 한투 소켓은 대역을 사용했다.
- [주문 흐름 테스트](../src/test/java/com/stock/api/auth/KisOrderFlowTest.java)는 CSRF, 확인 누락, 조건 변경, 재전송 차단과 재시작 후 원주문 조회를 확인했다. 시장가 10주 접수 후 합성 암호문과 한투 조회 대역을 대조해 부분 체결 3주, 잔량 7주, 알림 한 건을 확인했다.
- 빈 DB 설치와 V8 → V9 이전 모두 통과했다. V8 앱에서 저장한 지정가 주문의 기존 필드와 V1~V8 체크섬을 V9 기동 및 재기동 시 비교했다.
- 녹화 데이터 시연에서 매수 183,500원, 매도 183,400원, 미체결 취소 후 현금 9,999,900원, 중복 방지와 재기동 후 알림 읽음 상태 보존을 확인했다.

## 장중 확인 전 주의점

로컬 한투 소켓은 ws:// 연결이다. 운영에서는 신뢰할 수 있는 wss:// 주소를 명시한다. 개인 통보 구독 응답의 키와 IV가 전송 중 노출될 수 있어 운영 사용 전 전송 구간 보호를 확인해야 한다. 실제 HTS ID와 암호화 응답 형식, 정정·취소별 일별 조회 행, 재접속 전후 누계 일치는 검증하지 않았다. 인증 정보·복호화 키·통보 원문은 검증 기록에 포함하지 않는다.

## 6개 후속 기능 통합 검증

`feat/live27-join`에서 일회용 PostgreSQL과 한투 모의 HTTP, 녹화 틱으로 Gradle build를 실행했다. 581건 중 580건이 통과했고 실제 한투 연결이 필요한 KisLiveTest.subscribeAndReconnect는 제외했다.

- [주문 흐름](../src/test/java/com/stock/api/auth/KisOrderFlowTest.java)에서 서버 정책을 DB로 읽었다. 초안 생성 뒤 계좌가 잠기면 전송하지 않았다. 다시 허용하더라도 매도 가능량 확인 중 VI가 발동하면 호출을 차단하고 해당 주문의 거부 알림을 로그인 계좌에서 조회할 수 있었다.
- 30분 미사용 후에는 초안 요청을 차단했다. 테스트에서 인증 세션을 새로 발급한 뒤 초안을 만들 수 있었다. 실제 로그인·재인증 화면은 이 테스트에 포함되지 않는다.
- 당시 V9~V11로 검증한 주문 스키마는 현재 V10~V12에 해당한다. [현재 업그레이드 테스트](../src/test/java/com/stock/api/auth/OrderSchemaMigrationTest.java)는 V8 주문과 V9 ETF를 보존하고 V12와 V14까지 각각 적용한 뒤 재실행 시 추가 마이그레이션과 자동 부여된 거래 권한이 없는지 확인한다.
- 실제 한투 주문·체결·거부, 장중 VI 응답과 연속 조회, 브라우저에서 SSE 수신은 검증하지 않았다. 로그인 연동, 회원별 한도와 권한 설정, 실전 계좌의 시세 상태를 따로 점검해야 한다.
