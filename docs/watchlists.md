# 회원별 관심종목 API

로그인과 필수 동의를 완료한 회원은 한투 계좌 연결 없이 관심종목을 관리할 수 있다. 회원은 서버가 세션으로 식별한다. 회원 ID나 계좌 ID를 보내지 않는다. 관심종목을 추가해도 시세 구독이나 주문, 가격 알림은 시작되지 않는다.

| 요청 | 성공 응답 | 동작 |
| --- | --- | --- |
| `GET /api/watchlists` | 200 | 내 목록 전체를 최근 추가순으로 조회한다. 같은 시각이면 `stockId` 내림차순이다. |
| `PUT /api/watchlists/{stockId}` | 204 | 활성 종목을 추가한다. 중복 요청은 기존 추가 시각과 순서를 유지한다. |
| `DELETE /api/watchlists/{stockId}` | 204 | 내 목록에서만 제거한다. 이미 없거나 비활성화된 종목도 해제할 수 있다. |

세션 쿠키를 모든 요청에 포함한다. PUT과 DELETE는 요청 본문 없이 [로그인](google-login.md) 후 `GET /api/auth/me`에서 받은 `data.csrfToken`을 `X-CSRF-TOKEN` 헤더에 보낸다. 204 응답에는 본문이 없다. 응답은 `Cache-Control: no-store`로 제공한다.

## 프론트 연동 예시

1. [종목 검색](stocks.md) `GET /api/stocks?query=삼성중공업`에서 선택한 행이 `id=352`, `symbol="010140"`이라고 가정한다. ID는 환경별로 다르므로 예시 숫자를 고정하지 않는다.
2. 별표를 누르면 `PUT /api/watchlists/352`를 보낸다. 경로는 검색 결과의 `id`를 쓴다. 6자리 `symbol`은 앞자리 0을 유지하고 시세·차트에 쓴다.
3. 성공 후 `GET /api/watchlists`로 목록을 갱신한다. 최초 목록은 `{"data":[]}`다. 별표 여부는 검색 결과의 `id`와 목록의 `stockId`로 비교한다.
4. 별표를 해제하면 `DELETE /api/watchlists/352`를 호출한다. 로그아웃 또는 회원 전환 시 이전 목록을 비우고 뒤늦게 도착한 이전 사용자의 응답을 무시한다.

```json
{
  "data": [
    {
      "stockId": 352,
      "symbol": "010140",
      "name": "삼성중공업",
      "market": "KOSPI",
      "stockType": "COMMON",
      "currency": "KRW",
      "active": true,
      "addedAt": "2026-12-29T10:00:00Z"
    }
  ]
}
```

`market`은 상장시장이다. 차트의 KRX·NXT 선택에 따라 즐겨찾기를 중복 등록하지 않는다. 이름과 활성 상태는 조회 시점의 마스터를 따른다. 상장시장 변경으로 새 ID가 생기면 이전 ID는 `active=false`로 남는다. 해당 항목은 비활성 상태를 표시하고 삭제만 허용한다. `active=true`만으로 실전 주문 가능 여부를 판단하지 않는다.

## 오류와 데이터 범위

| HTTP | 코드 | 처리 |
| --- | --- | --- |
| 400 | `BAD_REQUEST` | `stockId`는 양의 정수여야 한다. |
| 401 | `UNAUTHORIZED` | 세션을 다시 확인하고 로그인한다. |
| 403 | `CONSENT_REQUIRED` | 필수 동의를 완료한다. |
| 403 | `CSRF_INVALID` | 현재 세션의 CSRF 토큰을 다시 확인한다. |
| 404 | `NOT_FOUND` | PUT 대상이 없거나 비활성화됐다. 종목을 다시 검색한다. |

[Flyway V19](../src/main/resources/db/migration/V19__member_watchlists.sql)가 회원과 종목의 복합 기본키로 중복을 막는다. 사용자 삭제 시 해당 관심종목 행도 삭제한다. 기존 브라우저 로컬 목록을 서버로 자동 이관하지 않는다.

세션 보호가 적용되는 `google` 또는 `local` 프로필에서 사용한다. `demo`에서는 비활성화하며 `prod`에서는 `google`이 필요하다.

## 관심종목 시세 일괄 조회

`GET /api/watchlists/quotes?venue=KRX&offset=0&limit=5`는 현재 로그인한 회원의 목록을 기존 정렬 순서로 읽고 시세를 붙인다. 시세 제공자가 활성화되는 local 또는 prod+google 환경에서 사용한다. 회원 ID를 받지 않는다.

- `venue` 기본값은 KRX다. 키움은 KRX만 제공하고 다른 거래소로 요청해도 KRX 가격을 대신 사용하지 않는다.
- `offset`은 0부터 시작한다. 키움은 메모리에서 기본 20개, 최대 50개를 읽는다. 한투는 활성 종목마다 REST 호출이 필요해 기본과 최대 모두 5개다. 범위를 벗어나면 400이다.
- 응답은 `data.venue`, `data.offset`, `data.hasMore`, `data.items[]`다. 다음 페이지는 받은 항목 수만큼 offset을 늘린다. 목록을 추가·삭제하면 첫 페이지부터 다시 조회한다.
- 항목에는 `stockId`, `symbol`, `name`, `tradingDay`, `fetchedAt`, `status`, `price`(원), `changePercent`(전일 대비 %, 2.5이면 2.5%), `volume`(누적 주수)이 있다. 키움의 전일 대비 값과 부호가 모순되면 등락률만 비워 둔다.
- `INACTIVE`는 비활성 종목이며 제공자 조회를 건너뛴다. 나머지 [상태와 시간 기준](market-rest.md#ai-응답용-시세)은 AI용 조회와 같다. 개별 종목의 시세 장애는 다른 행에 영향을 주지 않는다. 인증·동의 거절은 요청 전체에 적용한다.
- 이 API는 조회 시점의 목록을 반환한다. 계속 수신할 종목은 [기존 시세 웹소켓](market-websocket.md)을 사용한다. 목록 조회 자체는 구독을 만들지 않는다.
