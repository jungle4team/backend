# 브리핑 뉴스·공시 조회

`local` 또는 `google` 프로필에서 기존 로그인 세션과 필수 동의로 조회한다. `demo`에는 없다. 요청·응답 필드는 Swagger에서 확인한다.

| 요청 | 결과 |
| --- | --- |
| `GET /api/briefing/news` | `items`, `stocks`, `sectors`, `total`, `nextCursor` |
| `GET /api/briefing/news/{id}?version=` | `item` |

두 응답 모두 `data`에 `asOf`(응답 시각, 한국 시간)와 `warnings`를 넣는다. 상세의 `warnings`는 빈 배열이다.

## 목록 조건

| 파라미터 | 규칙 |
| --- | --- |
| `kind` | `전체`(기본), `기사`, `공시` |
| `from`, `to` | 발표일. 양끝 포함, 한쪽만 보내도 된다 |
| `scope` | `전체`(기본), `보유`, `관심` |
| `accountId` | `scope=보유`면 필수. 본인의 연결된 계좌. 다른 `scope`에서는 거르는 데 쓰지 않는다 |
| `sector` | `sectors`의 업종 이름. 비우면 업종 전체 |
| `sort` | `desc`(기본), `asc` |
| `limit` | 기본 15, 1~50 |
| `cursor` | 앞 응답의 `nextCursor`. 같은 `kind`·`from`·`to`·`sort`·`scope`·`accountId`·`sector`로 보내지 않으면 400 |

- 단어 검색(`q`)은 제공하지 않는다. 보내도 무시한다.
- 발표 날짜, 시각, `id` 순으로 정렬한다. 시각이 없는 문서는 두 방향 모두 같은 날짜의 끝에 둔다.
- `total`은 요청 시점의 전체 일치 건수다. 목록과 같은 시점의 자료에서 센다. 첫 페이지 시점을 고정하지 않으므로 그 사이 새 문서가 들어오면 늘 수 있다. 앞 페이지 범위에 들어온 새 문서는 처음부터 다시 조회해야 보인다.

## 종목·업종 조건

백엔드 표에서 종목코드를 먼저 구하고, View의 `symbols`와 겹치는 행을 읽는다. 여러 종목에 걸린 문서는 한 번만 나온다. `scope`와 `sector`를 함께 보내면 각각 하나 이상의 종목이 맞아야 한다(같은 종목일 필요는 없다).

- `보유`: 계좌가 본인의 연결된 실전계좌인지 확인한 뒤 한투 잔고를 조회한다. 목록 요청마다(다음 페이지 포함) 잔고를 다시 조회한다.
- `관심`: `watchlists`의 종목. 상장폐지된 종목의 코드도 포함한다.
- `sector`: 활성 종목 하나를 가리키는 코드만 업종에 속한다. `stocks[].sector`와 같은 기준이다.
- `sectors`: 소식이 있는 업종 이름을 가나다순으로 담는다. 목록 조건과 무관하게 View 전체 문서의 종목에서 모은다.

| 상황 | 응답 |
| --- | --- |
| 보유 종목 없음 | 200, 빈 목록, `warnings`에 `EMPTY_HOLDINGS` |
| 관심종목 없음 | 200, 빈 목록, `warnings`에 `EMPTY_WATCHLIST` |
| 본인의 연결된 계좌가 아님 | 404 |
| 잔고·관심종목 조회 실패(한투 인증 실패 포함) | 503 |
| 종목·업종 조회 실패 | 503 |
| `scope=보유`인데 `accountId` 없음 | 400 |

어느 경우에도 전체 목록으로 넓히지 않는다. 계좌 조회는 `local` 프로필에만 있으므로([계좌 문서](accounts.md)) 그 밖의 프로필에서 `scope=보유`는 503이다.

### 조회 속도

업종만 고르면 `EXISTS (unnest(symbols) … = ANY)`, 그 밖에는 `symbols && …`로 비교한다. 한 업종은 수백 종목이라 `&&`는 문서마다 모든 조합을 비교해 느리다. 보유·관심을 함께 고르면 그 조건이 문서를 먼저 줄이므로 `&&`를 쓴다. 반대로 `= ANY` 형태는 색인을 쓰지 못한다. `= ANY`는 PostgreSQL이 값을 보고 계획을 세워야 빠르므로, 업종 조건이 있는 조회 트랜잭션은 `SET LOCAL plan_cache_mode = force_custom_plan`을 먼저 실행한다. AI가 `symbols`를 저장한 컬럼에 GIN 색인을 두면 업종 조건도 `&&`로 바꾸는 편이 빠르므로 다시 잰다.

AI View를 요청마다 계산하는 형태(최신 버전 고르기, 종목 모으기)로 만들면 조건이 없어도 느려진다. 목록 한 번에 View를 세 번 읽는다(목록, 총 건수, `sectors`).

## 응답에서 아직 비어 있는 값

- 상세의 `access`는 본문 제공 범위를 정하기 전까지 `LINK_ONLY`이고 `text`는 null이다.
- `stocks`의 `changePct`, `quoteAt`은 시세를 연결하지 않아 null이다. `stocks`에는 활성 종목 하나를 가리키는 코드만 담고, `items[].symbols`는 View의 값을 그대로 둔다.
- `updatedAt`은 null이다.

## AI View

Spring은 AI 서버가 소유한 `ai.briefing_documents_v1`만 읽는다([ai#64](https://github.com/jungle4team/ai/issues/64)). 수집기 DB와 AI 내부 표는 읽지 않고, Flyway로 `ai` 스키마를 만들지 않으며, 백엔드 표와 JOIN하지 않는다. 조회 SQL은 `briefing/BriefingDocuments`에만 둔다.

| 컬럼 | 타입 | null | 응답 |
| --- | --- | --- | --- |
| `source` | text (`PUBLISHER`·`NAVER`·`DART`) | 아니오 | `id`의 앞부분 |
| `document_id` | text | 아니오 | `id`의 뒷부분 |
| `document_version` | integer | 아니오 | `version` |
| `document_type` | text (`NEWS`·`DISCLOSURE`) | 아니오 | `kind` |
| `publisher` | text | 아니오 | `source` |
| `title` | text | 아니오 | `title` |
| `original_url` | text | 예 | `url` (http·https만) |
| `published_date` | date | 아니오 | `date` |
| `published_at` | timestamptz | 공시는 null | `time` |
| `body_text` | text | 아니오 | 지금은 읽지 않는다. 본문 제공 범위를 정하면 `text`에 사용 |
| `original_filing_id` | text | 예 | `originalId` (`DART:` 접두) |
| `symbols` | text[] | 아니오(없으면 빈 배열). 원소에도 NULL을 넣지 않는다 | `symbols` (NULL 원소는 뺀다) |

`normalized_id`는 아직 읽지 않는다. 문서(`source`, `document_id`)마다 최신 버전 한 행이므로 지난 `version`의 상세는 404다. View가 없거나 백엔드 계정에 조회 권한이 없으면 두 API는 503이다.
