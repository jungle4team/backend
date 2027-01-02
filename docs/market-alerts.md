# 프론트 연동 · 회원별 시세 감시와 알림 SSE

대상은 운영 프로필(prod + google)의 키움 KRX 시세다. 기존 Google 로그인 및 가입 동의 세션으로 이용한다. 증권 계좌, HTS ID, 개인 체결통보, AI 호출은 필요 없다. 실전 주문 권한과 분리된 읽기 전용 시세 알림이다. 시세 수집이 꺼져 있어도 등록과 조회는 가능하다. ACTIVE는 감시 설정 상태이며 실시간 수신 여부는 /api/health/market에서 확인한다. 미구독 종목의 시세 구독을 자동으로 추가하지 않는다.

## HTTP API

같은 도메인의 세션 쿠키를 보낸다. POST·DELETE에는 GET /api/auth/me의 data.csrfToken을 X-CSRF-TOKEN 헤더로 보낸다. JSON 요청은 Content-Type을 application/json으로 지정한다. GET과 POST 성공 응답은 200이고 본문은 data로 감싼다.

| 메서드와 경로 | 결과 |
|---|---|
| POST /api/price-alerts | 신규 감시 1건. 중복 클릭은 프론트에서 막는다. |
| GET /api/price-alerts | 로그인한 회원의 감시 배열. 관심종목 전체도 1개 규칙으로 반환 |
| POST /api/price-alerts/{id}/PAUSE | PAUSED 상태의 감시. 요청 본문 없음 |
| POST /api/price-alerts/{id}/RESUME | ACTIVE 상태의 감시. 요청 본문 없음 |
| DELETE /api/price-alerts/{id} | 204, 기존 알림 기록은 유지 |
| GET /api/notifications?before=123 | 내 알림을 ID 내림차순으로 최대 100건. before는 제외하며 생략 시 최신부터 |
| POST /api/notifications/{id}/read | 첫 읽음 시각을 보존한 알림 1건 |
| GET /api/notifications/stream?after=123 | text/event-stream. after보다 큰 ID부터 오래된 순서 |

오류는 잘못된 조건 400, 로그인 만료 401, 동의 또는 CSRF 오류 403, 없는 ID·다른 회원 소유 404, SSE 연결 한도 429다. 가격 알림은 개인 주문 SSE와 다른 스트림이다. 녹화 demo의 기존 주문 예약 계약도 별개다.

## 등록 예시

삼성전자 1분 거래량이 직전 5분 평균의 3배 이상이고 해당 분 종가가 176,000원 이상이며 거래대금이 1억원 이상일 때 알린다.

```json
{
  "scope": "SYMBOL",
  "symbol": "005930",
  "venue": "KRX",
  "condition": "AT_OR_ABOVE",
  "targetPrice": 176000,
  "volumeMultiple": 3,
  "minTradeAmountKrw": 100000000,
  "cooldownSeconds": 300
}
```

내 관심종목 전체에 거래량 급증 조건을 등록한다. symbol은 보내지 않는다. 목록이 비어 있어도 등록된다. 기존 PUT·DELETE /api/watchlists/{stockId} 반영 후 추가·제거된 종목에 맞춰 자동 갱신한다. 대상은 회원 본인의 활성 종목이며 종목별로 독립 계산한다.

```json
{
  "scope": "WATCHLIST",
  "venue": "KRX",
  "condition": "VOLUME_SPIKE",
  "volumeMultiple": 3,
  "minTradeAmountKrw": 100000000
}
```

| 필드 | 규칙 |
|---|---|
| scope | 생략 시 SYMBOL. 활성 종목의 6자리 symbol 필요. WATCHLIST이면 symbol 금지 |
| venue | KRX 필수 |
| condition | AT_OR_ABOVE 또는 AT_OR_BELOW는 양의 정수 targetPrice가 필요하다. DROP_PERCENT는 양의 정수 referencePrice와 0 초과 100 미만 dropPercent(소수 둘째 자리까지)를 받는다. 기준가 10% 하락이면 10이다. |
| volumeMultiple | VOLUME_SPIKE는 필수이며 가격 필드를 받지 않는다. 기존 가격·하락률 조건에 지정하면 두 조건을 모두 검사한다. 0 초과 1,000,000 이하, 소수 넷째 자리까지 |
| minTradeAmountKrw | 거래량 조건에서만 사용. 생략 시 0원. 해당 1분의 체결가 × 체결량 합계가 이 금액 이상이어야 한다. |
| cooldownSeconds | 1~86,400초. 기본 300초. 동일 회원·종목에서 가격만 보는 감시끼리, 거래량 조건이 있는 감시끼리 각각 공유한다. 거래량 알림 직후에도 목표가 알림은 온다. 동시에 맞은 같은 종류의 규칙은 가장 긴 간격을 적용한다. |
| reservation | 운영 감시에서는 허용하지 않는다. |

등록 응답은 data에 입력 필드, UUID id, status(ACTIVE 또는 PAUSED), 적용된 기본값을 포함한다. 미사용 필드는 null일 수 있다. 가격만 지정하면 조건을 만족하는 첫 체결에서 알리고 조건을 벗어났다가 다시 진입할 때 재평가한다. 대기 중 놓친 신호는 소급 전송하지 않는다.

## 이벤트와 재연결

```text
id: 123
event: market-alert
data: {"id":123,"alertIds":["d034c580-673d-46c3-a83f-dcbe60202c1d"],"symbol":"005930","venue":"KRX","price":176500,"minute":"2026-12-30T00:51:00Z","volume":43944,"volumeRatio":3.1508,"tradeAmountKrw":7754935950,"createdAt":"2026-12-30T00:52:00.200Z","readAt":null}
```

SSE 데이터는 알림 객체 자체다. UTC를 KST로 변환해 표시한다. minute은 집계 분의 시작이고 createdAt은 알림 생성 시간이다. 가격만 감시하면 거래량·배수·거래대금은 null이다. 같은 판정에서 단일 종목과 관심종목 감시가 겹치면 alertIds에 두 UUID가 들어간다. 알림 id로 중복을 제거한다.

```js
// 로그인 후 알림함을 먼저 조회하고 최신 ID 다음부터 구독한다.
const { data } = await (await fetch('/api/notifications')).json()
const stream = new EventSource('/api/notifications/stream?after=' + (data[0]?.id ?? 0))
stream.addEventListener('market-alert', event => {
  const notice = JSON.parse(event.data)
  upsertNotificationById(notice)
})
// 로그아웃 또는 회원 전환 시 stream.close() 후 화면과 커서를 비운다.
```

브라우저 자동 재연결의 Last-Event-ID가 after보다 우선한다. 둘 다 없으면 0부터 조회한다. 표시용 커서는 회원 간 공유하지 않는다. 서버는 유휴 시 약 15초마다 주석 heartbeat를 보낸다. 360초에 스트림을 종료하고 재접속으로 이어 받는다.

## 판단과 운영 범위

- 정규장 실시간 TAIL 중 DB에 새로 반영된 체결만 전용 스레드에서 처리한다. 과거 BACKFILL, 모의 수집기, 장외와 단절 구간은 운영 알림을 만들지 않는다.
- 거래량은 닫힌 최근 1분과 직전 연속 5개 분으로 계산한다. 예를 들어 09:51은 09:46~09:50과 비교한다. 09:52 첫 정상 체결이 분 경계에서 3초 이내일 때 판정한다. 유동성이 낮아 다음 체결이 늦거나 빈 분이 있으면 판단을 보류한다. 빈 분을 거래량 0으로 가정하지 않는다.
- 신선도 기준은 수신·거래소·송신 상태가 모두 3초 미만이다. 서버와의 시계 오차를 고려해 체결의 수신·거래소 시각은 서버보다 1초까지 앞서도 받는다. 1초를 넘으면 해당 종목의 기준을 다시 모은다. 분봉 계산에는 체결 시각을 사용하고, 늦은 값·중복·순서 역전으로 과거 알림을 보내지 않는다. 끊김과 큐 초과 시 기준을 다시 모은다.
- 감시별 매칭은 서버에서 처리한다. 알림 생성 직전 활성 상태·관심종목 소속·등록 시각을 다시 대조한다. 전체 감시를 걸어도 최대 1,000종목 수집 설정은 바뀌지 않는다. 등록·재개·관심종목 추가 전부터 시작된 분은 알림에서 제외한다.
- 배포 기준은 [V36](../src/main/resources/db/migration/V36__member_market_alerts.sql)이다. 운영 배포와 사설 WSS 연결 전에는 운영 알림 수신을 검증할 수 없다.
