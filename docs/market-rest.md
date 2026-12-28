# 국내 주식 시세 REST

모두 로그인 후 GET으로 호출한다. 종목코드는 숫자와 영문 대문자로 구성된 6자리이며 시장은 필수다. `KRX`는 J, `NXT`는 NX, `INTEGRATED`는 UN으로 요청한다. 시장 간 대체나 합산은 하지 않는다.

| 요청 예 | 성공 본문 `data`의 주요 필드 |
| --- | --- |
| `/api/stocks/005930/quotes?venue=KRX` | 원주가 기준 현재가 price, 시가 open, 당일 고가 high, 당일 저가 low, 누적 거래량 volume, tradingDay, basis, 52주 최고·최저가와 기록일 및 대비율 |
| `/api/stocks/005930/market-status?venue=NXT` | 장 구간 phase, 원본 operatingCode, 호가 접수 시각 quoteTime, tradingDay |
| `/api/stocks/005930/candles?venue=INTEGRATED&period=DAILY&basis=ADJUSTED&from=2021-12-25&to=2026-12-25` | period, basis, from, to, 거래일 오름차순 candles 배열. 각 봉은 tradingDay, open, high, low, close, volume을 담는다. |

세 응답에 symbol, venue, fetchedAt이 들어간다. 가격은 원, 거래량은 주 단위다. fetchedAt은 서버가 조회를 마친 한국 시각이다. 체결 시각이나 데이터의 최신성을 보장하지 않는다. 현재가와 장 상태의 tradingDay는 한투가 stck_bsop_date를 제공할 때만 채운다. 날짜를 알 수 없는 호가 접수 시각은 날짜 없이 `09:00:01+09:00` 형식으로 전달한다.

## 52주 최고·최저가

기존 [주식현재가 시세](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/chk_inquire_price.py) 응답의 `output`에서 다음 값을 읽는다. 현재가 요청 한 번으로 조회하며, 별도 일봉 요청이나 비율 재계산은 하지 않는다.

| 항목 | 최고가 기준 필드 | 최저가 기준 필드 | 형식 |
| --- | --- | --- | --- |
| 52주 가격 | `week52High` | `week52Low` | 원 단위 정수 |
| 기록일 | `week52HighDate` | `week52LowDate` | `YYYY-MM-DD` |
| 해당 가격 대비 현재가 변동률 | `changeFrom52WeekHighPct` | `changeFrom52WeekLowPct` | 부호가 있는 백분율. `-51.05`는 최고가보다 51.05% 낮다는 뜻이다. |

각 필드가 없거나 비어 있으면 해당 값은 null이다. 가격 0과 기록일 `00000000`도 null로 처리한다. 변동률 0%는 그대로 전달한다.

## 기간과 데이터 없음

- 일봉 DAILY는 최대 5년, 주봉 WEEKLY는 최대 10년이다. from과 to를 모두 포함한다. 1900년 이전, 역순, 한국 기준 미래 날짜는 거절한다. ADJUSTED는 수정주가(0), ORIGINAL은 원주가(1)다.
- [국내주식기간별시세](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_daily_itemchartprice/inquire_daily_itemchartprice.py)의 100건 제한에 맞춰 일봉은 달력 기준 100일씩 순차 요청한다. 예시의 5년은 19회다. 주봉은 한투 W 응답을 사용하고 중간 페이지는 100번째 주 일요일에 닫는다. 한투가 붙인 영업일이 페이지 범위에 있는 봉만 반환한다. 진행 중인 주의 값은 바뀔 수 있다.
- 빈 페이지도 다음 구간을 조회한다. 같은 거래일의 동일한 봉은 한 번만 반환한다. 같은 페이지에서 값이 충돌하거나 한 페이지라도 실패하면 전체 요청이 실패한다.
- 봉이 없으면 200과 빈 candles를 반환한다. 현재가가 0이거나 현재가·장 상태 조회의 상세 객체가 비어 있으면 404다. 무거래, 휴장, 시장 미지원 중 어느 경우인지 단정하지 않는다.

## 장 상태 해석

[주식현재가 호가·예상체결](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_asking_price_exp_ccn/chk_inquire_asking_price_exp_ccn.py)과 한투 전체문서 2026-12-23 기준으로 output1의 new_mkop_cls_code와 aspr_acpt_hour를 읽고 output2의 stck_shrn_iscd를 검증한다. [현재가](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/chk_inquire_price.py)는 output에서 종목을 검증한다.

| 코드 | phase |
| --- | --- |
| 10 | PRE_OPEN |
| 20 | REGULAR |
| 21 | CLOSING |
| 30, 31, 40 | AFTER_HOURS |
| 49 | AFTER_HOURS_INDICATIVE |
| 00 및 미분류 | UNKNOWN |

00은 장전 예상체결과 장마감 동시호가에 모두 쓰인다. 이 값은 종목별 호가에서 관측한 장 구간이다. 휴장일, 거래정지, 주문 가능 여부 판정에 사용하지 않는다.

## 인증과 오류

[한투 인증 PR #11](https://github.com/jungle4team/backend/pull/11/commits/0e948b341a9de44abf62078cb0596174bcb297b8) 기준으로 계좌 인터셉터는 `/api/accounts/**`에만 적용된다. [회원 PR #10](https://github.com/jungle4team/backend/pull/10)에는 로그인 세션 발급이 없다. 두 PR만 병합해도 시세는 자동으로 활성화되지 않는다.

1. 인증 연동 시 `QuoteClientProvider.forCurrentUser(symbol, venue)` 구현 빈에서 매 요청마다 서버 세션과 필수 동의를 검증한다. #11의 AccountSession.consented()는 auth 패키지에서만 접근할 수 있다. 시세 경로에도 동일한 검증을 적용하거나 인증 쪽에서 검증된 사용자만 제공해야 한다. Principal 이름이나 요청의 userId, accountId를 신뢰하지 않는다.
2. 서버가 선정한 소유 계좌의 내부 ID와 회원 ID로 `KisAuthenticatedClient.executeRead`를 호출한다. #11의 구현은 local에서만 활성화되며 prod는 제외한다. 가용 계좌가 없으면 Optional.empty()를 반환한다. 클라이언트를 사용자 간 공유하지 않는다.
3. 현재가는 `KisReadRequest.CurrentPrice(KisReadRequest.Market.valueOf(venue.name()), symbol)`로 요청한다. 반환된 Price의 market, symbol을 대조하고 `QuoteController.Price.currentOnly(symbol, venue, price.currentPriceKrw())`로 변환한다. 원 단위 정수만 허용한다. 이 경로에서 제공되지 않는 open, high, low, volume, tradingDay와 52주 관련 여섯 필드는 null이다.
4. #11의 sealed KisReadRequest에는 장 상태와 기간별 시세가 없다. 두 요청이 추가되기 전까지 현재가 전용 Client는 해당 조회를 503으로 거절한다. 임의 URL, TR ID, 인증 헤더를 받는 공통 API를 추가하지 않는다. KisQuotes는 전체 응답을 변환하는 패키지 내부 구현이며 자체 인증이나 전송을 하지 않는다.

[공통 오류 형식](runtime.md#mvc-오류-응답)을 따른다. 입력 오류는 400, 연동 후 로그인·동의 누락은 각각 401·403이다. 제공 빈이나 가용 계좌가 없거나 지원하지 않는 조회는 503이다. 단건 데이터 없음과 계좌 소유권 조회 실패는 404다. 한투 전송·응답 변환 실패는 502로 처리한다. 한투 원문과 예외 메시지는 반환하지 않는다.

## 현재가와 종목 위험 표시

[한투 현재가 응답 필드](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/chk_inquire_price.py)에 따라 전체 응답이 있을 때만 채운다. 현재가 단독 공급자에서는 추가 필드가 null이다.

| 필드 | 원본 | 표시 방법 |
| --- | --- | --- |
| changePercent | prdy_ctrt | 전일 대비율. 부호를 유지하며 -3.45는 -3.45%다. 미수신은 null이다. |
| marketCapKrw | hts_avls | [억원 단위](https://pkg.go.dev/github.com/kenshin579/korea-investment-stock/domestic) 값을 원으로 변환한다. |
| upperLimitPrice / lowerLimitPrice | stck_mxpr / stck_llam | 상한가·하한가(원). 시가총액과 가격의 0은 미제공으로 다룬다. |
| temporarilyHalted / managed | temp_stop_yn / mang_issu_cls_code | 임시 정지·관리종목 각각 Y는 true, N은 false, 미확인은 null이다. |
| marketWarning | mrkt_warn_cls_code | [시장경고 코드](https://docs.pyqqq.net/reference/brokerage/kis/_gen/domestic_stock/pyqqq.brokerage.kis.domestic_stock.KISDomesticStock.get_price.html) 00 NONE, 01 CAUTION, 02 WARNING, 03 RISK. 나머지는 UNKNOWN이다. |
| industryName | bstp_kor_isnm | 현재 업종명. 과거 분류나 업종별 종목 목록을 의미하지 않는다. |

표시용 정보다. 미확인을 정상 상태로 간주하거나 임시 정지 여부만으로 주문 가능 여부를 결정하지 않는다.

## 수급·비교·개장일·VI

아래 조회도 서버 측 인증과 계좌 소유권 검사 후에만 실행한다. 현재가만 제공하는 인증 어댑터에서는 503을 반환한다. 전체 응답을 받는 경우에도 별도 한투 HTTP 전송 경로를 만들지 않는다. 신규 조회는 인증 제공자와 호출 한도 제어기를 연결한 뒤에 실사용할 수 있다. 아래 시험은 모의 응답 기준이다.

| GET 경로 예시 | 결과 |
| --- | --- |
| `/api/stocks/005930/investor-flow?venue=KRX` | `asOf`까지의 최근 1·5·20개 관측 거래일을 각각 `oneDay`, `fiveDays`, `twentyDays`로 전달한다. 각 기간의 `individual`, `foreign`, `institutional`은 개인·외국인·기관의 순매수 수량(주)이다. |
| `/api/stocks/005930/industry-comparison?venue=KRX&peers=000660,035420` | 기준 종목과 지정한 후보 중 업종명이 같은 종목의 부호 있는 변동률을 반환한다. 기준 종목이 첫 행이다. |
| `/api/stocks/005930/market-calendar?venue=KRX` | 한국 기준 오늘 날짜 `date`, 개장일 여부 `openDay`, 오늘 이후 첫 거래일 `nextTradingDay`, 확인 가능한 다음 정규장 개장 시각 `nextRegularOpenAt`을 전달한다. |
| `/api/stocks/005930/vi-status?venue=KRX` | 당일 해당 종목의 가장 최근 VI 이벤트에서 발동 상태 `active`, 발동 시각 `triggeredAt`, 해제 시각 `releasedAt`을 전달한다. |

- [한투 주식현재가 투자자](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_investor/inquire_investor.py)는 KRX·NXT만 요청한다. 장 마감 후 자료이므로 장중 추정치를 만들지 않는다. 최신 날짜는 서버 조회일과 다를 수 있다. 단일 응답의 중복 날짜를 제거하며 같은 날 값이 충돌하면 502다. 표본 수가 모자라거나 빈 수량이 있는 기간은 null이다. 날짜가 통째로 누락되었는지는 이 응답만으로 알 수 없다.
- 업종 비교는 현재가 기준 종목 1개와 후보 1~4개만 조회한다. 시장은 동일하게 유지한다. 업종명과 조회일이 같고, 보고된 거래일도 일치하는 후보를 표시한다. 양쪽 모두 거래일이 없으면 거래일은 null이며 종목별 `fetchedAt`을 표시한다. 한투가 기준 업종을 주지 않으면 503이다. 전체 업종 종목 탐색이나 과거 업종 분류 조회는 포함하지 않는다.
- [국내휴장일조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/chk_holiday/chk_holiday.py)의 `opnd_yn`을 사용한다. 전체 응답 변환기는 한국 기준 같은 날짜에 성공한 KRX 공통 일정을 메모리에서 재사용한다. 날짜가 빠져 있으면 건너뛰어 다음 영업일을 단정하지 않는다. 개장일 여부와 거래 가능한 장 구간은 별개다. 한투 응답에는 개장 시각이 없어 검증한 날짜별 정규장 시작 시각을 `KrxCalendar`에 주입한 경우에만 시각을 표시한다. 기본값은 null이다. 주말·특별 개장일을 추정하지 않는다.
- [한투 VI 현황](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_vi_status/inquire_vi_status.py)의 종목과 영업일을 대조한다. [발동 상태 코드](https://docs.pyqqq.net/_modules/pyqqq/brokerage/kis/domestic_stock.html) Y와 해제 시각 없음은 발동, N과 해제 시각 있음은 해제로 표시한다. 빈 결과·상태 불명·코드와 해제 시각 불일치는 null로 표시한다. 현재가의 VI 적용 구분이나 VI 기준가로 발동을 추정하지 않는다. 주문 검사에는 별도의 실시간 상태 확인이 필요하다.
