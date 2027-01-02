# 내 계좌 포트폴리오 비중

현재 비중만 표시할 때는 GET을 사용한다. 20주와 10주처럼 여러 수량을 비교할 때는 한 POST에 묶어서 보낸다. 각 요청은 [본인의 활성 실전계좌](accounts.md)에서 잔고를 한 번 읽고 종목 분류를 일괄 조회한다. 요청이 다르면 기준 시각도 달라질 수 있다.

두 경로 모두 로그인 세션과 필수 약관 동의가 필요하다. `local` 또는 [운영 `prod,google`](production-runtime.md)에서 제공한다. 응답은 `Cache-Control: no-store`를 사용한다.

## 현재 비중

`GET /api/accounts/42/portfolio?sectorLimitPct=45`

- `data.before`에 현재 비중이 담기고 `data.scenarios`는 빈 배열이다.
- `sectorLimitPct`는 선택 사항이다. 0~100 사이의 퍼센트로 소수 둘째 자리까지 받는다. 45는 45%다. 생략하면 상한을 판정하지 않는다. 상한은 요청에만 적용하며 사용자 설정을 저장하거나 주문을 막지 않는다.
- `data.fetchedAt`은 잔고 조회가 끝난 시각이다. 종목별 `quoteAsOf`는 원천에서 확인한 시세 시각으로, 실전 잔고에서는 null이다. 잔고의 현재가와 평가액을 고정하고 추가 시세를 요청하지 않는다.

## 추가 매수 가정

`POST /api/accounts/42/portfolio/simulations`에 JSON 본문과 `X-CSRF-TOKEN` 헤더를 보낸다. 200 응답은 계산 결과이며 주문 초안, 주문, 체결, 거래 기록, 알림을 생성하지 않는다.

한 가지 가정은 `changes`로 보낸다. 여러 종목을 넣으면 같은 가정 안에서 모두 매수한 것으로 계산한다.

```json
{
  "changes": [{"symbol": "005930", "delta": 20}],
  "sectorLimitPct": 45
}
```

여러 가정을 비교할 때는 `scenarios`를 사용한다. 아래 요청에서 두 번째 가정은 원래 보유량에 10주만 더한다.

```json
{
  "sectorLimitPct": 45,
  "scenarios": [
    {"changes": [{"symbol": "005930", "delta": 20}]},
    {"changes": [{"symbol": "005930", "delta": 10}]}
  ]
}
```

- 최상위 `changes`와 `scenarios` 중 하나만 지정한다. 한 요청에 가정 1~10개, 가정별 종목 1~100개를 허용한다.
- `symbol`은 영문 대문자·숫자 6자리 보유 종목 코드다. 한 가정에서 같은 종목을 두 번 지정할 수 없다. `delta`는 0 이상의 정수 주수(int64)다. 0주는 변경 없이 비교한다. 매도와 미보유 종목 신규 편입은 지원하지 않는다.
- 단일 가정도 응답은 `data.scenarios[0]`에 있다. 여러 가정의 응답 순서는 요청 순서와 같다. 각 가정은 `changes`, `status`, `problemSymbol`, `purchaseAmountKrw`, `after`를 반환한다. 실패한 가정은 `after`가 null이다. 나머지 가정은 독립적으로 계산한다.

## 응답 읽기

실전 계좌의 `data`에는 `accountId`, `environment`, `fetchedAt`, `cashBasis`, `costsIncluded`, `sectorLimitPct`, `status`, `before`, `scenarios`가 담긴다. `before`와 성공한 각 `after`의 필드는 같다.

| 필드 | 의미 |
| --- | --- |
| `totalAssetsKrw` | 잔고 총평가액. 모든 비중의 분모로 사용한다. |
| `holdingsValueKrw` | 전체 주식 평가액. 매수 가정에서는 매수 대금만큼 증가한다. |
| `cashKrw`, `cashWeightPct`, `cashWeightChangePp` | 기준 현금, 총자산 대비 비중(%), 원본 대비 변화(%p) |
| `unreconciledAmountKrw` | 총평가액 − 주식 평가액 − 기준 현금. 양수 또는 음수가 될 수 있으며 현금에 합산하지 않는다. |
| `positions[]` | 종목코드, 종목명, 수량, 현재가, 시세 기준 시각, 업종 코드·분류일·검토 필요 여부, 평가액, 비중과 변화 |
| `sectors[]` | 업종 코드·이름, 평가액, 비중과 변화, 업종 상한 초과 여부 |

원화 평가액은 `evaluationAmountKrw`, 비중은 `weightPct`, 원본 대비 변화는 `weightChangePp`다. 비중 변화는 평가액 차이 × 100 ÷ 총평가액으로 계산한다. 금액을 먼저 합산한 뒤 소수 둘째 자리까지 반올림한다. `before`의 변화는 0이다. 총평가액이 0 이하이거나 평가액 합계를 검증하지 못하면 비중과 변화는 null이다.

### 현금 기준

실전은 현재 프론트와 같은 D+2 추정 예수금(`D2_ESTIMATED_DEPOSIT`)을 사용한다. 주문 가능 금액과 다를 수 있으며, 차액이 있으면 주식과 현금 비중의 합도 100%와 다를 수 있다. 가상·샘플 계산은 보유 현금(`CASH`)을 사용한다. 가상 잔고의 예약분은 총자산에 포함하고 매수 가정에 쓸 수 있는 금액에서 제외한다.

### 가격과 비용

각 가정에서 잔고의 현재가 × 추가 수량만큼 현금을 줄이고 주식 평가액을 늘린다. 가격 변동과 비용은 제외하므로 총평가액은 그대로다. `costsIncluded`는 false다. 실제 주문 가능 여부는 [주문 가능량 API](accounts.md#실전계좌-주문-가능량)로 따로 확인한다.

### 업종 분류

하나의 활성 종목과 연결되는 코드에만 마스터의 업종을 적용한다. ETF는 ISIN과 상장명이 일치하는 프로필을 사용한다. `sectorAsOf`와 `sectorNeedsReview`는 현재 분류표의 기준일과 검토 필요 여부다. 미연결·중복·업종 미지정 종목은 `UNCLASSIFIED`(미분류)에 합산한다. `exceedsLimit`은 반올림 전 금액으로 비교하며 상한과 같으면 false다. 미분류, 상한 미지정, 비중 계산 불가 시 null이다.

## 결과 상태

| HTTP 200의 상태 | 의미 |
| --- | --- |
| `OK` | 계산 성공 |
| `NON_POSITIVE_ASSETS` | 총자산이 0 이하 |
| `VALUATION_UNAVAILABLE` | 잔고·시세의 공통 입력에 평가 금액이 없거나 유효하지 않음 |
| `HOLDINGS_MISMATCH` | 종목 평가액 합이 잔고의 주식 평가액과 다름 |
| `NOT_HELD` | 해당 종목을 보유하지 않음 |
| `PRICE_UNAVAILABLE` | 추가 매수할 종목의 현재가를 사용할 수 없음 |
| `PRICE_MISMATCH` | 해당 종목의 기존 수량 × 현재가가 잔고 평가액과 다름 |
| `QUANTITY_OVERFLOW` | 변경 후 주수가 정수 표현 범위를 초과함 |
| `INSUFFICIENT_CASH` | 가정의 총 매수 대금이 계산에 사용할 수 있는 현금을 초과함. 필요한 매수 대금은 반환함 |

`data.status`는 원본 잔고의 상태다. 정상일 때도 `data.scenarios[i].status`를 각각 확인한다. 형식 오류는 400, 미인증 401, 필수 동의·CSRF·한투 인증 실패는 403, 타인·미존재·해제 계좌는 404, 지원하지 않는 본문 형식은 415다. 한투가 잔고 필수값을 누락하면 [공통 오류 규격](runtime.md#mvc-오류-응답)에 따라 502를 반환한다.

## 샘플 검산

[고정 샘플](../src/test/resources/analysis/sample-account.json)에서 총자산 2,000만 원, 삼성전자 50주, 현재가 78,000원, 업종 상한 45%를 사용했다. [자동 테스트](../src/test/java/com/stock/api/analysis/PortfolioCalculatorTest.java)가 아래 결과와 원본 불변을 확인한다.

| 가정 | 삼성전자 비중 | 현금 | 현금 비중 | 반도체 평가액 | 반도체 비중 | 변화 | 상한 초과 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 원본 | 19.50% | 3,000,000원 | 15.00% | 8,000,000원 | 40.00% | 0.00%p | 아니요 |
| 20주 | 27.30% | 1,440,000원 | 7.20% | 9,560,000원 | 47.80% | +7.80%p | 예 |
| 10주 | 23.40% | 2,220,000원 | 11.10% | 8,780,000원 | 43.90% | +3.90%p | 아니요 |
