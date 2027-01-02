# 가상 주문 HTTP API

[녹화 시연 서버](replay-wts.md)의 `demo,mock-orders` 조합에서만 사용한다. `prod`에서는 열리지 않는다. 실제 서비스는 [실전 주문 상태](trading-status.md)를 조회하며 가상 주문으로 전환하지 않는다.

| 요청 | 본문 | 결과 |
| --- | --- | --- |
| POST /api/virtual-orders/drafts | clientOrderId, symbol, side, limitPrice, quantity | 초안 ID와 주문 조건, 만료 시각 |
| POST /api/virtual-orders/{id}/submit | terms에 검토한 주문 조건 전체, confirmed에 true | 상태와 누적 체결 목록 |
| GET /api/virtual-orders/{id} | 없음 | 접수 불명 또는 미체결이면 동일 주문 키로 조회 |
| GET /api/virtual-orders/{id}/events | 없음 | 저장된 주문 상태 변경 이력, 오름차순 |
| POST /api/virtual-orders/{id}/cancel | 없음 | 잔량 취소 또는 취소 결과 미확인 |

이력 조회 외의 성공 응답은 200과 `ApiResponse<View>`를 사용한다. 접수 결과가 불분명하면 `UNKNOWN`, 취소 확인 중이면 `cancelPending=true`를 반환한다. 둘 다 기존 ID로 상태를 조회한다. 주문 키를 바꿔 자동 제출하지 않는다. 가상 계좌 UUID는 응답에 포함하지 않는다.

요청 형식 오류는 400, 없는 주문 또는 다른 사용자 주문은 404, 재확인 필요·잔고 부족·취소 불가 등 상태 충돌은 409, 가상 서버 조회 실패는 503으로 응답한다. 녹화 시연은 로컬 주소와 호스트를 확인하며 POST·PUT·DELETE 요청에 `X-Demo-Request: 1`이 필요하다.

[매수 이유 API](buy-reasons.md)는 `/api/virtual-orders/purchases`와 `/api/virtual-orders/buy-reasons`에서 현재 시연 계좌의 체결된 매수만 다룬다. 가상 주문의 `View.id`를 매수 이유의 `orderId`로 전달한다.

테이블 정의는 `src/main/resources/db/order/virtual_orders.sql`에 둔다. Gradle이 녹화 스키마의 Flyway V1으로 패키징한다. [저장 구조](minhee-storage.md)를 참고한다. 가상 계좌 ID와 주문 키에 유일 제약을 적용한다. 시연 전용 계정은 실전 계좌와 분리한다. 테스트는 매번 새 PostgreSQL 스키마를 생성해 격리하고 종료 시 그 스키마만 정리한다.


## 확인과 응답 유실

- 음성 해석 모듈에는 `VirtualVoiceDrafts`만 주입한다. 이 인터페이스는 검토 화면에 쓸 초안만 만들 수 있다. 사용자의 별도 확인은 제출 API가 받는다. 음성 인식기와 로그인 인증은 외부 연동 대상이다.
- 초안의 `expectedAmount`는 지정가 × 수량이다. `projectedWeightPercent`는 전량이 지정가에 체결된다고 가정한 백분율이다. 다른 종목의 평가 금액이 없거나 주문 가능량이 부족하면 null이다. 실제 시계 기준 5분 후 만료된다.
- 제출 응답을 잃거나 정상 HTTP 응답에 유효한 영수증이 없으면 서버가 UNKNOWN을 저장하고 같은 키로 한 번 조회한다. 이미 접수됐다면 조회된 상태를 반환한다. 미발견이나 조회 시간 초과 시 UNKNOWN이 유지된다. 이후 상태 조회만 수행하고 재전송하지 않는다.

## 주문 상태 이력

`GET /api/virtual-orders/{id}/events`는 본인 가상 계좌의 영속화된 상태만 읽는다. 조회 시 Mock Server로 요청을 보내지 않는다. 최신 미체결·체결 상태를 대조하려면 먼저 `GET /api/virtual-orders/{id}`를 호출한다. 초안만 있으면 빈 배열을 반환한다. 확인된 상태가 중간 단계를 건너뛰면 누락된 상태를 추정하지 않는다.

| 필드 | 의미 |
|---|---|
| sequence | 해당 주문 안에서 1부터 증가하는 순번. 같은 주문에서 같은 순번의 이력은 한 번만 표시한다. |
| state | UNKNOWN, OPEN, PARTIALLY_FILLED, FILLED, CANCELED, REJECTED 중 하나 |
| recordedAt | 서버가 상태를 기록한 실제 시각. 녹화 거래 시각은 개별 체결을 참조한다. |
| rejection | REJECTED에서만 거부 사유 코드 제공 |

읽음 처리는 기존 알림함이 담당한다. 접수와 취소는 이력에 표시하며 알림함에 가짜 체결이나 읽음 상태를 생성하지 않는다. 가상 체결과 거부는 커밋된 영수증을 알림 모듈로 전달한다. 알림 처리 실패 시 주문 결과는 유지하며 시연 상태 조회 경로에서 영수증을 다시 확인할 수 있다.
