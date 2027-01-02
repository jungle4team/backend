# 내 계좌 보유 종목 조건검색

`GET /api/accounts/{accountId}/holdings/screen`은 로그인한 회원의 [활성 실전계좌](accounts.md)에서 보유 수량이 양수인 종목만 조회한다. 필수 약관 동의가 필요하며 `local` 또는 [운영 `prod,google`](production-runtime.md)에서 제공한다. 응답에는 `Cache-Control: no-store`를 설정한다. 잔고·시세·검색 결과를 저장하거나 주문을 만들지 않는다.

## 요청

등락률이 -1.2% 이상 0% 미만인 보유 종목을 찾는다.

```http
GET /api/accounts/42/holdings/screen?dayChangePct=gte:-1.2&dayChangePct=lt:0
```

여기에 시가총액 100조 원 이상, 누적 거래대금 300억 원 초과 조건을 더한다.

```http
GET /api/accounts/42/holdings/screen?marketCapKrw=gte:100000000000000&dayChangePct=gte:-1.2&dayChangePct=lt:0&tradingValueKrw=gt:30000000000
```

| 파라미터 | 의미 | 입력 값 |
| --- | --- | --- |
| `marketCapKrw` | 시가총액(원) | 0 이상 정수, 최대 19자리 |
| `dayChangePct` | 전일 대비 등락률(%) | 음수 가능, 정수부 1~5자리와 소수부 최대 2자리. -1.2는 -1.2% |
| `tradingValueKrw` | 누적 거래대금(원) | 0 이상 정수, 최대 19자리 |
| `afterSymbol` | 직전 응답의 `nextAfterSymbol` | 선택 사항. 숫자와 영문 대문자 6자리, 앞의 0을 유지 |

세 조건 중 하나 이상을 지정한다. 값은 `gt`(초과), `gte`(이상), `eq`(같음), `lte`(이하), `lt`(미만)와 숫자를 콜론으로 연결한다. 같은 항목에 하한과 상한을 모두 지정하면 구간으로 검색한다. 프론트에서는 `URLSearchParams.append`로 같은 키를 두 번 넣는다. 모든 조건은 AND로 결합하고 반올림 없이 비교한다.

## 시세와 다음 페이지

- `BALANCE`는 등락률만 검색할 때 사용한다. 잔고의 현재가와 등락률로 전체 보유 종목을 확인하며 별도 시세 호출은 없다. 시총과 거래대금은 null이다.
- `KRX`는 시총 또는 거래대금 조건이 있을 때 사용한다. [설정한 시세 공급자](production-runtime.md#시세-공급자와-거래-증권사)로 각 종목을 순서대로 확인한다. 키움은 현재 연결의 최신 체결과 주식 수로 시총을 계산하며 한투로 대체 조회하지 않는다. 한투는 [현재가 응답](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/chk_inquire_price.py)의 [시총](market-rest.md#현재가와-종목-위험-표시)을 억 원에서 원으로 환산하고 누적 거래대금 원값을 사용한다. 종목마다 조회 시각이 다를 수 있다.
- [한투 호출 제한](kis-rate-limit.md)을 고려해 KRX 조회는 한 요청에서 종목코드 오름차순으로 최대 10종목을 확인한다. `totalHoldings`는 전체 보유 종목 수, `scannedCount`는 이번에 확인한 종목 수다. 일치하는 종목이 없어도 `nextAfterSymbol`이 있으면 동일 조건에 `afterSymbol`을 추가해 다음 페이지를 요청한다. null이면 끝이다. 페이지마다 잔고를 다시 읽으므로 조회 중 보유 종목이나 시세가 바뀔 수 있다.

## 응답과 화면 표시

아래는 위 복합 조건을 [샘플 계좌](../src/test/resources/analysis/sample-account.json)의 다섯 종목에 적용한 예시다. [자동 테스트](../src/test/java/com/stock/api/screener/HoldingScreenServiceTest.java)와 같은 값으로, 계좌 ID와 환경은 연동 예시용이다.

```json
{
  "data": {
    "accountId": 42,
    "environment": "REAL",
    "balanceFetchedAt": "2026-12-30T01:00:00Z",
    "quoteSource": "KRX",
    "lastQuoteFetchedAt": "2026-12-30T01:00:00Z",
    "totalHoldings": 5,
    "scannedCount": 5,
    "nextAfterSymbol": null,
    "matches": [{
      "symbol": "005930",
      "name": "삼성전자",
      "quantity": 50,
      "currentPriceKrw": 78000,
      "marketCapKrw": 460000000000000,
      "dayChangePct": -1.2,
      "tradingValueKrw": 32000000000,
      "quoteAsOf": "2026-12-30T01:00:00Z",
      "quoteFetchedAt": "2026-12-30T01:00:00Z"
    }],
    "unavailable": []
  }
}
```

- 종목별 `quoteAsOf`가 있으면 한국 시각으로 변환해 “시세 기준 10:00:00”으로 표시한다. 원천에서 영업일과 시각을 함께 확인하지 못하면 null이다. 이때는 `quoteFetchedAt`을 “조회 10:00:00”으로 표시한다. 실전 잔고에는 시세 시각이 없고 KRX 현재가도 시각 제공이 보장되지 않는다.
- `balanceFetchedAt`은 잔고 조회 완료 시각이다. `lastQuoteFetchedAt`은 이번 페이지에서 마지막으로 시세를 받은 시각이다. 시세가 한 건도 없으면 null이다. 이 값으로 종목별 거래 시각을 추정하지 않는다.
- `matches`는 모든 조건을 만족한 종목이다. 필요한 값이 없어 판단할 수 없는 종목은 `unavailable`에 `symbol`, `name`, `missingFields`, `quoteAsOf`, `quoteFetchedAt`으로 반환한다. 다른 조건에서 이미 탈락한 종목은 두 목록에서 모두 제외한다. 시총 0은 미제공, 등락률 0%와 거래대금 0원은 유효한 값이다.
- `totalHoldings`가 0이면 보유 종목이 없다. 모든 페이지를 확인한 후 `matches`와 `unavailable`이 모두 비었을 때만 전 종목이 조건에 맞지 않는다고 안내한다.

## 오류

[공통 오류 응답](runtime.md#mvc-오류-응답)을 사용한다. 잘못된 조건이나 계좌 ID는 400, 로그인 누락은 401, 동의 누락·한투 인증 실패는 403, 타인·해제·미등록 계좌는 404다. 시세의 종목 불일치나 형식 오류는 502, 시세 인증 미설정·호출 제한은 503, 시간 초과는 504로 요청 전체가 실패한다. 실패한 페이지의 일부 결과는 반환하지 않는다.
