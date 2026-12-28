# 국내 종목 검색과 마스터 갱신

## 검색 API

`GET /api/stocks`는 로그인이나 계좌 연결 없이 PostgreSQL의 활성 종목을 조회한다. 종목 검색 요청으로 한투에 접속하지 않는다. 검색 결과에 포함된 종목의 실제 거래 가능 여부는 시세·계좌 API에서 별도로 확인한다.

| 파라미터 | 규칙 |
| --- | --- |
| `query` | 종목명 또는 코드 일부 1~100자. 공백과 영문 대소문자를 무시한다. 앞자리 0은 보존한다. |
| `market` | 상장시장 `KOSPI`, `KOSDAQ` |
| `stockType` | `COMMON` 보통주, `PREFERRED` 우선주, `ETF`, `REIT` 리츠, `OTHER` 기타 |
| `sectorCode` | 팀 섹터 코드. 대문자와 밑줄 1~64자. 예시 `SEMICONDUCTOR` |
| `limit` | 1~100건. 기본값 20 |
| `offset` | 건너뛸 결과 수. 0 이상, 기본값 0 |

검색어 또는 필터 한 개 이상을 지정한다. 조건을 여러 개 넣으면 모두 일치해야 한다. 정확히 일치하는 종목, 앞부분 일치, 부분 일치 순으로 정렬하고 같은 순위에서는 코드와 상장시장으로 정렬한다. %와 _는 일반 문자로 검색한다.

| 사용 목적 | 요청 예시 |
| --- | --- |
| 이름으로 검색 | `GET /api/stocks?query=삼성전자` |
| 영문 혼합 코드 | `GET /api/stocks?query=0001a0` |
| ETF 두 번째 20건 | `GET /api/stocks?stockType=ETF&limit=20&offset=20` |
| 코스피 반도체 우선주 | `GET /api/stocks?market=KOSPI&stockType=PREFERRED&sectorCode=SEMICONDUCTOR` |

`GET /api/stocks?query=005935` 응답 예시다. `id`는 DB가 생성한 내부 식별자다.

```json
{
  "data": [{
    "id": 352,
    "symbol": "005935",
    "name": "삼성전자우",
    "market": "KOSPI",
    "stockType": "PREFERRED",
    "currency": "KRW",
    "etf": null,
    "sector": {
      "code": "SEMICONDUCTOR",
      "name": "반도체",
      "sourceSymbol": "005930",
      "basis": "KRX",
      "needsReview": false,
      "asOf": "2026-12-21"
    }
  }]
}
```

검색 결과가 없으면 200과 `{"data":[]}`를 반환한다. 잘못된 조건은 400 `BAD_REQUEST`, 첫 마스터 적재 전에는 503 `SERVICE_UNAVAILABLE`이다. [공통 오류 형식](runtime.md#mvc-오류-응답)을 사용한다.

## 데이터 출처와 분류

- 한투의 [코스피 공식 예제](https://github.com/koreainvestment/open-trading-api/blob/main/stocks_info/kis_kospi_code_mst.py)와 [코스닥 공식 예제](https://github.com/koreainvestment/open-trading-api/blob/main/stocks_info/kis_kosdaq_code_mst.py)에 나온 공개 ZIP을 다운로드한다. TLS 검증을 유지하고 리다이렉트를 허용하지 않는다. 계좌 인증 정보는 사용하지 않는다.
- ZIP 내부 `kospi_code.mst`와 `kosdaq_code.mst`를 메모리에서 읽는다. 한 행은 단축 코드 9바이트, 표준 코드 12바이트, 한글명 40바이트와 시장별 고정 폭 필드로 구성된다. 한글명은 MS949로 해석한다. 줄바꿈을 제외한 행 길이는 코스피 288, 코스닥 282바이트다.
- 그룹 ST에서 우선주 구분값 0은 보통주, 1·2·9는 우선주다. EF는 ETF, RT는 리츠, IF·DR·FS는 기타로 분류한다. 두 시장의 이 그룹만 수집한다. ETN, 신주인수권, 코넥스는 범위 밖이다.
- [섹터 매핑](../src/main/resources/stock-sectors.tsv)은 팀 `docs/03-포트폴리오/stock_sector_map.csv`에서 2026-12-21 기준 2,574종목의 코드·섹터·분류 근거·검토 여부·기준일을 추출한 자료다. 섹터는 28개다. 종목명은 최신 한투 파일을 우선한다. 섹터 자료를 갱신하려면 동일한 열 순서로 TSV를 교체하고 재빌드한다. 다음 동기화 때 반영된다.
- 직접 매핑이 없는 우선주는 같은 시장에 앞 5자리가 같고 끝이 0인 보통주가 있으며, 두 표준 코드 모두 `KR7`과 해당 5자리로 시작할 때만 보통주 분류를 가져온다. `sourceSymbol`은 실제 분류에 사용한 코드다. 이 방식은 발행사 추정 규칙이다. `basis`, `needsReview`, `asOf`에는 팀 자료의 분류 근거, 검토 표시, 기준일을 보존한다.
- 일반 종목과 ETF는 각각 별도의 TSV를 사용한다. 단일 섹터가 없는 종목은 `sector`가 `null`이며 섹터 필터에서 제외된다.

## ETF 분류표

[etf-sectors.tsv](../src/main/resources/etf-sectors.tsv)는 2026-12-26 코스피·12-25 코스닥 한투 공개 마스터에서 추출한 국내 상장 ETF 1,207개를 담는다. 12월 27일 [ETF/ETN 조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/etfetn/inquire_price/inquire_price.py)로 수집한 대표 지수명과 추적 배수를 원본으로 보존했다. 종목명과 지수명으로 추정한 자산 유형·지역·전략·섹터는 팀 분류다. 이 표는 투자 구성 종목의 비중이나 주문 허용 여부를 나타내지 않는다.

서버는 기동 시 TSV의 중복과 형식을 검사한다. 마스터 적재 트랜잭션에서 종목 코드·ISIN·종목명이 모두 일치한 활성 ETF에만 분류를 연결한다. 당일 마스터가 이미 최신이어도 기동 시 변경된 표를 반영한다. `STOCK_MASTER_ENABLED=false`는 DB 반영과 예약 갱신을 끈다. 종목 검색과 동기화에 개인 한투 인증은 필요 없다.

### 2026-12-27 분류 결과

| 구분 | 분류표에 수록된 상품 수 |
| --- | --- |
| 자산 유형 | 주식 882, 채권 147, 혼합 89, 단기금리·머니마켓 35, 원자재 28, 리츠·부동산 14, 통화 12 |
| 대표 전략 | 일반 711, 액티브 325, 커버드콜 69, 레버리지 62, 인버스 30, 인버스 레버리지 10 |
| 섹터 연결 | 22개 섹터에 227개 연결, 단일 섹터를 지정하지 않은 상품 927개, 검토 필요 53개 |

세 행은 같은 1,207개를 서로 다른 기준으로 집계했다. 신규 상장이나 이름 변경을 반영한 현재 DB의 수치는 달라질 수 있다.

### 응답 해석

`sector`가 비어 있어도 분류가 끝난 상품이 있다. 검토 목록은 `etf.needsReview`로 판단한다. `stockType=ETF`만 지정하면 섹터가 없는 ETF도 검색되며 `sectorCode`를 함께 지정하면 해당 섹터에 연결된 상품만 남는다.

| 종목 | 섹터 | 검토 필요 | 해석 |
| --- | --- | --- | --- |
| 091160 KODEX 반도체 | SEMICONDUCTOR | 아니요 | 단일 산업 |
| 069500 KODEX 200 | 없음 | 아니요 | 여러 산업을 포함한 시장 지수 |
| 252670 KODEX 200선물인버스2X | 없음 | 아니요 | 추적 배수 −2, INVERSE_LEVERAGED |
| 0007G0 PLUS 글로벌원자력밸류체인 | 없음 | 예 | 지수와 상품명에 기반한 분류를 추가 검토 |

### 분류표와 API 필드

| 열 | 의미 |
|---|---|
| stock_code, isin, listing_name | 한투 마스터의 종목 코드, 표준 코드, 종목명. 선행 0 보존 |
| index_name, multiplier | 한투 `etf_rprs_bstp_kor_isnm`, `etf_trc_ert_mltp` |
| asset_type | EQUITY 주식, BOND 채권, CASH 단기금리·머니마켓, REIT 리츠·부동산, COMMODITY 원자재, CURRENCY 통화, MIXED 혼합 |
| region | 주요 투자 대상 국가 코드, EU·ASIA·LATAM, 선진국 DEVELOPED, 신흥국 EMERGING, 전 세계 GLOBAL, 복수 지역 MULTI |
| strategy | 추적 배수에 따른 LEVERAGED·INVERSE·INVERSE_LEVERAGED를 우선하고, 1배는 COVERED_CALL·ACTIVE·STANDARD 순서로 대표 전략 하나를 표시 |
| sector_code | 단일 산업이 뚜렷한 주식형만 기존 팀 코드 사용. 광범위한 지수·복수 산업·검토 대상은 빈칸 |
| basis, needs_review, as_of | KIS_INDEX_NAME은 지수·상품명 기반 추정. 검토 필요 Y 또는 N, 자료 기준일 YYYY-MM-DD |

예를 들어 `GET /api/stocks?stockType=ETF&sectorCode=BATTERY&query=305720`에서 KODEX 2차전지산업의 `sector.code`는 BATTERY다. 이 종목의 `etf` 응답은 다음과 같다.

```json
{"indexName":"FnGuide 2차전지 산업 지수","multiplier":1.00,"assetType":"EQUITY","region":"KR","strategy":"STANDARD","basis":"KIS_INDEX_NAME","needsReview":false,"asOf":"2026-12-27"}
```

신규 상장·이름 변경·코드 재사용으로 활성 ETF에 일치하는 행이 없으면 `basis=UNMAPPED`, `needsReview=true`로 표시한다. 분류값은 UNKNOWN, 지수명·배수·기준일·섹터는 null이다. 같은 코드가 보통주 등 다른 유형으로 재사용되면 동기화할 때 이전 ETF 프로필을 삭제한다. 동일 이름과 코드로 기초지수가 변경된 경우에는 별도로 표를 갱신해야 한다. 새 자료를 검토한 뒤 해당 TSV 행을 수정해 재빌드한다.

일반 종목의 `etf`는 `null`이다. ETF도 최초 프로필 동기화 전에는 `etf`가 `null`일 수 있다. 주기적으로 내려받는 종목 마스터에는 TSV의 추정 분류가 포함되지 않는다. 기준일을 갱신할 때는 지수명·배수를 다시 확인하고, 분류와 검토 표시를 수정한 뒤 테스트와 재배포를 진행한다.

## 최초 실행과 자동 갱신

1. [로컬 실행 절차](../README.md#개발-환경)에 따라 PostgreSQL과 백엔드를 켠다. Flyway가 [종목 V3](../src/main/resources/db/migration/V3__create_stock_catalog.sql)부터 [ETF V9](../src/main/resources/db/migration/V9__create_etf_profiles.sql)까지 순서대로 적용한 뒤 앱이 공개 마스터 두 개를 읽는다.
2. 백엔드가 실행 중이면 매일 한국 시간 07:00에 갱신한다. 완료하지 못한 경우 07:30, 08:00, 08:30에 다시 시도한다. 앱 시작 시에도 마지막 07:00 이후 성공 기록이 없거나 활성 목록이 비었으면 즉시 시도한다. 해당 주기에 성공하면 남은 실행을 건너뛴다.
3. 두 시장을 검증한 후 한 트랜잭션에서 섹터와 종목을 갱신한다. 사라진 종목은 비활성화하고 같은 시장·코드가 돌아오면 같은 ID로 다시 활성화한다. `updated_at`은 실제 변경 시각이고, `stock_master_syncs.source_date`는 ZIP 내부 파일의 날짜다. 두 시장 파일의 날짜는 서로 다를 수 있다.
4. 다운로드 실패, 비정상 ZIP·행 길이·중복, 기존보다 오래된 파일, 기존 활성 종목의 대량 누락 시 기존 목록과 마지막 성공 시각을 유지한다. 최초 적재에 실패했으면 공개 다운로드 서버 접속과 로그를 확인한 뒤 앱을 재시작할 수 있다.

부분 파일을 걸러내기 위해 코스피 보통주 500·ETF 500·우선주 50개, 코스닥 보통주 1,000개를 최소 기준으로 정했다. 기존 활성 종목이 100개 이상인 시장은 기존 코드의 10% 초과 누락도 거부한다. 이 값은 서버의 안전 기준이며 마스터 형식 변경 시 함께 재검토한다.

`STOCK_MASTER_ENABLED=false`로 시작 시 적재와 예약 갱신을 함께 끌 수 있다. `STOCK_MASTER_CRON`은 실행 확인 시각을 바꾼다. 기본값은 `0 0,30 7,8 * * *`이고 성공 여부의 기준 시각은 07:00 KST로 고정된다. 테스트 환경에서는 자동 다운로드가 꺼진다.

## 검증

`./gradlew build`는 로컬 PostgreSQL과 테스트용 ZIP으로 파싱, 검증 실패, 재시도, 섹터 연결, 검색·페이징, 비활성화와 재활성화를 확인한다. 실제 적재 현황은 다음 쿼리로 확인한다.

```sql
SELECT market, source_date, synced_at FROM stock_master_syncs ORDER BY market;
SELECT s.market, s.stock_type, count(*) AS active_count,
       count(coalesce(s.sector_id, e.sector_id)) AS with_sector,
       count(*) FILTER (WHERE e.needs_review) AS review
FROM stocks s LEFT JOIN etf_profiles e ON e.stock_id = s.id AND s.stock_type = 'ETF'
WHERE s.is_active GROUP BY s.market, s.stock_type ORDER BY s.market, s.stock_type;
```
