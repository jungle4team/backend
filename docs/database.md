# 데이터베이스 설계와 ERD

## 스키마 적용 범위

| 구분 | SQL에 정의된 범위 | 확인 기준 |
| --- | --- | --- |
| `develop` 기준점 [4281130](https://github.com/jungle4team/backend/commit/428113013210813448838af44acd3c925e19c35e) | Flyway V1~V2에 회원·계좌·인증 정보 3개 테이블 | [마이그레이션 디렉터리](../src/main/resources/db/migration) |
| 같은 기준점의 별도 SQL | 분봉 1개, 가상 주문·체결·이벤트 3개 테이블 | [분봉 SQL](https://github.com/jungle4team/backend/blob/428113013210813448838af44acd3c925e19c35e/src/main/resources/db/candle/minute_candles.sql)과 [가상 주문 SQL](https://github.com/jungle4team/backend/blob/428113013210813448838af44acd3c925e19c35e/src/main/resources/db/order/virtual_orders.sql)은 V1~V2 실행 범위 밖에 있다. |
| 별도 PostgreSQL 통합 검증본 | 기본 스키마 V1~V12에 19개 테이블, 외래키 18개 | 아래 통합 ERD에는 미병합 변경이 포함된다. 가상 주문 세 테이블은 녹화용 스키마로 분리한다. |

특정 DB에 적용된 버전은 해당 DB의 `flyway_schema_history`에서 확인한다. 앞의 두 물리 ERD에서 연결선은 SQL 외래키를 나타낸다. [팀 논리 설계](#팀-논리-설계와-구현-후보)에는 구현 후보와 업무상 연결도 포함된다.

## 회원·계좌와 별도 SQL의 물리 ERD

```mermaid
erDiagram
    users ||--o{ broker_accounts : owns
    broker_accounts ||--o| broker_account_credentials : authenticates
    users {
        bigint id PK
        varchar provider
        varchar provider_user_id
    }
    broker_accounts {
        bigint id PK
        bigint user_id FK
        uuid account_ref
        timestamptz disconnected_at
    }
    broker_account_credentials {
        bigint broker_account_id PK,FK
        bytea account_fingerprint UK
    }
    minute_candles {
        varchar symbol PK
        varchar venue PK
        date trading_day PK
        time minute_start PK
        varchar state
    }
    virtual_orders ||--o{ virtual_executions : fills
    virtual_orders ||--o{ virtual_order_events : records
    virtual_orders {
        uuid id PK
        bigint user_id
        uuid account_id
        uuid client_order_id
        varchar symbol
        varchar state
    }
    virtual_executions {
        uuid order_id PK,FK
        text execution_id PK
        bigint price
        bigint quantity
    }
    virtual_order_events {
        bigint id PK
        uuid order_id FK
        varchar event_type
    }
```

- 분봉은 종목·거래 시장(`KRX`, `NXT`, `INTEGRATED`)·거래일·분 시작 시각으로 구분한다. 같은 분의 진행 중 봉과 확정 봉은 동일한 키를 사용한다.
- 가상 계좌 ID는 UUID다. 실계좌의 `broker_accounts.id`와 연결하지 않는다. 가상 주문은 계좌와 `client_order_id` 조합으로 중복을 막고, 한 주문에 여러 체결을 기록할 수 있다.

## V1~V12 통합 검증본의 물리 ERD

분봉은 V4에서 기본 스키마에 포함된다. 가상 주문은 별도 녹화 스키마에서 관리하므로 이 그림에서 제외했다.

| 버전 | 변경 범위 |
| --- | --- |
| V1~V2 | 회원, 연결 계좌, 계좌 인증 정보 |
| V3 · [#17](https://github.com/jungle4team/backend/pull/17) | 종목·섹터·시장별 동기화 기록 |
| V4~V8 · [#19](https://github.com/jungle4team/backend/pull/19) | 분봉, 실전 주문·매수 한도, 체결 누계·통보, 감시·알림, 계좌 소유권 검사 |
| V9 · [#24](https://github.com/jungle4team/backend/pull/24) | ETF 프로필과 섹터 분류 |
| V10~V12 · 로컬 검증 | 정정·취소 원주문 참조, 주문 초안 예상 단가·비중, 계좌별 거래 잠금·종목별 수량 한도 |

```mermaid
erDiagram
    users ||--o{ broker_accounts : owns
    broker_accounts ||--o| broker_account_credentials : authenticates
    sectors |o--o{ stocks : classifies
    stocks ||--o| etf_profiles : describes
    sectors |o--o{ etf_profiles : classifies
    stock_master_syncs {
        varchar market PK
    }
    minute_candles {
        varchar symbol PK
        varchar venue PK
        date trading_day PK
        time minute_start PK
    }
    users ||--o{ live_orders : owns
    broker_accounts ||--o{ live_orders : receives
    live_orders |o--o{ live_orders : changes
    live_orders ||--o{ live_order_events : records
    live_orders ||--o{ live_order_alerts : notifies
    live_orders ||--o{ live_execution_notices : observes
    live_orders ||--o{ live_executions : reconciles
    users ||--o{ live_buy_limits : sets
    live_buy_limits ||--o{ live_buy_blocks : blocks
    live_buy_limits ||--o{ live_trading_permissions : scopes
    broker_accounts ||--o{ live_trading_permissions : authorizes
    live_trading_permissions ||--o{ live_symbol_limits : permits
    alert_watches |o--o| alert_notices : triggers
```

- **종목과 시장** · `stocks.market`은 상장시장(KOSPI/KOSDAQ)이다. ETF의 섹터는 `etf_profiles.sector_id`에 둔다. 분봉과 주문은 6자리 종목코드 `symbol`을 직접 저장한다.
- **실전 주문** · 초안부터 `live_orders` 한 행으로 관리한다. 정정·취소는 같은 회원·계좌·거래일·종목·방향의 원주문을 참조한다. 예상 단가와 비중은 초안 생성 시점의 값이다.
- **체결 대조** · `live_execution_notices`는 실시간 통보이고 `live_executions`는 조회로 확인한 누계다. 누계가 3주에서 10주로 바뀌면 총 체결량은 10주다.
- **거래 권한** · 회원·거래일별 매수 한도 아래 계좌별 권한과 종목별 수량 상한을 둔다. 기존 주문으로 권한을 자동 생성하지 않는다. 권한 행의 기본값은 잠금이다.

> 이전 개발 DB에 실전 주문 변경이 V9로 적용됐다면 위 ETF V9와 이력이 겹친다. 기존 DB를 보존하고 새 DB 또는 빈 스키마에서 검증한다.

## 팀 논리 설계와 구현 후보

이 문서는 패키지 간 데이터 소유권과 참조 관계를 맞추는 설계안이다. 화면 흐름과 세부 정책은 [팀 기능명세서](https://app.notion.com/p/43fc061d38508015b7fbed7085b4188b)에서 관리한다. 실제 DB 스키마의 기준은 병합된 Flyway SQL이다. 회원 테이블은 [V1__create_users.sql](../src/main/resources/db/migration/V1__create_users.sql)에서 생성한다. 이후 번호는 [Flyway 병합 순서](../README.md#flyway-마이그레이션-순서)에 맞춘다.

```mermaid
erDiagram
    users ||--o{ broker_accounts : owns
    broker_accounts ||--o| broker_account_credentials : authenticates
    users ||--o{ watchlists : saves
    stocks ||--o{ watchlists : appears_in
    broker_accounts ||--o{ orders : submits
    stocks ||--o{ orders : targets
    orders ||--o{ executions : fills
    users ||--o{ price_alerts : sets
    stocks ||--o{ price_alerts : tracks
    users ||--o{ notifications : receives
    executions o|--o{ notifications : triggers
    price_alerts o|--o{ notifications : triggers
    users ||--o{ workspaces : owns
    users ||--o{ activity_logs : generates
    users ||--o| user_settings : configures
    users ||--o{ user_consents : records
    broker_accounts ||--o{ order_limits : limits
    broker_accounts ||--o{ order_drafts : prepares
    stocks ||--o{ order_drafts : identifies
    order_drafts o|--o| orders : submits
    broker_accounts ||--o{ conditional_orders : monitors
    stocks ||--o{ conditional_orders : targets
    conditional_orders o|--o| orders : triggers
    orders o|--o{ order_events : tracks
    order_drafts o|--o{ order_events : validates
    orders o|--o{ notifications : rejects
    broker_accounts ||--o{ asset_snapshots : closes
    broker_accounts ||--o{ holding_snapshots : holds
    stocks ||--o{ holding_snapshots : contains
    users ||--o{ notification_channels : connects
    users ||--o{ ai_usage_logs : consumes
    orders ||--o| trade_reasons : explains
```

## 논리 모델의 테이블과 제약 조건

기본적으로 `id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY`와 `created_at TIMESTAMPTZ NOT NULL DEFAULT now()`를 둔다. [V2 계좌 인증 정보](../src/main/resources/db/migration/V2__create_broker_accounts.sql)는 계좌와 일대일이므로 계좌 FK를 기본 키로 사용한다. 아래 표에서 `?`는 NULL 허용이다. 참조 컬럼은 BIGINT 외래키로 정의하고 조회에 쓰는 외래키에는 인덱스를 둔다. 복합 UNIQUE의 선두 컬럼과 중복되는 인덱스는 피한다.

| 테이블 | 담당 | 주요 컬럼 | 제약과 조회 기준 |
| --- | --- | --- | --- |
| users | 동연 | provider, provider_user_id, kis_connected_at? | UNIQUE(provider, provider_user_id). 이메일로 계정을 합치지 않는다 |
| broker_accounts | 동연 | user_id, broker, is_mock, account_ref, disconnected_at? | UNIQUE(user_id, broker, is_mock, account_ref). account_ref는 원문과 무관한 임의 UUID |
| broker_account_credentials | 동연 | broker_account_id, account_fingerprint, key_version, nonce, ciphertext | 별도 id 없이 계좌 FK를 PK로 사용한다. UNIQUE(account_fingerprint), UNIQUE(key_version, nonce). 연결 해제 시 삭제한다 |
| stocks | 동연 | market, symbol, name, currency | UNIQUE(market, symbol). 종목 코드의 앞자리 0을 보존한다 |
| watchlists | 동연 | user_id, stock_id | 관심 종목 한 건당 한 행. UNIQUE(user_id, stock_id) |
| orders | 민희 | broker_account_id, stock_id, client_order_id, side, order_type, quantity, limit_price?, status, broker_order_no?, draft_id?, conditional_order_id?, source, fee?, tax? | UNIQUE(broker_account_id, client_order_id). 계좌와 생성 시각으로 조회 |
| executions | 민희 | order_id, broker_execution_id, quantity, price, executed_at, fee?, tax? | UNIQUE(order_id, broker_execution_id). 부분 체결마다 한 행. 증권사 체결 식별자 범위는 연동 시 검증 |
| price_alerts | 민희 | user_id, stock_id?, scope, direction, target_price?, drop_percent?, enabled | 가격 또는 하락률 중 하나를 지정. 보유 전체 조건은 stock_id 없이 신규 매수도 포함한다. 활성 조건은 stock_id로 조회 |
| notifications | 민희 | user_id, order_id?, execution_id?, price_alert_id?, type, message, read_at? | 주문 거부·체결·가격 중 유형에 맞는 원본 하나만 연결. 수신자와 원본 소유자가 같은지 검증. (user_id, created_at) 인덱스 |
| workspaces | 명준 | user_id, name, layout JSONB | 사용자별 복수 탭 허용. layout의 형식과 크기를 저장 전에 검증 |
| activity_logs | 동연 | user_id, event_type, metadata JSONB | (user_id, created_at) 인덱스. 허용한 필드만 기록 |

## 추가 설계 대상

아래는 구현 후보이며 Flyway 번호를 선점하지 않는다. 담당은 기존 도메인 기준 제안이다.

| 테이블 | 담당 | 주요 컬럼 | 제약과 동작 |
| --- | --- | --- | --- |
| user_settings | 동연 | user_id, onboarding_step, automation_paused, trading_locked_at? | UNIQUE(user_id). 마지막 완료 단계와 잠금 상태를 복원한다 |
| user_consents | 동연 | user_id, kind, version, accepted, decided_at | 약관·위험·행동 기록별 변경 이력. 선택 동의는 기본 거부 |
| order_limits | 동연·민희 | broker_account_id, kind, limit_value, effective_at | 계좌·항목·적용 시각으로 현재 한도와 변경 예정값을 구분한다 |
| order_drafts | 민희 | broker_account_id, stock_id, side, quantity, order_type, limit_price?, expires_at, version | 수정 시 버전을 증가시키고 제출 시 현재 버전과 만료 확인 |
| conditional_orders | 민희 | broker_account_id, stock_id, side, direction, trigger_price, limit_price, quantity, expires_at, status, confirmed_at | 사용자 확인 후 지정가만 저장. 조건과 주문값은 변경 불가. 만료 후 재개 금지 |
| order_events | 민희 | order_id?, draft_id?, event_type, result_code, occurred_at | 주문 또는 초안 참조 필수. 제출 전 검사·접수 불명·정정·취소·체결을 시간순으로 기록 |
| asset_snapshots | 동연 | broker_account_id, trading_date, cash, equity_value, realized_pnl, fee, tax | UNIQUE(broker_account_id, trading_date). 장 마감 후 저장 |
| holding_snapshots | 동연 | broker_account_id, stock_id, quantity, average_price, as_of | UNIQUE(broker_account_id, stock_id). 최신 감시용 잔고이며 주문 직전에는 다시 조회 |
| notification_channels | 동연 | user_id, channel_type, destination_ref, verified_at?, revoked_at? | 발송 대상은 보호된 저장소의 참조값으로 관리. 해제된 대상은 전송 제외 |
| ai_usage_logs | 공통 | user_id, request_id, model, cost, currency, latency_ms, outcome | UNIQUE(user_id, request_id). 사용량만 기록하고 질문·도구 결과 원문은 제외 |
| trade_reasons | 동연 | order_id, reason, updated_at | UNIQUE(order_id). 선택 입력 |

- 앱 주문에는 draft_id, 조건 주문에는 conditional_order_id를 각각 UNIQUE로 두고 외부 주문은 두 값 모두 비운다. 주문 출처를 APP, CONDITIONAL, EXTERNAL로 구분한다. 주문의 최종 수수료·세금은 체결 합계와 중복 집계하지 않는다.
- 예약은 한 트랜잭션에서 상태를 조건부로 바꾸고 주문을 생성한다. 한도, 계좌 활성 상태, 시세 신선도, 자동 실행 중지를 전송 전에 재검사한다. 접수 불명 주문은 자동 재전송하지 않는다.
- AI 요청 원문 등 선택 로그는 동의 상태를 확인한 뒤 activity_logs에 최소한으로 남긴다. 기능 실행에 필요한 주문 이력과 분리한다.
- 계좌를 해제하면 그 계좌의 예약과 감시를 중단한다. 감시용 잔고는 더 이상 사용하지 않는다. 회원 전체와 개별 계좌의 범위가 섞이지 않도록 한다.

## 기능 구현 시 지킬 사항

- 테이블명은 복수형, 컬럼명은 snake_case로 쓴다. 시각은 TIMESTAMPTZ를 쓴다. 정수 원 단위의 주문 가격과 수량은 BIGINT를 사용하고 소수 자릿수가 필요한 금액은 NUMERIC과 Java BigDecimal을 쓴다. 수량과 가격은 양수로 제한한다. 상태는 VARCHAR와 CHECK로 허용값을 명시한다.
- `orders`의 소유자는 연결 계좌에서 결정한다. 중복 요청은 같은 client_order_id로 조회하고, 다른 내용으로 재사용하면 409를 반환한다. 증권사 응답이 끊기면 접수 여부를 확인하기 전까지 재주문하지 않는다. 계좌 연결을 끊어도 주문·체결 기록은 연쇄 삭제하지 않는다.
- `users.kis_connected_at`은 화면 표시용이다. 계좌 연결·해제 시 활성 계좌와 함께 갱신한다. 주문 전에는 해당 계좌의 소유권과 활성 상태를 다시 확인한다.
- 한투 개인 키는 본인 로컬 개발 환경에서만 사용한다. 앱키, 시크릿, 토큰, 계좌번호 원문을 DB·로그·알림·화면 배치에 기록하지 않는다. 공용 서버 연동은 별도 검토가 필요하다.
- 현재가와 호가는 영구 저장 대상에서 제외한다. 구독이나 캐시를 구현할 때 사용자별로 분리한다.
