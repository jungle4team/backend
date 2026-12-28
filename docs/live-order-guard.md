# 실전 주문 전 검증

`LiveOrderGuard`는 서버 내부에서만 생성한다. 명시적으로 활성화한 local 환경에서 KisLiveOrders가 가드와 계좌별 전송 채널을 연결한다. 기본 `Checks.mode()`는 DISABLED다. 서버가 인증 세션과 실행 환경을 확인해 명시적으로 LIVE를 반환하는 경우에만 호출한다. 재생·가상 세션은 각 전용 서비스에서 끝내고 실패해도 실전으로 전환하지 않는다. 클라이언트가 모드나 계좌 경로를 지정할 수 없다.

## KRX 거래일과 장 상태

[기능명세서의 장 마감 처리](https://app.notion.com/p/43fc061d38508015b7fbed7085b4188b#bf416ff2a1144e39bd66518ab0dfab3f)에 따라 실전 주문은 서울 시각과 현재 장 상태를 검사한다. 녹화 시연은 기존 재생 시계를 사용한다. [자동 잠금](https://app.notion.com/p/43fc061d38508015b7fbed7085b4188b#c66b2fbfc3664c03a174c372a90355ce)은 로그인 세션에서 30분 동안 주문 활동이 없으면 작동한다. 인증과 CSRF 검사를 통과한 본인 계좌의 초안·제출 요청을 활동으로 센다. 시세·알림·조회는 시간을 연장하지 않는다. 만료되면 HTTP 403 ORDER_LOCKED를 반환한다. 재인증이 성공하면 로그인 담당 경로에서 새 AccountSession을 발급해야 한다. 계좌의 서버 잠금은 그대로 유지된다.

1. [KrxOrderMarket](../src/main/java/com/stock/api/auth/KrxOrderMarket.java)은 서버 시세 키로 [국내휴장일조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/chk_holiday/chk_holiday.py)의 당일 opnd_yn을 검사한다. Y일 때만 다음 단계로 진행한다. 한국 거래일과 주문 거래일도 일치해야 한다.
2. `local` 프로필에서 [정규장 시간표](../src/main/resources/krx-regular-sessions.properties)를 읽는다. [KRX 정규장](https://regulation.krx.co.kr/contents/RGL/03/03010100/RGL03010100T1.jsp)과 [연말·연초 일정](https://kind.krx.co.kr/external/2026/12/17/000119/20261216003059/99303.htm)을 반영한 기본 설정에는 2026년 12월 28~30일과 2027년 1월 4~6일만 등록돼 있다. 1월 4일 개장 시각은 10시로 설정했다. 추가 거래일에는 확인된 개장·종료 시각을 `market.krx.sessions[날짜].open`과 `market.krx.sessions[날짜].close`에 지정한다. 개장 시각은 포함하고 종료 시각은 제외한다. 시간표에 없는 날은 주문을 차단하고, 다음 개장 시각도 확인할 수 없으면 `null`을 반환한다.
3. 한투 현재가로 일시 정지 여부와 상·하한가를 읽고, [호가 응답](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_asking_price_exp_ccn/chk_inquire_asking_price_exp_ccn.py)에서 장 운영 코드와 호가 접수 시각을 확인한다. 종목과 응답에 포함된 영업일을 대조한다. 날짜가 생략된 경우에도 당일 같은 종목의 KRX 실시간 체결과 호가 구독이 모두 정상이어야 한다.
4. 지정가·시장가·정정·취소 제출 시 주문 가능량 등 사전 조회와 함께 시세를 다시 읽는다. 전송 슬롯을 확보한 뒤에는 외부 조회 없이 현시각·시세 경과 시간·공급자 상태·계좌·한도를 재검사한다. 신선도는 현재가 요청 시작과 호가 시각 중 이른 쪽을 사용한다. 장 마감, 거래 정지, 단절, 시세 복구 중이거나 응답이 불확실하면 전송하지 않는다.

5. 시장가 신규·정정은 초안, 제출 사전 검사, 가능량 조회 후 전송 준비 단계에서 KRX 종목·영업일에 맞는 VI를 조회한다. 발동이면 409 VI_ACTIVE로 지정가 확인을 안내한다. 미확인·빈 응답·조회 실패는 409 VI_UNCONFIRMED로 차단한다. 실제 장중 빈 결과가 의미하는 바는 검증 대상이다. 취소와 지정가에는 이 VI 검사를 적용하지 않는다.

## 서버 정책

[LiveTradingConfiguration](../src/main/java/com/stock/api/auth/LiveTradingConfiguration.java)은 local에서 orders.live.enabled가 true일 때만 등록하며 prod·demo·mock-orders와 함께 실행하지 않는다. 기본은 비활성이다. 계좌마다 전송 채널을 재사용한다. orders.live.max-age 기본값은 3초이며 양수로 최대 5초까지 허용한다. orders.live.refusal-codes에 등록한 명확한 거부 코드만 확정 거부로 해석한다. 기본 목록은 비어 있다.

- [V12](../src/main/resources/db/migration/V12__live_trading_permissions.sql)은 권한 데이터를 자동 생성하지 않는다. 내부 운영 정책에서 회원·거래일별 live_buy_limits, 실계좌별 live_trading_permissions와 종목별 live_symbol_limits를 관리한다. 권한이 없거나 locked가 true면 차단한다. 외부 주문 요청으로 잠금과 한도를 변경할 수 없다.
- 신규 지정가 초안은 한투 잔고 조회 전과 조회 후 저장 직전에 종목 허용 여부·수량 상한·호가 단위를 검사한다. 조건을 벗어나면 초안을 저장하지 않고 HTTP 409 `ORDER_UNAVAILABLE`을 반환한다. 제출 시와 실제 전송 직전에도 최신 정책을 확인한다.
- 신규·정정 주문은 허용 종목이어도 활성 종목 마스터에서 KOSPI·KOSDAQ 보통주 또는 우선주 한 건으로 확인해야 한다. 주문 수량은 종목별 상한 이내여야 한다. 지정가는 [유가증권시장](https://regulation.krx.co.kr/contents/RGL/03/03010100/RGL03010100T3.jsp)과 [코스닥시장](https://regulation.krx.co.kr/contents/RGL/03/03020100/RGL03020100.jsp)의 가격대별 호가 단위를 사용한다.
- 당일 권한과 세션 상태를 전송 직전 다시 검사한다. 잠금 상태에서도 주문 결과 조회와 [접수 대조](live-receipt-recovery.md)가 가능하다. 취소 요청도 계좌 잠금과 세션 만료를 검사한다.
- 이미 접수된 주문은 종목 허용을 해제하거나 수량 상한을 낮춘 뒤에도 취소할 수 있다. 취소에는 종목별 허용 여부와 상한만 면제한다. 계좌 권한·장 상태·시세 신선도·원주문 일치 여부·취소 가능 잔량을 계속 확인한다.

### 정정·취소 대상

취소 요청(`CANCEL`)은 처리 중(`SUBMITTING`)이거나 이미 접수된 상태(`OPEN`)여도 다시 정정하거나 취소할 수 없다. 예를 들어 10주 매수 주문 중 2주를 취소한 뒤 추가로 1주를 취소하려면 최초 매수 주문을 지정하고 변경 가능 잔량을 다시 확인한다.

[V10의 외래키](../src/main/resources/db/migration/V10__live_order_actions.sql)는 원주문과 변경 요청의 회원·계좌·거래일·종목·매매 방향이 일치하는지 확인한다. 원주문 유형은 [JdbcLiveActions](../src/main/java/com/stock/api/order/guard/JdbcLiveActions.java)에서 검사한다. 취소 요청의 변경 가능 수량은 항상 0이므로 초안 저장을 거부한다. 다른 경로에서 잘못된 참조가 저장된 경우에도 제출과 한투 전송 직전에 다시 검사해 차단한다.

## 연결 계약

- 인증한 사용자의 ID와 서버가 저장소에서 읽은 불변 `Draft`를 전달한다. 사용자가 최종 제출 동작으로 직접 확인한 내용과 확인 여부를 별도로 받는다. AI·음성·자동화 경로에서 확인을 만들어내지 않는다. 계좌, 주문 키, 종목, 거래일, 방향, 지정가, 수량 중 하나라도 바뀌면 새 초안으로 다시 확인한다. 생성 시각부터 5분 미만만 유효하며 실제 서버 시계와 서울 날짜를 쓴다.
- 공통 `OrderGateway`는 KRX 지정가만 받는다. 시장가·정정·취소는 [KisLiveActions](after27-integration.md)에서 별도 검증한다. VI 중에는 시장가 주문을 차단한다. 시장가를 임의의 지정가로 바꾸지 않는다. 현재 가드는 INDICATIVE_OR_VI 등 정규장 이외의 관측에서는 지정가도 보수적으로 차단한다.
- `Checks.access`는 사용자 잠금과 계좌 잠금 중 하나라도 있으면 locked로 반환한다. 소유자와 활성 상태를 매번 새로 읽는다. `Checks.market`은 거래일 달력, 세션 종료 시각, 해당 회원이 보고 있는 종목의 실시간 시세 복구 상태, 허용 종목, 가격 범위, 요청 가격의 호가 단위와 수량 상한을 제공한다. 재생·지연·복구 중인 시세는 liveAndFresh가 될 수 없다. 날짜·시각·상태가 불명확하면 차단한다.
- `AccountReader.requireOwnedCapacity`는 해당 실계좌와 종목·지정가로 한투 주문 가능 금액 및 수량을 새로 조회해야 한다. KisOrderCapacity는 매수 시 미수 없는 시장가 기준과 지정가 참고값 중 금액과 수량 각각의 작은 값을 적용한다. 매도 시에는 매도 가능 수량을 조회한다. 조회 시작부터 경과 시간을 측정한다. 화면 표시용 캐시를 사용하지 않는다. 시세와 잔고의 최대 경과 시간은 서버가 `maxAge`로 지정하며 경계 시각과 미래 시각은 거부한다. 테스트의 3초는 예시다.
- 매수는 1회 금액, 일 잔여 금액·횟수, 손실 한도를 검사한다. 매수 전용 종목 제한은 해당 종목의 매수 한도를 0으로 반환한다. 매도는 매수 한도와 별도로 매도 가능 수량과 공통 거래 조건을 검사한다.

## 주문 서비스와 한투 어댑터의 경계

- 주문 서비스 `ff656b5`의 `VirtualOrderService`와 `JdbcOrderJournal`은 가상 계좌 전용이다. 이 경로에 실전 전송기를 등록하지 않는다. 실전에서는 `Checks.currentUserId()`가 현재 인증 주체를 다시 읽어야 한다. 초안 소유자나 최초 요청의 사용자 ID를 그대로 반환하면 세션 변경을 감지할 수 없다.
- 한투 어댑터 `6724ee9`의 `KisOrderAdapter.submit`은 계좌별 인스턴스에서 동기화된다. `LiveOrderSender.channel`은 해당 계좌에 공유하는 어댑터 **그 자체**를 monitor로 반환한다. 가드는 이 잠금을 얻은 뒤 매수 또는 매도 가능량을 조회한다. 이어서 전송 순서를 확보하고 전송 직전 검증을 수행한다. 별도 잠금 객체나 요청마다 만든 어댑터로 대체하지 않는다. 호출량 제한 등의 대기가 필요하면 최종 검증 전에 마친다.
- 전송 함수는 검증받은 주문으로만 `adapter.submit(new KisOrder.Cash(order))`를 한 번 호출한다. 컨트롤러나 다른 서비스가 어댑터를 직접 호출하면 가드가 개입할 수 없다. 시장가·정정·취소는 이 경로에 연결하지 않는다.
- `Accepted.reference`의 계좌·거래일이 주문과 일치하는지 확인한 뒤 조직번호와 주문번호를 앞자리 0까지 그대로 `LiveOrderSender.Accepted`에 담는다. 확인된 거부 코드만 `Rejected`로 변환한다. 누락·불일치·Unknown은 `OutcomeUnknown`으로 처리한다. 접수에 임의의 `OrderGateway.Receipt`를 만들지 않는다.

## 선점과 복구

1. `LiveOrderJournal.claim`은 저장된 초안 전체와 소유자·만료를 대조하고 초안 ID와 주문 키 각각에 대해 한 번만 DRAFT에서 SUBMITTING으로 전환한다. 같은 사용자의 다른 주문과 경합해도 유효 정책과 사용량을 원자적으로 재검사하고 매수 금액과 횟수를 한 번만 예약한다. 외부 조회 전에 커밋하고 원격 호출 동안 DB 잠금을 유지하지 않는다.
2. 잔고 조회 후 매수·매도 모두 `requireClaim`으로 해당 초안과 SUBMITTING 상태를 재확인한다. 매수 시 `limitsForClaim`은 선점한 초안이 여전히 유효한지 확인하고 최신 정책·손실·사용량을 읽는다. 사용량에서 **자기 예약 금액과 횟수만 제외**하고 다른 예약은 유지한다. 다시 예약하지 않는다. 시장과 소유권·잠금·모드·만료도 재검사한다. 전송 전 실패는 아직 동일한 선점이 유효할 때만 `blocked`로 종결한다. 이미 UNKNOWN이거나 접수된 주문의 예약은 해제하지 않는다.
3. 전송은 한 번만 한다. 응답 불일치나 예외는 UNKNOWN으로 남기고 예약을 유지한다. 기록 실패로 남은 SUBMITTING도 같은 키로 재제출하지 않는다. `record`는 접수 참조를 주문 키와 함께 유일하게 저장하고 체결 대조 전까지 예약을 유지한다. 명시적 거부도 키를 재사용할 수 없다. 커밋 결과가 불명확한 경우 `unknown`은 이미 저장된 접수·거부·체결 상태를 덮어쓰지 않는다. 어댑터 메모리의 중복 방지는 재시작이나 다중 인스턴스에 적용되지 않는다. 복구 담당 서비스가 `find`로 조회하며 조회 결과가 비어도 재전송하지 않는다.

[DB 저널과 매수 한도](minhee-storage.md)는 JdbcLiveOrderJournal이 구현한다. 계좌·시세 어댑터와 제출·복구 경로는 [통합 조건](after27-integration.md)을 따른다. 검증과 외부 전송 사이의 상태 변경을 원자적으로 묶을 수 없으므로 전송 단계에서 대기열에 넣거나 자동 재시도하지 않는다. 단위 테스트는 메모리 대역으로 호출 순서를 검사한다. PostgreSQL 테스트는 중복 선점과 동시 한도 검사를 확인한다. 실제 한투 전송은 수행하지 않는다.
