# 국내 주식 시세 REST

모두 로그인 후 GET으로 호출한다. 종목코드는 숫자와 영문 대문자로 구성된 6자리이며 시장은 필수다. `KRX`는 J, `NXT`는 NX, `INTEGRATED`는 UN으로 요청한다. 시장 간 대체나 합산은 하지 않는다.

| 요청 예 | 성공 본문 `data`의 주요 필드 |
| --- | --- |
| `/api/stocks/005930/quotes?venue=KRX` | 원주가 기준 현재가 price, 시가 open, 당일 고가 high, 당일 저가 low, 누적 거래량 volume, tradingDay, basis, 52주 최고·최저가와 기록일 및 대비율 |
| `/api/stocks/005930/market-calendar?venue=KRX` | 개장일 여부 openDay, 다음 거래일 nextTradingDay, 확인된 다음 개장 시각 nextRegularOpenAt |
| `/api/stocks/005930/market-status?venue=NXT` | 장 구간 phase, 원본 operatingCode, 호가 접수 시각 quoteTime, tradingDay |
| `/api/stocks/005930/candles?venue=INTEGRATED&period=DAILY&basis=ADJUSTED&from=2021-12-25&to=2026-12-25` | period, basis, from, to, 거래일 오름차순 candles 배열. 각 봉은 tradingDay, open, high, low, close, volume을 담는다. |

달력은 거래소 단위로 응답한다. 종목별 응답에는 symbol, venue, fetchedAt이 들어간다. 가격은 원, 거래량은 주 단위다. fetchedAt은 서버가 조회를 마친 한국 시각이다. 체결 시각이나 데이터의 최신성을 보장하지 않는다. 현재가와 장 상태의 tradingDay는 한투가 stck_bsop_date를 제공할 때만 채운다. 날짜를 알 수 없는 호가 접수 시각은 날짜 없이 `09:00:01+09:00` 형식으로 전달한다.

## 52주 최고·최저가

기존 [주식현재가 시세](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_price/chk_inquire_price.py) 응답의 `output`에서 다음 값을 읽는다. 현재가 요청 한 번으로 조회하며, 별도 일봉 요청이나 비율 재계산은 하지 않는다.

| 항목 | 최고가 기준 필드 | 최저가 기준 필드 | 형식 |
| --- | --- | --- | --- |
| 52주 가격 | `week52High` | `week52Low` | 원 단위 정수 |
| 기록일 | `week52HighDate` | `week52LowDate` | `YYYY-MM-DD` |
| 해당 가격 대비 현재가 변동률 | `changeFrom52WeekHighPct` | `changeFrom52WeekLowPct` | 부호가 있는 백분율. `-51.05`는 최고가보다 51.05% 낮다는 뜻이다. |

각 필드가 없거나 비어 있으면 해당 값은 null이다. 가격 0과 기록일 `00000000`도 null로 처리한다. 변동률 0%는 그대로 전달한다.

## 기간과 데이터 없음

- 일봉 DAILY는 최대 5년, 주봉 WEEKLY와 월봉 MONTHLY는 최대 10년이다. from과 to를 모두 포함한다. 1900년 이전, 역순, 한국 기준 미래 날짜는 거절한다. ADJUSTED는 수정주가(0), ORIGINAL은 원주가(1)다.
- [국내주식기간별시세](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_daily_itemchartprice/inquire_daily_itemchartprice.py)의 100건 제한에 맞춰 일봉은 달력 기준 100일씩 순차 요청한다. 예시의 5년은 19회다. 주봉은 한투 W 응답을 사용하고 중간 페이지는 100번째 주 일요일에 닫는다. 한투가 붙인 영업일이 페이지 범위에 있는 봉만 반환한다. 월봉은 한투 M을 사용하고 중간 페이지는 100번째 달의 마지막 날에 닫는다. 진행 중인 기간의 값은 바뀔 수 있다.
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

1. 로컬과 [운영 프로필](production-runtime.md)에서 [SessionQuoteProvider](../src/main/java/com/stock/api/auth/SessionQuoteProvider.java)가 매 요청마다 로그인 세션과 동의를 검사한다. 개인 실계좌 연결은 필요하지 않다. 요청의 사용자 ID나 계좌 ID는 사용하지 않는다.
2. [MarketQuoteSource](../src/main/java/com/stock/api/market/quote/MarketQuoteSource.java)는 서버 설정으로 선택한다. [키움 연결 규약](production-runtime.md#windows-수집기-연결-계약)은 KRX만 허용하며 수신이 불가능하면 실시간 시세는 503으로 응답한다. 저장된 과거 봉은 연결 없이도 조회할 수 있다. 한투 모드에서는 [KisQuoteSource](../src/main/java/com/stock/api/market/quote/KisQuoteSource.java)가 기존 시세 변환기를 인증된 읽기 경로에 연결한다. 서버의 Endpoint 열거형이 URL과 거래 ID를 결정한다. [서버 시세 설정](market-websocket.md#live-서버-연결-조건)이 없으면 503을 반환한다. 시세 토큰은 개인 거래 토큰과 분리하고 기존 REST 호출 한도 제어기는 유지한다.
3. 한투 모드에서는 거래소 달력만 서버에서 한국 날짜별로 재사용한다. 로그인과 동의는 캐시를 읽기 전에도 확인한다. 장 상태와 현재가는 매번 새로 조회한다. 주문 시 검사 항목과 시간표 설정은 [실전 주문 전 검증](live-order-guard.md)을 따른다.

[공통 오류 형식](runtime.md#mvc-오류-응답)을 따른다. 입력 오류는 400, 로그인·동의 누락은 각각 401·403이다. 제공 빈이 없거나 지원하지 않는 조회는 503이다. 단건 데이터가 없으면 404다. 한투 전송·응답 변환 실패는 502로 처리한다. 한투 원문과 예외 메시지는 반환하지 않는다.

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

아래 조회도 서버 측 인증과 회원 동의 검사 후에만 실행한다. 현재가만 제공하는 인증 어댑터에서는 503을 반환한다. 전체 응답을 받는 경우에도 별도 한투 HTTP 전송 경로를 만들지 않는다. 신규 조회는 인증 제공자와 호출 한도 제어기를 연결한 뒤에 실사용할 수 있다. 아래 시험은 모의 응답 기준이다.

| GET 경로 예시 | 결과 |
| --- | --- |
| `/api/stocks/005930/investor-flow?venue=KRX` | `asOf`까지의 최근 1·5·20개 관측 거래일을 각각 `oneDay`, `fiveDays`, `twentyDays`로 전달한다. 각 기간의 `individual`, `foreign`, `institutional`은 개인·외국인·기관의 순매수 수량(주)이다. |
| `/api/stocks/005930/industry-comparison?venue=KRX&peers=000660,035420` | 기준 종목과 지정한 후보 중 업종명이 같은 종목의 부호 있는 변동률을 반환한다. 기준 종목이 첫 행이다. |
| `/api/stocks/005930/market-calendar?venue=KRX` | 한국 기준 오늘 날짜 `date`, 개장일 여부 `openDay`, 오늘 이후 첫 거래일 `nextTradingDay`, 확인 가능한 다음 정규장 개장 시각 `nextRegularOpenAt`을 전달한다. |
| `/api/stocks/005930/vi-status?venue=KRX` | 당일 해당 종목의 가장 최근 VI 이벤트에서 발동 상태 `active`, 발동 시각 `triggeredAt`, 해제 시각 `releasedAt`을 전달한다. |

- [한투 주식현재가 투자자](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_investor/inquire_investor.py)는 KRX·NXT만 요청한다. 장 마감 후 자료이므로 장중 추정치를 만들지 않는다. 최신 날짜는 서버 조회일과 다를 수 있다. 단일 응답의 중복 날짜를 제거하며 같은 날 값이 충돌하면 502다. 표본 수가 모자라거나 빈 수량이 있는 기간은 null이다. 날짜가 통째로 누락되었는지는 이 응답만으로 알 수 없다.
- 업종 비교는 현재가 기준 종목 1개와 후보 1~4개만 조회한다. 시장은 동일하게 유지한다. 업종명과 조회일이 같고, 보고된 거래일도 일치하는 후보를 표시한다. 양쪽 모두 거래일이 없으면 거래일은 null이며 종목별 `fetchedAt`을 표시한다. 한투가 기준 업종을 주지 않으면 503이다. 전체 업종 종목 탐색이나 과거 업종 분류 조회는 포함하지 않는다.
- [국내휴장일조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/chk_holiday/chk_holiday.py)의 `opnd_yn`을 사용한다. 전체 응답 변환기는 한국 기준 같은 날짜에 성공한 KRX 공통 일정을 메모리에서 재사용한다. 날짜가 빠져 있으면 건너뛰어 다음 영업일을 단정하지 않는다. 개장일 여부와 거래 가능한 장 구간은 별개다. 한투 응답에는 개장 시각이 없어 검증한 날짜별 정규장 시작 시각을 `KrxCalendar`에 주입한 경우에만 시각을 표시한다. 기본값은 null이다. 주말·특별 개장일을 추정하지 않는다.
- [한투 VI 현황](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_vi_status/inquire_vi_status.py)의 종목과 영업일을 대조한다. [발동 상태 코드](https://docs.pyqqq.net/_modules/pyqqq/brokerage/kis/domestic_stock.html) Y와 해제 시각 없음은 발동, N과 해제 시각 있음은 해제로 표시한다. 빈 결과·상태 불명·코드와 해제 시각 불일치는 null로 표시한다. 현재가의 VI 적용 구분이나 VI 기준가로 발동을 추정하지 않는다. [한투 응답 예제](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_vi_status/chk_inquire_vi_status.py)는 발동·해제 이력의 필드를 설명하지만 빈 배열이 현재 미발동을 보장한다고 명시하지 않는다. `rt_cd=0`과 `output=[]`이면 조회된 이력이 없다는 뜻으로만 해석한다. 빈 객체가 섞인 배열이나 미완료 페이지는 정상 이력으로 사용하지 않는다.
- [실전 시장가 주문](live-order-preview.md#프론트-연동-시-시장가-제한)은 당일 명시적인 해제 기록이 필요하다. 이력이 없는 종목까지 허용하려면 현재 상태를 확인할 별도 근거가 필요하다. 12월 28일 녹화본의 전체 시장 조회 1,457건 중 빈 배열 195건은 모두 09시 이전이었다. 종목별 장중 미발동 응답의 의미는 이 표본으로 확인할 수 없다.

## 키움 KRX 과거 차트

`GET /api/stocks/010140/candles?venue=KRX&period=MONTHLY&basis=ORIGINAL&from=2026-01-01&to=2026-12-30`

- 활성화된 키움 수신기에서 기존 회원·동의 검사를 거쳐 조회한다. 수신기 연결이 끊겨도 저장 자료를 읽는다. 현재가, 호가, 주문에는 과거 봉을 사용하지 않는다.
- `ORIGINAL`은 같은 수집기의 저장 분봉을 일별로 집계한다. 수집이 불완전할 수 있어 분봉으로 만든 날짜는 응답의 `provisionalDays`에 표시한다. 별도 일봉 자료가 있으면 해당 날짜를 교체하고 잠정 목록에서 뺀다.
- `ADJUSTED`는 별도 수정주가 일봉만 사용한다. 파일이 없으면 503이다. 두 기준 모두 조회 범위에 데이터가 없으면 빈 배열이다. 주·월 단위는 요청 기간 안의 거래일만 모으며 주는 월요일부터 시작한다. 각 봉의 날짜는 포함된 마지막 거래일이다.
- 관리자가 검증한 일봉을 `--market.collector.history-directory=/mnt/history`로 연결한다. 실전 경로는 `live/010140.ORIGINAL.csv` · `live/010140.ADJUSTED.csv`, 모의 경로는 `mock/` 아래다. 파일마다 한 종목과 한 기준만 넣는다. UTF-8, 4MB 이내, 금액은 원 단위 양의 정수, 거래량은 0 이상의 주 단위 정수다. 교체는 임시 파일 작성 후 원자적으로 수행한다. 날짜 중복, 종목·기준 불일치, 잘못된 가격 범위는 502다.

```csv
symbol,basis,tradingDay,open,high,low,close,volume
010140,ORIGINAL,2026-12-30,10000,10100,9900,10050,500
```

위 값은 형식 예시다.

## 키움 실전 위험 정보

`GET /api/stocks/010140/vi-status?venue=KRX`에서 `active`는 관측한 VI 발동 여부다. `risk.observedAt`은 종목별 확인 시각이고 `risk.halted`는 거래정지 여부다. 수집기가 제공하지 않는 발동·해제 시각은 null이다. 모의 수신기와 연결 단절 시에는 위험 상태를 제공하지 않는다.

| risk.reason 또는 주문 차단 reason | 의미 |
| --- | --- |
| RISK_UNCONFIRMED | 종목별 검증 목록에서 빠졌거나 더 오래된 상태가 거부됨 |
| RISK_STALE | 확인 시각이 유효 범위 밖이거나 현재 장 운영 신호 이전임 |
| TRADING_HALTED | 거래정지 확인 |
| VI_ACTIVE | VI 발동 확인 |

미확인·만료 시 `active`와 `risk.halted`는 null이다. 수집기에서 누락한 원인은 추측하지 않는다. 명시적인 정상 관측만 사용하고 주문 직전에는 주문용 유효 시간도 적용한다. 진단 결과가 정상이어도 계좌 권한·차트·양방향 호가·한도 등 나머지 검증은 그대로 적용한다. 취소는 기존 장 상태 검증을 따른다.

## AI 응답용 시세

로그인 및 필수 동의를 확인한 Spring 요청에서 `MarketContextService.read(symbol, venue, date, basis)`를 호출한다. 브라우저는 같은 서비스의 아래 조회 경로를 사용할 수 있다. 종목 후보가 여러 개면 먼저 사용자에게 종목을 확인한다.

| GET 요청 | 용도 |
| --- | --- |
| `/api/stocks/010140/market-context` | 현재가. 기본값 KRX, ORIGINAL |
| `/api/stocks/010140/market-context?venue=KRX&date=2026-12-29&basis=ADJUSTED` | 지정한 과거 거래일의 수정 종가 |

`date`는 한국 기준 오늘 이전만 허용한다. 현재가에 ADJUSTED를 요청하면 400이다. 해당 일봉이 없어도 날짜·거래소·가격 기준을 바꾸지 않는다. 응답 예시는 합성 값이다.

```json
{"data":{"symbol":"010140","venue":"KRX","kind":"CURRENT","basis":"ORIGINAL","currency":"KRW","tradingDay":"2026-12-30","asOf":"2026-12-30T10:00:03+09:00","fetchedAt":"2026-12-30T10:00:02+09:00","status":"AVAILABLE","price":15890,"changePercent":-0.69,"volume":42}}
```

`asOf`는 Spring의 판단 시각이다. `fetchedAt`은 키움 실시간 수신 또는 제공자 조회 시각이다. 한투 REST 조회 시각으로 최종 체결 시각을 알 수 없다. `kind=CLOSE`이면 거래일 종가와 거래량을 사용하며 등락률은 비워 둔다.

| status | 응답 처리 |
| --- | --- |
| AVAILABLE | 가격과 거래일·시장·기준을 함께 표시한다. |
| STALE / UNDATED | 현재가가 오늘 자료가 아니거나 조회·수신 후 10초 이상 지났거나 거래일이 빠졌다. |
| PROVISIONAL | 분봉 집계만 있어 확정 종가를 제공할 수 없다. |
| NO_DATA / UNAVAILABLE | 조회 결과가 없거나 제공자에 연결할 수 없다. 휴장으로 단정하지 않는다. |
| INVALID | 요청한 종목·거래소·기준·날짜가 다르거나 유효하지 않은 값이다. |

가격은 AVAILABLE에서만 제공한다. 그 외에는 가격을 추정하거나 0원으로 표시하지 않는다. 응답은 주문 가능 여부나 주문 가격을 결정하지 않는다. AI의 기존 `/agent/requests` 요청에는 임의 필드를 추가하지 않는다. 이 계약은 Spring의 읽기 경로까지 제공하며 모델 호출부에서 사용할 입력 형식은 별도 합의가 필요하다. 계좌·키·세션 쿠키를 AI로 전달하지 않는다.
