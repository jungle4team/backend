# 브리핑 뉴스·공시 조회

`local` 또는 `google` 프로필에서 기존 로그인 세션과 필수 동의로 조회한다. `demo`에는 없다. 요청·응답 필드는 Swagger에서 확인한다.

| 요청 | 결과 |
| --- | --- |
| `GET /api/briefing/news` | `items`, `stocks`, `sectors`, `total`, `nextCursor` |
| `GET /api/briefing/news/{id}?version=` | `item` |

두 응답 모두 `data`에 `asOf`(응답 시각, 한국 시간)와 `warnings`(지금은 빈 배열)를 넣는다.

## 목록 조건

| 파라미터 | 규칙 |
| --- | --- |
| `kind` | `전체`(기본), `기사`, `공시` |
| `from`, `to` | 발표일. 양끝 포함, 한쪽만 보내도 된다 |
| `sort` | `desc`(기본), `asc` |
| `limit` | 기본 15, 1~50 |
| `cursor` | 앞 응답의 `nextCursor`. 같은 `kind`·`from`·`to`·`sort`로 보내지 않으면 400 |

- 단어 검색(`q`)은 제공하지 않는다. 보내도 무시한다.
- 발표 날짜, 시각, `id` 순으로 정렬한다. 시각이 없는 문서는 두 방향 모두 같은 날짜의 끝에 둔다.
- `total`은 요청 시점의 전체 일치 건수다. 목록과 같은 시점의 자료에서 센다. 첫 페이지 시점을 고정하지 않으므로 그 사이 새 문서가 들어오면 늘 수 있다. 앞 페이지 범위에 들어온 새 문서는 처음부터 다시 조회해야 보인다.
- `scope`, `sector`, `accountId`는 [backend#61](https://github.com/jungle4team/backend/issues/61) 전까지 무시한다. `sectors`도 그때까지 빈 배열이다.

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
