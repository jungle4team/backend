# 프론트 연동 안내 · 실전 주문 상태

주문 화면에서 `GET /api/trading/status`를 세션 쿠키와 함께 호출한다. 요청 본문, 계좌 ID, 한투 키, CSRF 헤더는 필요 없다. 응답은 `Cache-Control: no-store`다. 상태 조회는 한투에 접속하거나 주문 활동 시각을 갱신하지 않는다.

## 프론트 변경 사항

1. `src/features/order/target.ts`에서 존재하지 않는 UUID로 주문 상세를 조회하는 로직과 HTTP 오류를 이용한 모드 추정을 제거한다. 서비스 화면에는 가상 주문 버튼이나 대체 주문 경로를 두지 않는다.
2. `GET /api/auth/me`는 로그인·가입 상태와 CSRF 토큰에 사용한다. `kisConnected`는 회원의 계좌 연결 표시다. 이 응답의 `orderLocked`는 현재 고정값이라 주문 버튼 판단에 쓰지 않는다. 계좌 연결은 기존 `POST /api/accounts`, 목록은 `GET /api/accounts`를 사용한다.
3. 주문 화면 진입, 로그인·재인증, 계좌 연결 변경, 시세 재접속, 탭 복귀, 주문 검토 직전에 상태를 다시 확인한다. 계좌나 로그인 세션이 바뀌면 기존 초안과 SSE를 정리하고 이전 요청의 늦은 응답은 무시한다. 검토와 제출 사이에 계좌가 바뀌면 기존 초안으로 전송하지 않는다.
4. 아래 조건에 맞을 때만 실전 주문 검토를 연다. 서버가 반환한 내부 `accountId`를 [주문 및 알림 API](krx-live-frontend.md)에 사용한다. 계좌 목록의 첫 항목을 임의로 고르지 않는다. 제출은 사용자가 검토한 초안을 직접 최종 확인할 때만 한다.

## 계좌 상태 응답 예시

```json
{
  "data": {
    "mode": "LIVE",
    "accountId": 42,
    "accountConnected": true,
    "orderEnabled": true,
    "orderLocked": false,
    "executionFeedConnected": true,
    "executionFeed": {
      "phase": "SUBSCRIBED",
      "reconciliation": "COMPLETE",
      "lastNoticeAt": "2026-12-30T07:19:02Z"
    },
    "reason": "READY"
  }
}
```

```ts
const canReview = data?.mode === 'LIVE' && data.reason === 'READY'
  && data.accountConnected === true && data.orderEnabled === true
  && data.orderLocked === false && Number.isSafeInteger(data.accountId)
  && data.accountId != null && data.accountId > 0
```

| HTTP 또는 data.reason | 화면 동작 |
| --- | --- |
| 401 | 주문을 막고 로그인 안내 |
| 403, `CONSENT_REQUIRED` | 필수 동의 화면 안내 |
| `LIVE_DISABLED` | 실전 주문 미지원. 계좌 연결을 다시 요구하지 않음 |
| `ACCOUNT_REQUIRED` | 본인 한투 실전계좌 연결 안내 |
| `MULTIPLE_ACCOUNTS` | 연결 계좌가 여러 개라 주문 계좌를 정할 수 없다고 표시. 주문 중단 |
| `ORDER_LOCKED` | 주문 활동 없이 30분 경과. 재인증 안내 |
| `NO_PERMISSION` | 오늘 해당 계좌의 실전 주문 권한이 없거나 서버에서 잠김. 주문 중단 |
| `READY` | 위 조건을 만족하면 실전 주문 검토 가능 |
| 조회 중, 404, 5xx, 시간 초과, 알 수 없는 응답 | 주문 비활성화. 실패 시 상태 재조회 제공. 주문 전송 자동 재시도 금지 |

- `mode`는 `LIVE` 또는 `DISABLED`다. [운영 프로필](production-runtime.md)의 `DISABLED`에서는 `orderEnabled=false`여도 연결 계좌와 체결통보 상태가 표시될 수 있다. 주문 채널과 대조가 모두 꺼진 환경에서는 계좌 ID가 null이고 플래그는 모두 false다. 전송은 로컬 또는 운영에서 `orders.live.enabled=true`로 명시해야 한다.
- `LIVE`에서 `accountConnected`는 본인의 실전계좌 연결 상태다. 여러 계좌면 true이고 `accountId`는 null이다. `orderLocked`는 세션의 미사용 잠금만 나타낸다. `orderEnabled`는 세션과 당일 계좌 권한을 포함한다. 종목 허용 여부, 거래 시간, 가격·수량 한도, 호가, 잔고 등은 주문 단계에서 별도로 검사한다.
- `executionFeedConnected`는 본인 계좌의 한투 개인 체결통보 구독이 승인되어 유지 중인지 나타낸다. 시세 WebSocket 연결이나 브라우저 SSE 연결 상태와 구분한다. 상세 상태가 있으면 `executionFeed.phase`를 우선 표시한다. 이 값으로 주문 성공·실패나 체결을 판단하지 않는다. [체결 알림 및 재조회](krx-live-frontend.md) 절차를 따른다.
- 상태 조회는 권한을 부여하지 않는다. 초안 및 제출의 403·409는 해당 주문의 오류 코드에 따라 처리한다. 접수 결과가 불명확하면 기존 주문을 대조한다.

## 개인 체결통보와 원장 대조

- `phase`는 구독 대기(IDLE), 연결 중(CONNECTING), 승인됨(SUBSCRIBED), 미연결(DISCONNECTED) 중 하나다. SUBSCRIBED일 때만 `executionFeedConnected`가 true다.
- `reconciliation`은 당일 주문 원장 대조의 최근 결과다. NOT_CHECKED는 아직 대조 전, COMPLETE는 대조 완료, INCOMPLETE는 누락·불일치 등 미해결 항목 존재, FAILED는 조회 또는 대조 실패다. SUBSCRIBED와 INCOMPLETE가 동시에 올 수 있다. COMPLETE여도 모든 주문의 체결이나 통보 수신을 보장하지 않는다.
- `lastNoticeAt`은 현재 구독 세션에서 처리 결과를 받은 마지막 개인 통보의 서버 수신 시각이다. 접수·취소 통보도 포함하며 기록이 없으면 null이다.
- 기존 `GET /api/accounts/{accountId}/live-notifications/stream`에서 최초 상태와 이후 변경을 이벤트 `execution-feed`로 받는다. 데이터는 위 `executionFeed` 객체와 동일하다. 알림 ID가 없으며 주문 내역, 읽음 상태, 재연결 커서에는 반영하지 않는다. 상태 조회 도중 새 이벤트가 오면 늦은 조회 응답으로 덮어쓰지 않는다.
- 브라우저 SSE 장애는 별도로 표시한다. 재접속 후에는 최신 상태로 갱신하고 실제 주문의 진행 상황은 주문 상세로 확인한다. 연결 상태나 대조 경고만 보고 주문을 재전송하지 않는다.

## 종목과 거래소별 권한 확인

선택한 차트에서 `GET /api/trading/status?symbol=010140&venue=NXT`를 호출하면 기존 `data`에 다음 필드가 추가된다.

```json
{
  "instrument": {
    "symbol": "010140",
    "venue": "NXT",
    "permitted": true,
    "maxQuantity": 1
  }
}
```

- 두 파라미터를 모두 생략하면 기존 계좌 응답만 반환한다. 하나만 지정하거나 중복·빈 값·형식 오류가 있으면 HTTP 400이다. `symbol`은 대문자 영문과 숫자로 구성된 6자리 코드다. `venue`는 `KRX`, `NXT`, `INTEGRATED` 중 하나다.
- `orderEnabled`와 `reason`은 계좌 기준이다. 계좌가 `READY`여도 종목 권한이 없으면 `instrument.permitted=false`, `maxQuantity=0`이다. 계좌가 준비되지 않았거나 조회 전용인 `INTEGRATED`를 선택한 경우에도 같은 값이 내려온다.
- 한국 날짜 기준으로 본인 계좌의 당일 권한, 활성 종목 및 수량 상한을 주문과 같은 규칙으로 확인한다. NXT는 해당 종목의 NXT 허용 설정도 필요하다. 시세나 한투 잔고는 요청하지 않는다.
- 종목별 조회를 쓸 때는 기존 계좌 조건과 함께 응답의 종목·거래소가 현재 선택과 일치하고 `instrument.permitted === true`인지 확인한다. 종목·거래소 전환 전의 응답은 무시한다.
- `maxQuantity`는 서버가 정한 주문 1건당 수량 상한이다. 실제 매수·매도 가능 수량은 [계좌 조회](accounts.md)의 `order-capacity`에서 확인한다. 장 운영 시간, 시세, 가격 및 잔고 조건 등은 주문 단계에서 다시 검사한다. 장 마감 후에도 권한 자체는 true일 수 있다.
