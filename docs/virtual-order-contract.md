# 가상 주문과 잔고 계약

D는 주문 요청을 검증하고 결과를 저장한다. E는 주문 접수·취소·체결과 가상 잔고 변경을 한 계좌 단위로 직렬화한다. 실계좌 조회에는 `AccountReader`만 사용한다. Mock Server에 한투 키·토큰·계좌번호·잔고를 전달하거나 장애 시 한투로 주문을 전환하지 않는다.

## 공통 인터페이스

- [OrderGateway](../src/main/java/com/stock/api/order/port/OrderGateway.java)의 `submit(LimitOrder)`, `find(Key)`, `cancel(Key)`는 주문별 최신 결과를 반환한다. KRX 지정가만 지원한다.
- [VirtualBalanceReader](../src/main/java/com/stock/api/order/port/VirtualBalanceReader.java)의 `balance(VirtualAccount)`는 해당 계좌의 불변 스냅샷을 반환한다. D의 조회 결과는 사전 검사용이다. 최종 가능 여부는 E가 접수와 동시에 재검사한다.
- 사용자와 시연 세션을 인증한 서버가 가상 계좌 UUID를 결정한다. 초기 현금·보유량은 서버 테스트 데이터로만 설정한다. 미등록 계좌는 거부한다. 초기화할 때 새 계좌와 새 세션을 만든다.
- 주문 식별자는 `Key(VirtualAccount, clientOrderId)`다. 같은 키와 내용이면 기존 결과를 반환하고 내용이 다르면 충돌로 처리한다. 거부·취소 후 다시 주문하려면 사용자 확인과 새 키가 필요하다. D는 가상 계좌 UUID를 실계좌 FK에 넣지 않는다. 가상 주문 저장소에서 계좌 UUID와 주문 키에 유일 제약을 둔다.

## 상태와 응답 유실

| 구간 | 처리 |
| --- | --- |
| D · 제출 전 | `DRAFT`에서 사용자 확인·소유권·만료·중복 검증 후 `SUBMITTING`을 저장하고 한 번만 제출한다. AI는 초안까지만 만든다. |
| D · 접수 불명 | 제출 응답이 끊기면 어댑터가 `OutcomeUnknown`을 던진다. D는 `UNKNOWN`을 저장하고 같은 키로 조회한다. 조회 결과가 없어도 자동 재제출하지 않는다. 재시작 후 남은 `SUBMITTING`도 조회로 복구한다. |
| E · 접수 | `OPEN`은 예약이 완료된 주문이다. `REJECTED`는 예약 없이 거부 사유를 보존한다. 잔고 부족 사유는 `INSUFFICIENT_CASH` 또는 `INSUFFICIENT_QUANTITY`다. |
| E · 체결 | `OPEN`에서 `FILLED`로 바로 진행할 수 있다. 부분 체결은 `PARTIALLY_FILLED`로 누적한다. 미체결 수량이 남아 있는 동안 체결·호가 구독과 남은 수량의 예약을 유지한다. |
| E · 취소 | 미체결 잔량이 있는 주문만 `CANCELED`로 바꾼다. 기존 체결은 유지한다. 반복 취소는 같은 결과를 반환한다. 체결 완료·거부 후 취소는 충돌이다. |
| D · 취소 응답 유실 | 마지막 확정 상태를 유지하고 취소 결과 미확인 이벤트를 기록한다. 조회로 결과를 확인할 때까지 잔고를 임의로 복원하지 않는다. |

`Receipt`는 E가 확정한 상태만 담는다. 최초 응답이나 재조회에서 바로 종결 상태를 받을 수 있다. `receivedAt`은 최초 접수 또는 거부 판정 시각으로 고정한다. 시연 주문과 체결 시각은 공급자 시계를 따르고 인증·사용자 확인 만료와 통신 타임아웃은 실제 시간을 따른다.

- `executions`는 최초 기록 순서대로 누적된 목록이다. 각 항목은 주문 내 고유한 `executionId`와 가격·수량·체결 시각을 담는다. D는 주문과 체결 ID 조합에 유일 제약을 둔다. 같은 결과를 다시 받아도 정산과 알림을 반복하지 않는다.
- 첫 결과에는 `State.canTransitionTo`를 사용하고 이후에는 `incoming.advances(previous)`로 중복과 역순을 거른다. 서로 다른 주문, 최초 판정 시각 변경, 체결 이력 불일치는 오류로 기록하고 원본을 다시 조회한다. 종결 상태는 되돌리지 않는다.
- `filledQuantity()`는 누적 체결량이고 `remainingQuantity()`는 지금 체결 가능한 잔량이다. 10주 중 4주 체결 후 취소하면 두 값은 각각 4주와 0주다. 취소 수량은 6주다.

## 가상 잔고

금액은 원, 수량은 주 단위다. 현금과 보유량에 예약분을 포함한다. 가용 현금은 `cash - reservedCash`, 매도 가능 수량은 `quantity - reservedQuantity`다. 시연은 수수료와 세금을 제외한다.

| 동작 | 매수 | 매도 |
| --- | --- | --- |
| 접수 | 지정가 × 주문 수량만큼 현금 예약 | 보유 수량 중 주문 수량 예약 |
| 체결 | 지정가 × 체결량만큼 예약 해제, 실제 가상 체결 금액 차감, 보유량 증가 및 가중평균 매입가 계산 | 체결량만큼 예약·보유량 차감, 체결 대금 가산, 남은 평단 유지 |
| 취소 | 미체결분의 예약 현금만 해제 | 미체결분의 예약 수량만 해제 |

예를 들어 현금 1,000원으로 100원에 10주 매수를 접수하면 가용 현금은 0원이다. 99원에 전량 체결하면 예약금은 0원, 가용 현금은 10원이다. 가상 지정가는 [호가 잔량에 따른 부분 체결 규칙](mock-replay.md#부분-체결-시연)을 따른다. 가격 조건 평가는 체결가 기준을 유지한다.

## 독립 개발과 검증

D는 테스트에서 `InMemoryMockOrders`에 `seed(Balance)`로 초기 데이터를 주고 같은 객체를 두 인터페이스로 주입한다. 실제 서비스 코드에서는 인터페이스만 의존한다. E는 독립 서버 어댑터에서 [VirtualOrderGatewayContract](../src/test/java/com/stock/api/order/mock/VirtualOrderGatewayContract.java)를 상속한 테스트를 만들고 `connect(initial)`을 구현한다. 초기화는 서버 내부 테스트 경로에서만 수행한다.

```sh
env -u KIS_LIVE_QUOTE_FILE ./gradlew --offline test --tests 'com.stock.api.order.*'
```
