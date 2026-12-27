/**
 * 민희 담당 가격 감시와 알림함. 텔레그램·웹 푸시 발송은 동연 담당.
 *
 * <p>녹화 시연 서버는 로그인과 동의를 검증하는 AlertAccess 빈을 제공하고, 사용자마다
 * 고유한 시세 scope와 가상 계좌를 준비해 AlertRooms.bind(userId, room)를 호출한다.
 * ReplayMarketProvider에 동기 Spring 이벤트 발행기를 연결하고 InMemoryMockOrders는
 * 같은 재생 시계와 유효 시간을 사용한다. 별도 가상 주문의 결과는 Receipt 이벤트로 발행한다.
 * 권한 철회 시 authorized가 즉시 false를 반환하도록 하고 시연 종료 시 unbind한다.
 * DB와 녹화 식별자를 함께 bind하면 조건·예약·알림과 읽음 시각을 복원한다. 외부 전송이나 실전 주문 경로는 없다.
 *
 * <p>인증 PR #11 연동 시 계좌 인터셉터의 로그인·동의·POST CSRF 검증을 두 알림 경로와
 * 하위 경로에도 적용한 후 별도 인증 설정에서 다음 방식으로 AlertAccess 빈을 제공한다.
 * <pre>
 * AlertAccess.verifiedRequest(request, AccountSession.ATTRIBUTE, AccountSession.class, AccountSession::userId)
 * </pre>
 * request는 현재 요청 프록시여야 한다. 검증 후 설정한 요청 속성이 없으면 401을 반환한다.
 * 고정 소유자 한 명을 쓰는 로컬 데모의 replayAccess 빈과 동시에 등록하지 않는다.
 *
 * <p>공유 가상 주문 서버를 쓰는 방은 AlertRoom.observe로 생성한다. 단일 녹화 종목의 알림과
 * 서버가 확인한 주문 결과만 받으며 예약 등록은 거절한다. 사용자별 방에는 요청과 독립적인
 * 권한 확인 함수도 전달한다. 녹화 공급자가 재생 중 같은 스레드에서 직접 호출하는 market 이벤트만
 * 처리한다. 별도 실행기로 전달한 이벤트는 이전 방에서 지연된 이벤트와 구분할 수 없어 무시한다.
 *
 * <p>GET /api/price-alerts로 조회하고 POST로 명시 저장한다. 예시 본문은 다음과 같다.
 * <pre>
 * {"symbol":"005930","venue":"KRX","condition":"AT_OR_ABOVE","targetPrice":105}
 * {"symbol":"005930","venue":"KRX","condition":"DROP_PERCENT","referencePrice":100,
 *  "dropPercent":5,"reservation":{"side":"BUY","limitPrice":95,"quantity":1}}
 * </pre>
 * AT_OR_BELOW는 지정가 이하, DROP_PERCENT는 저장한 기준가 대비 하락률 이상을 뜻한다.
 * 예약은 KRX만 허용한다. POST /api/price-alerts/{id}/{PAUSE|RESUME|CANCEL}은 발동 전
 * 조건만 변경한다. OPEN 이후에는 가상 주문으로 관리한다. fresh가 false이면 평가를 보류한다.
 * GET /api/notifications로 최신순 알림을 조회하고 POST /api/notifications/{id}/read로 읽음 처리한다.
 */
package com.stock.api.alert;
