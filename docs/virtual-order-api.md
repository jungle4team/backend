# 가상 주문 HTTP API

`mock-orders` 프로필에서 활성화한다. `prod`에서는 비활성화한다. 로그인 세션·CSRF 보호와 사용자별 계좌 소유권 확인은 인증 연동이 필요하다. 인증한 세션에서 가상 계좌를 찾는 `VirtualOrderService.Access`, 시세 공급자, 가상 주문과 가상 잔고 어댑터가 모두 있어야 서비스가 기동된다. 실계좌 조회 키는 받지 않는다.

| 요청 | 본문 | 결과 |
| --- | --- | --- |
| POST /api/virtual-orders/drafts | clientOrderId, symbol, side, limitPrice, quantity | 초안 ID와 주문 조건, 만료 시각 |
| POST /api/virtual-orders/{id}/submit | terms에 검토한 주문 조건 전체, confirmed에 true | 상태와 누적 체결 목록 |
| GET /api/virtual-orders/{id} | 없음 | 접수 불명 또는 미체결이면 동일 주문 키로 조회 |
| POST /api/virtual-orders/{id}/cancel | 없음 | 잔량 취소 또는 취소 결과 미확인 |

성공 응답은 200과 `ApiResponse<View>`를 사용한다. 접수 결과가 불분명하면 `UNKNOWN`, 취소 확인 중이면 `cancelPending=true`를 반환한다. 둘 다 기존 ID로 상태를 조회한다. 주문 키를 바꿔 자동 제출하지 않는다. 가상 계좌 UUID는 응답에 포함하지 않는다.

요청 형식 오류는 400, 없는 주문 또는 다른 사용자 주문은 404, 재확인 필요·잔고 부족·취소 불가 등 상태 충돌은 409, 가상 서버 조회 실패는 503으로 응답한다. 로그인과 CSRF 검사는 인증 필터에서 먼저 처리한다.

테이블 정의는 `src/main/resources/db/order/virtual_orders.sql`에 둔다. Gradle이 녹화 스키마의 Flyway V1으로 패키징한다. [저장 구조](minhee-storage.md)를 참고한다. 가상 계좌 ID와 주문 키에 유일 제약을 적용한다. 시연 전용 계정은 실전 계좌와 분리한다. 테스트는 매번 새 PostgreSQL 스키마를 생성해 격리하고 종료 시 그 스키마만 정리한다.
