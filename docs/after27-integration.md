# 로그인 시세·실전 주문·개인 체결통보 통합

기준 커밋은 `d150997`이고 통합 브랜치는 `feat/after27-final`이다. [12월 27일 1차 검증](minhee-dec27-validation.md) 이후의 변경을 정리했다. 실제 한투 접속이나 실계좌 주문 없이 검증했다.

## 연결 조건

| 경로 | 활성화 조건 | 연결 수명과 제한 |
| --- | --- | --- |
| [차트](market-websocket.md) | local에서 `market.websocket.enabled=true`, prod·demo 제외 | /ws/market은 기존 로그인 세션과 필수 동의를 요구한다. 활성 한투 실계좌가 정확히 하나일 때만 허용한다. 여러 종목과 탭이 계좌별 공급자를 공유한다. |
| [개인 통보](kis-executions.md) | 위 조건에 `market.executions.enabled=true` 추가 | H0STCNI0이 구독 한 칸을 사용한다. 서버에 저장된 HTS ID로만 요청한다. 마지막 인증 시세 세션이 종료되면 수신도 끝난다. |
| [실전 주문](live-order-guard.md) | local에서 `orders.live.enabled=true`, prod·demo·mock-orders 제외 | 서버가 LiveOrderController.Server 빈을 제공하고 Rules.mode()가 LIVE여야 한다. 설정만 켜고 빈이 없으면 앱이 기동하지 않는다. |

기본값은 모두 꺼짐이다. 로그인 세션 발급과 실전 주문 정책은 서버 통합 지점이다. 로그인 처리는 기존 AccountSession을 사용한다. 주문 정책에는 회원·계좌 잠금, 검증된 거래일·장 종료 시각, 정상 시세 여부, 종목 허용 여부, 상·하한가, 호가 단위, 주문 수량 상한이 필요하다. 한도는 사용자별·거래일별로 별도 설정한다. 서버의 시계, 시세 유효 시간과 계좌별로 공유하는 KisOrderChannels도 함께 주입한다. 테스트용 정책과 모의 전송기만 검증했고 운영용 정책 빈은 등록하지 않았다.

## 사용자 확인과 전송

기본 경로는 `/api/accounts/{accountId}/live-orders`다. accountId는 서비스 내부 계좌 ID다. 모든 POST에 로그인 쿠키와 X-CSRF-TOKEN이 필요하다.

| 요청 | 동작 |
| --- | --- |
| POST /drafts | clientOrderId, tradingDay, kind, symbol, side, quantity를 받는다. LIMIT과 REVISE_LIMIT만 limitPrice가 필요하다. REVISE_LIMIT, REVISE_MARKET, CANCEL은 originalClientOrderId도 필요하다. 신규 시장가는 MARKET이다. |
| POST /{id}/submit | 사용자가 확인한 data.review 전체를 review에 담고 confirmed를 true로 전달한다. 초안 생성 후 5분 이내에 계좌·원주문·조건·위험 평가 단가를 대조한다. |
| GET /{id} | 저장된 review와 state를 조회한다. 접수 결과가 불명확하면 이 경로로 확인한다. |

- 신규 지정가는 KisLiveOrders를 거친다. 시장가 및 정정·취소는 KisLiveActions를 거친다. 둘 다 KRX 현금 주문만 지원한다. 계좌별로 전송을 직렬화하고 가능 수량 확인과 호출 한도 대기가 끝난 후 권한과 시세를 재검사한다.
- 시장가는 서버가 제공한 당일 상한가로 위험 금액을 평가하고 한투 주문 단가는 0으로 전송한다. 매수 정정은 원주문과 정정분을 모두 한도에 보수적으로 반영한다. 취소 요청은 매수 한도를 추가로 사용하지 않는다. 취소도 정규장·시세·잠금 조건을 검사한다.
- [V10](../src/main/resources/db/migration/V10__live_order_actions.sql)는 원주문과 변경 주문을 연결한다. 저장된 잔량과 한투 변경 가능 수량으로 요청 수량을 검증한다. 접수되면 OPEN이다. 실제 체결과 취소 확정은 당일 조회를 대조한 후에 반영한다.
- 응답 유실 시 OUTCOME_UNKNOWN 오류와 UNKNOWN 상태를 사용한다. 결과 기록까지 실패하면 SUBMITTING이 남을 수 있다. 같은 키를 다시 전송하지 않는다. 지점과 주문번호를 독립적으로 확인할 수 없으면 추정해서 연결하지 않는다. 정정·취소 내역 중 필요한 행이 누락된 경우 대조를 보류한다.

## 검증 결과

임시 PostgreSQL과 루프백 서버에서 전체 빌드를 실행했다. 테스트 534건 중 533건 통과, 실패 0건이다. 외부 접속이 필요한 KisLiveTest.subscribeAndReconnect 한 건은 제외했다.

- [세션 테스트](../src/test/java/com/stock/api/auth/MarketSessionTest.java)는 테스트 로그인 쿠키로 실제 로컬 WebSocket을 열고 다중 탭 공유, 세션 철회, 계좌 변경과 해제를 확인했다. 한투 소켓은 대역을 사용했다.
- [주문 흐름 테스트](../src/test/java/com/stock/api/auth/KisOrderFlowTest.java)는 CSRF, 확인 누락, 조건 변경, 재전송 차단과 재시작 후 원주문 조회를 확인했다. 시장가 10주 접수 후 합성 암호문과 한투 조회 대역을 대조해 부분 체결 3주, 잔량 7주, 알림 한 건을 확인했다.
- 빈 DB 설치와 V8 → V9 이전 모두 통과했다. V8 앱에서 저장한 지정가 주문의 기존 필드와 V1~V8 체크섬을 V9 기동 및 재기동 시 비교했다.
- 녹화 데이터 시연에서 매수 183,500원, 매도 183,400원, 미체결 취소 후 현금 9,999,900원, 중복 방지와 재기동 후 알림 읽음 상태 보존을 확인했다.

## 장중 확인 전 주의점

기존 한투 소켓은 ws:// 연결이다. 개인 통보 구독 응답의 키와 IV가 전송 중 노출될 수 있어 운영 사용 전 전송 구간 보호를 확인해야 한다. 실제 HTS ID와 암호화 응답 형식, 정정·취소별 일별 조회 행, 재접속 전후 누계 일치는 검증하지 않았다. 인증 정보·복호화 키·통보 원문은 검증 기록에 포함하지 않는다.
