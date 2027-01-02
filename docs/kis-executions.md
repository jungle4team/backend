# 한투 국내 주문 체결 대조

## 계좌별 대조 세션

KisExecutionSession은 사용자와 내부 계좌 ID로 소유권을 다시 조회한다. 이미 복호화한 통보 한 건은 onNotice에 전달하고 재접속 또는 누락 점검 시 refresh를 호출한다. 당일 조회의 지점번호, 주문번호와 페이지 헤더를 모두 사용한다. 실시간 입력은 아래의 선택 기능으로 연결한다.

[일별 주문체결 조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_daily_ccld/inquire_daily_ccld.py)는 `ALL`로 조회해 한 계좌의 KRX·NXT 주문을 함께 대조한다. 개인 통보만으로 거래소를 추정하지 않는다. 원장 거래소와 응답 행의 `excg_id_dvsn_cd`가 다르면 체결을 확정하지 않는다. 필드가 없는 기존 KRX 응답만 호환 처리한다. NXT 주문에는 명시적인 NXT 응답이 필요하다.

## 실전 개인 통보 수신

- 로컬 기본값은 꺼짐, [운영](production-runtime.md) 기본값은 켜짐이다. [공통 시세 연결 설정](market-websocket.md#live-서버-연결-조건)에 `market.executions.enabled=true`를 추가하면 인증된 시세 세션 또는 본인 계좌의 알림 SSE가 열려 있는 동안 동작한다. SSE는 연결 당시의 계좌에만 유효하다. 실전 주문 전송은 별도 설정이다.
- 서버가 소유권과 저장된 실전 인증 정보를 확인한다. [한투 구독 예제](https://github.com/koreainvestment/open-trading-api/blob/main/examples_user/domestic_stock/domestic_stock_examples_ws.py)에 따라 HTS ID로 H0STCNI0 한 건을 개인 전용 소켓에 등록한다. 활성 실계좌가 정확히 하나인 회원의 여러 탭은 이 연결을 공유한다. 계좌 변경 시 기존 개인 연결을 종료하고 5초 주기로 다시 확인한다. 공통 시세 구독 용량에는 포함하지 않는다.
- [개인 통보 서비스](../src/main/java/com/stock/api/kis/KisPrivateExecutions.java)는 점검 대상 목록을 복사한 뒤 공통 잠금을 해제하고 회원별 계좌를 순서대로 조회한다. 한 회원의 조회가 늦어져도 다른 회원은 차트에 진입하거나 통보 연결을 해제할 수 있다. 조회나 연결 준비 중 계좌가 바뀌거나 마지막 탭이 닫히면 이전 작업의 결과를 폐기한다.
- [한투 수신 예제](https://github.com/koreainvestment/open-trading-api/blob/main/examples_user/kis_auth.py)를 참고해 성공 응답의 key와 IV로 Base64 데이터를 AES-256-CBC 방식으로 복호화한다. 구독 승인 JSON의 `encrypt`는 `N`과 `Y`를 허용한다. 요청 HTS ID 일치, 성공 코드 `0`과 `OPSP0000`, 키 32바이트와 IV 16바이트를 모두 요구한다. 개인 통보 데이터는 `1|H0STCNI0`으로 시작하는 암호문만 처리하며 복호화 후 26개 필드 단위로 분리한다. 재접속하면 이전 키와 대기 중이던 암호문을 폐기한다. 모의투자 TR과 평문 통보는 처리하지 않는다.
- 계좌당 작업 스레드 하나가 최대 64개 작업을 순서대로 처리한다. 큐가 가득 차면 넘친 통보를 버리고 다음 가능한 시점에 당일 주문 내역을 대조한다. 시작 시와 구독 성공 직후, 이후 30초마다 대조하며 수신 실패 중에도 조회를 계속한다. 통보 중복 여부와 최종 체결 수량은 기존 원장의 주문별 누계로 판정한다. 한국 거래일 변경이나 계좌 권한 만료 시 수신을 멈춘다.
- 현재 한투 실전 시세 연결은 `ws://`를 사용해 구독 응답의 키와 IV가 전송 중 노출될 수 있다. 신뢰할 수 없는 네트워크에서는 켜지 않는다. 가짜 소켓과 합성 메시지로 검증했다. 실제 장중에는 성공 응답의 HTS ID·암호화 표시 유무, 계좌번호 형식, 재접속 전후의 당일 누계 일치를 별도로 확인한다. 원문과 키는 로그나 캡처로 남기지 않는다.

접수 응답보다 통보가 먼저 오면 계좌·거래일·종목·방향·수량·원주문번호가 일치하는 미확정 주문 후보별로 `live_pending_notices`에 보관한다. 지정가를 벗어난 체결과 취소 주문의 체결은 받지 않는다. 통보만으로 접수번호를 정하거나 주문을 확정하지 않는다.

- 한투 접수 응답의 지점·주문번호를 저장하는 트랜잭션에서 일치하는 후보 통보만 `live_execution_notices`로 옮긴다. 그 후보의 나머지 통보는 지운다. 접수 전 차단·거부 시에도 후보 통보를 지운다. 접수번호를 끝내 확인하지 못한 주문의 후보 통보는 수동 확인을 위해 남긴다.
- 접수번호 저장 후 `OPEN` 확정 전에 도착한 통보도 같은 주문 행을 잠그고 검증해 저장한다. 중복 통보는 한 번만 기록한다. 미확정 주문은 일반 조회 누계에 반영하지 않고 [접수 대조](live-receipt-recovery.md)에서 확인한다.

## 입력과 책임

- [한국투자증권 실시간 예제의 ccnl_notice](https://github.com/koreainvestment/open-trading-api/blob/main/examples_user/domestic_stock/domestic_stock_functions_ws.py) 기준으로 H0STCNI0 또는 H0STCNI9의 복호화된 26필드 한 건을 `KisExecutions.notice`에 전달한다. 외부 어댑터가 TR과 환경, 세션, 건수를 검증한다. 통보에는 거래일이 없으므로 수신 시점의 오늘 날짜로 추정하지 않는다.
- 서버에서 권한을 확인한 로컬 BrokerAccount와 한국 거래일로 Scope를 만든다. 동일한 바인딩에서 얻은 10자리 계좌번호 전체와 ACNT_NO를 비교한다. 계좌번호, 고객명, 원문을 저장하거나 기록하지 않는다. 호출부에서도 입력과 파싱 예외 원인을 로깅하지 않는다.
- [일별 조회 예제](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_daily_ccld/chk_inquire_daily_ccld.py)의 단일 계좌·하루 조회 응답을 `daily`로 읽는다. 계좌가 행에 없으므로 반드시 요청과 연결한 Scope를 사용한다. 성공한 output1만 처리하며 output2 합계는 제외한다. 연속 조회와 페이지 완결성 확인은 호출부 책임이다. 빈 페이지나 누락된 주문으로 취소를 판정하지 않는다.

## 공식 자료에서 확인한 범위

- [한투 실시간 필드표](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/ccnl_notice/chk_ccnl_notice.py)는 RCTF_CLS를 접수구분으로, [이전 실시간 예제](https://github.com/koreainvestment/open-trading-api/blob/main/legacy/Sample01/kis_domstk_ws.py)는 정정구분으로 표기한다. 두 자료에서 값별 의미는 확인하지 못했다. [정정취소 요청](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/order_rvsecncl/order_rvsecncl.py)의 01과 02는 RVSE_CNCL_DVSN_CD에만 명시돼 있다. 실시간에서는 빈 값 또는 최대 두 자리 숫자를 receiptCode로 구분해 보존하고 action은 UNKNOWN으로 둔다.
- CNTG_YN 1은 접수 계열, 2는 체결이다. RFUS_YN 1은 거부, ACPT_YN 1과 2는 접수와 확인으로 읽는다. 그 외 접수 상태는 UNKNOWN으로 둔다. 확인 또는 미상 통보가 있으면 조회 이후에도 해당 통보의 의미는 UNRESOLVED로 남을 수 있다. 이는 수량 대조와 별개다.
- 일별 조회 필드표는 cnc_cfrm_qty를 취소확인수량으로 표기한다. cncl_yn만으로 수량을 복원하는 규칙이나 정정 이관분의 합산 방식은 확인하지 못했다. 아래 수량 검사는 모호한 행의 반영을 막는 로컬 정책이다.

## 대조 순서

1. Scope, 주문채번지점, 주문번호로 구분해 최초 통보 또는 조회의 Order로 ExecutionReconciler를 만들고 첫 입력부터 accept한다. 주문별 직렬 처리 후 세션 종료 시 폐기한다. 지점과 번호의 선행 0을 보존한다. 종목·방향·주문량·원주문번호가 다르면 거절한다.
2. 원주문번호는 연결 단서다. 정정·취소 자식의 접수나 거부로 부모 상태를 변경하지 않는다. 원주문 지점을 추정하거나 부모와 자식의 누적량을 더하지 않는다. 연결은 별도로 검증한 주문 매핑을 사용하며 관련 번호 모두 재조회한다.
3. Change는 각 채널의 변화다. 통보 시각 역순과 동일 통보 재수신을 표시한다. 체결 ID가 없어 같은 초의 동일 체결과 재전송을 구별할 수 없다. Coverage는 관측한 체결량과 거부·취소 신호를 비교한 결과다. MATCHED도 이력 완전성을 보장하지 않는다. 중복 가능 통보, 단절, 누락 의심, 선도착, 충돌 시 재조회한다.
4. confirmed는 조회로만 갱신한다. 주문량에서 체결·잔여·취소확인·거부 수량을 뺀 값은 0이어야 한다. 취소 표시 Y에는 양수인 취소확인수량을 요구한다. 종료 취소 판정에는 Y와 양수인 취소확인수량, 잔량 0, 거부량 0이 모두 필요하다. 잔량이 있으면 명시된 취소확인수량만 보존한다. 수량 누락·불일치, 일부 거부 등 해석이 불확실한 행은 페이지 전체를 거절하고 이전 확정값을 유지한다. 이 경우 원주문과 자식 주문을 다시 조회한다. 누적값 감소나 잔량 증가가 섞인 충돌, 과거 조회, 종료 후 변경은 이전 값을 보존한다. 충돌은 자동 정산하지 않는다.

OrderGateway의 BrokerAccount, Side, State를 재사용한다. 조회 합계로 개별 Execution ID·체결시각·최초 접수시각·거부 사유를 만들 수 없어 Receipt 변환은 보류한다. ExecutionRecovery.jdbc는 [실전 원장](minhee-storage.md)에 관측·누계·알림을 저장한다. 주문 전송, 네트워크, 복호화, 예약금 처리는 포함하지 않는다.

## 충돌과 재조회 처리

- 같은 페이지에서 같은 Id의 동일 행은 한 건으로 합친다. 내용이 다른 중복 행, 중복 JSON 키, 이어 붙인 응답, 취소 표시와 확인수량의 불일치는 페이지 전체를 거절한다. 일부 거부가 포함된 행도 현재 포트에서 잔량과 종료 상태를 안전하게 표현하기 어려워 보류한다. 이 검사는 페이지 사이의 일관성까지 보장하지 않는다.
- 조회가 통보보다 늦어도 조회 체결량과 잔량의 합이 관측 체결량 이상이면 따라잡을 수 있다. 그보다 작으면 일부 취소라도 충돌이다. 거부 통보와 거부가 아닌 조회도 충돌이다. 최초 조회부터 적용하며 기존 OPEN을 REJECTED로 바꾸지 않는다. 잔량만 줄어드는 일부 취소는 같은 상태에서 허용한다.
- Change.CONFLICT는 해당 조회를 반영하지 않았다는 뜻이다. Coverage.CONFLICT는 통보와 기존 확정값이 모순될 때도 발생한다. 늦은 통보로 확정값을 되돌리지 않는다. 충돌 시 confirmed가 있어도 새 정산이나 예약 해제에 사용하지 않는다. 상충하는 통보가 남아 있으면 재조회만으로 풀리지 않을 수 있다. 이때 주문 매핑과 이력을 별도로 확인한다.
- 한 주문에 하나의 인스턴스를 공유한다. 두 accept 호출은 같은 잠금으로 보호하지만 반환 후 저장·발행 순서는 호출부에서 직렬화해야 한다. 결과의 confirmed는 누적 스냅샷이다. 통보의 FIRST와 ADVANCED에도 기존 확정값이 포함될 수 있어 이를 증분으로 더하면 안 된다.

## 합성 테스트

```sh
./gradlew --offline --max-workers=1 test --tests 'com.stock.api.order.execution.*' --no-daemon
```

## 개인 통보 장애와 당일 주문 복구

- 운영 서버와 `orders.live.enabled=true`인 로컬 서버는 4초 간격으로 한국 시간 당일 활성 계좌의 미완료 주문을 확인한다. 시세 화면과 SSE가 모두 닫혀 있어도 실행된다. 개인 통보가 끊긴 계좌의 `OPEN`, `PARTIALLY_FILLED` 주문은 계좌별로 묶어 REST로 대조한다. 같은 프로세스에서 이 작업은 계좌별 한 번만 진행하며, 연결이 정상이면 기존 통보 처리와 주기적 대조를 유지한다.
- `SUBMITTING`은 초안 생성 후 360초를 기다린다. `UNKNOWN`과 전송 대기 주문은 확인된 한투 참조가 있는 경우만 기존 복구 절차로 대조한다. 참조가 없으면 자동 매칭과 재주문을 하지 않는다. 원주문을 확인해야 한다.
- 누락, 이전 누계, 충돌, REST보다 앞선 통보는 완료로 판정하지 않는다. 체결은 기존 원장과 알림함으로만 반영하고, 서버의 조회 성공을 체결 완료로 해석하지 않는다.
- `KIS private WS stage`에서 승인키 발급, 연결, 구독 전송, 응답 시간 초과, 구독 거절, ID 불일치 및 키 형식 오류를 구분한다. 구독 거절은 허용 형식의 한투 응답 코드만 남긴다. 응답 원문, HTS ID, 계좌, 승인키, 복호화 정보는 기록하지 않는다.
