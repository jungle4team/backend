# 1주 음성 시연과 주문 결과 확인

## 음성 시나리오

1. [종목 검색](stocks.md)에서 삼성중공업 `010140`을 선택하고 현재 차트의 거래소를 확인한다. [주문 상태](trading-status.md)에서 현재 계좌와 종목 권한, 시세·개인 체결통보 연결을 각각 확인한다.
2. “삼성중공업 1주 사 줘”를 한 번에 말한다. 전사문과 주문 액션에서 `010140`, `BUY`, `quantity=1`이 일치하는지 본다. [#60 팀 모드](https://github.com/jungle4team/frontend/blob/8c7da64b61fb0a5390e4a205cb5fe02674392f91/live-draft/artifact/app/ai.js#L109-L140)는 주문 액션이 없을 때 단문을 직접 해석할 수 있다. “매수해 줘” 후 “1주”만 말하는 경우는 AI가 앞선 종목과 방향을 유지하는지 별도로 확인한다. 틀리거나 모호하면 확인을 중단한다.
3. [지정가 후보](voice-limit-reference.md) 요청 `GET /api/accounts/{accountId}/limit-reference?symbol=010140&side=BUY&quantity=1&venue=SESSION`을 확인한다. `SESSION`은 서버의 지원 시간대에 따라 거래소를 고른다. 양 시장 최저가 비교나 신규 SOR 주문 기능은 없다. 거래소가 지정되면 그 거래소를 사용한다.
4. 검토 화면에서 초안의 계좌, 거래일, 종목, 방향, 수량 1주, 실제 거래소, 지정가, 총액을 대조한다. 조회·검토 시연은 여기서 끝낸다. 음성만으로 `submit`을 보내지 않는다. 매도는 `SELL`로 같은 절차를 거치며 보유·매도 가능 수량을 확인한다.
5. 별도 실전 테스트에서 명의자가 직접 최종 확인한 경우에만 [알림과 주문 상세](krx-live-frontend.md)를 대조한다. 접수 `OPEN`과 체결 `FILLED`을 구분한다. `UNKNOWN`이나 응답 유실 시 재전송하지 않는다. 매수와 매도는 `orderId`별로 구분하고 잔고와 매도 가능 수량을 갱신한다.

백엔드 모의 테스트 `KisOrderFlowTest.oneShareVoiceIntentStopsAtReview`는 구조화된 입력부터 KRX·NXT 양 방향의 지정가 후보와 초안까지 검증한다. 마이크, 실제 AI 응답, 프론트 화면, 외부 로그인, 실계좌는 별도 확인 대상이다.

## 로컬 실행 전 확인

- [실행 환경](runtime.md)과 [로그인](google-login.md)을 확인한다. 구글 로그인 사용 시 `local,google`, 기본 콜백 `http://localhost:5173/login/oauth2/code/google`을 쓴다. 시세용 서버 키와 개인 주문 키는 예약 수집 키와 각각 분리한다. 설정값이나 인증정보를 화면·로그에 노출하지 않는다.
- 실전 구성은 `market.server.sharing-enabled`, `market.websocket.enabled`, `market.executions.enabled`, `orders.live.enabled`의 활성화 여부를 확인한다. `prod`, `demo`, `mock-orders`와 조합하지 않는다. [DB V23](database.md)과 당일 [매수 한도·계좌 권한·종목 권한](live-order-guard.md)을 확인한다. 시연을 위해 잠금, 수량 한도, NXT 권한을 자동으로 변경하지 않는다.
- [서버 시간표](../src/main/resources/krx-regular-sessions.properties)에서 2026-12-30은 KRX 09시~15시 30분으로 등록되어 있다. NXT 신규 지정가 지원은 15시 40분부터 20시 전까지다. 시간표에 없는 날, 한투 휴장·시세 상태가 확인되지 않는 경우에는 주문을 진행하지 않는다. 등록 범위는 2027-01-06까지이며 이후 날짜는 확인 후 별도 반영한다.

## 프론트 호환성

- [당일 주문 목록](accounts.md)에서 `cancelable=true`인 KRX·NXT·SOR 원주문만 취소 후보로 표시한다. 동일 종목·가격·수량으로 원주문을 추정하지 않는다.
- 취소 초안에는 새 `clientOrderId`와 선택한 행의 `clientOrderId` → `originalClientOrderId`, `orderNo` → `originalOrderNo`가 필요하다. 주문번호는 앞자리 0을 유지한다. 전량 취소할 때 `remainingQuantity`를 사용한다. 기존 클라이언트가 원주문 번호를 생략하면 차단된다. 외부 주문은 `originalClientOrderId`를 생략하고 [원주문 경로](krx-live-frontend.md)를 유지한다.
- SSE와 알림 목록에서 `side`, `remainingQuantity`, `averageFillPriceKrw`를 읽는다. 평균가는 누적 기준이며 미확인 시 `null`이다. 주문 지정가로 대체하지 않는다.

## 주문별 정산 조회

`GET /api/accounts/{accountId}/live-orders/{id}/settlement`는 로그인한 회원의 연결 계좌와 서버 주문 UUID로 조회한다. `local` 전용이며 `prod`, `demo`, `mock-orders`에서는 꺼진다. 요청할 때 일별 체결과 매매손익을 대조한다. 주기적 호출이나 자동 재조회 예약은 없다.

| `data.status` | 화면 처리 |
| --- | --- |
| `PENDING` | `pendingReason`과 `pendingMessage` 표시. 비용 0원 재검토 등으로 `observed.order` 또는 `observed.roundTrip`이 있으면 잠정치로만 표시 |
| `NO_FILL`, `OUT_OF_RANGE` | 체결 대상이 없거나 조회 기간 밖 |
| `AMBIGUOUS`, `MISMATCH` | 여러 주문에 대한 비용 귀속 불명 또는 자료 불일치. 비용 임의 배분 금지 |
| `PARTIAL` | 확인된 필드만 표시. 누락값은 미확인으로 유지 |
| `MATCHED` | 조회 시점 자료의 대조 결과. 결제 완료 보장은 없음 |

`filledAmountKrw`, `matchedFeeKrw`, `matchedTaxKrw`, `cashAmountKrw`를 사용한다. 같은 날 같은 종목 매수·매도 한 건씩을 연결할 수 있다면 `roundTrip`에 `grossProfitKrw`, `netProfitKrw`, `brokerRealizedProfitKrw`와 비교 결과 `profitStatus`가 포함된다. `timing`은 `UNVERIFIED`, `PROVISIONAL`, `RECHECKED`로 구분한다. 결제일 이후 요청으로 다시 대조한 경우 `checkedOn`과 `settlementDay`를 함께 확인한다.
