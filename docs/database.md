# 데이터베이스 설계와 ERD

## 스키마 적용 범위

| 구분 | SQL에 정의된 범위 | 확인 기준 |
| --- | --- | --- |
| [Flyway V1~V29](../src/main/resources/db/migration) | 기본 스키마에 테이블 37개, 외래키 42개 | 애플리케이션 테이블만 집계한다. V28에서 선택 기록 테이블을 추가하고 V29에서 일일 사용액을 보존한다. |
| [시세·거래 V30~V35](production-runtime.md#db-이력-확인) | 주문 대조 실행권, 키움 수신, 종목 초기 적재, 거래일, 분봉 조회 인덱스, 거래 권한 이력 | V29 적용 후 순서대로 적용한다. |
| [회원 감시 V36](market-alerts.md) | member_market_watches, member_market_notices | 회원별 단일 종목·관심종목 감시와 알림 커서. 증권 계좌 연결과 무관하다. |
| 녹화용 V1~V3 | 테이블 7개, 외래키 5개 | [가상 주문](../src/main/resources/db/order/virtual_orders.sql) 3개, [알림](../src/main/resources/db/migration/V7__alerts.sql) 2개, [매수 이유](../src/main/resources/db/replay/V3__create_trade_reasons.sql) 2개. 기본 스키마와 분리한다. |

특정 DB에 적용된 버전은 해당 DB의 `flyway_schema_history`에서 확인한다. 앞의 두 물리 ERD에서 연결선은 SQL 외래키를 나타낸다. [팀 논리 설계](#팀-논리-설계와-구현-후보)에는 구현 후보와 업무상 연결도 포함된다.

## 회원·계좌·분봉과 가상 주문의 물리 ERD

아래 그림은 기본 스키마에서 회원·소셜 로그인·가입 정보·계좌(V1~V2, V13~V14), 분봉(V4), 일별 잔고(V21), 입출금(V26), 손실 한도(V27)의 주요 관계를 발췌하고, 녹화용 스키마의 가상 주문과 매수 이유를 함께 표시한다.

```mermaid
erDiagram
    users ||--o{ social_accounts : authenticates
    users ||--o| user_profiles : has
    users ||--o{ user_consents : records
    users ||--o{ optional_activity_records : owns
    broker_accounts |o--o{ optional_activity_records : scopes
    users ||--o{ broker_accounts : owns
    broker_accounts ||--o| broker_account_credentials : authenticates
    broker_accounts ||--o{ asset_snapshots : closes
    asset_snapshots ||--o{ asset_snapshot_positions : contains
    stocks o|--o{ asset_snapshot_positions : identifies
    asset_snapshots ||--o{ cash_flow_windows : starts
    asset_snapshots ||--o| cash_flow_windows : ends
    cash_flow_windows ||--o{ cash_flow_entries : contains
    broker_accounts ||--o{ loss_limit_policies : configures
    loss_limit_policies ||--o{ loss_limit_observations : measures
    asset_snapshots {
        bigint id PK
        bigint broker_account_id FK
        date trading_date
        numeric total_assets_krw
        numeric net_assets_krw
        numeric deposit_krw
        numeric d2_estimated_deposit_krw
        numeric holdings_value_krw
        numeric purchase_amount_krw
        numeric evaluation_pnl_krw
        timestamptz valuation_at
        timestamptz fetched_at
        varchar status
        timestamptz created_at
        timestamptz updated_at
    }
    asset_snapshot_positions {
        bigint id PK
        bigint asset_snapshot_id FK
        bigint stock_id FK "nullable"
        varchar symbol
        bigint quantity
        numeric average_price_krw
        numeric purchase_amount_krw
        numeric valuation_price_krw
        numeric evaluation_amount_krw
        numeric evaluation_pnl_krw
        timestamptz created_at
    }
    users {
        bigint id PK
        varchar status
        timestamptz kis_connected_at
        timestamptz created_at
    }
    social_accounts {
        varchar provider PK
        varchar provider_user_id PK
        bigint user_id FK
    }
    user_profiles {
        bigint user_id PK,FK
        varchar nickname
        varchar investment_style
        text[] interests
        timestamptz registered_at
    }
    user_consents {
        bigint user_id PK,FK
        varchar version PK
        varchar kind PK
        boolean accepted
        timestamptz decided_at
    }
    broker_accounts {
        bigint id PK
        bigint user_id FK
        uuid account_ref
        timestamptz disconnected_at
        timestamptz history_consent_at
    }
    optional_activity_records {
        bigint id PK
        bigint user_id FK
        bigint broker_account_id FK "nullable"
        text[] source_kinds
        text record_type
        jsonb payload
        timestamptz created_at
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
    virtual_orders ||--o| trade_reasons : explains
    trade_reasons ||--|{ trade_reason_versions : records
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

- [V4의 `minute_candles`](../src/main/resources/db/migration/V4__minute_candles.sql)는 종목·거래 시장(`KRX`, `NXT`, `INTEGRATED`)·거래일·분 시작 시각으로 분봉을 구분한다. 같은 분의 진행 중 봉과 확정 봉은 동일한 키를 사용한다.
- 가상 계좌 ID는 UUID다. 실계좌의 `broker_accounts.id`와 연결하지 않는다. 가상 주문은 계좌와 `client_order_id` 조합으로 중복을 막고, 한 주문에 여러 체결을 기록할 수 있다.

### 일별 실전계좌 잔고

- [V21](../src/main/resources/db/migration/V21__create_asset_snapshots.sql) 적용 후 [장마감 자동 저장](accounts.md#장마감-자동-저장)을 켜면 일별 기록을 생성한다. 일반 잔고 조회는 기록을 생성하지 않는다. 가상 체결·잔고는 수집 대상에서 제외한다.
- 계좌 요약을 추가하거나 수정할 때 연결 중인 한투 실전계좌인지 확인한다. 사용자가 해제하면 종목별 보유 내역과 요약을 삭제한다. 저장 서비스는 같은 거래일의 요약과 종목 내역을 한 트랜잭션으로 처리하고, 보유 종목이 없으면 요약만 남긴다.
- `trading_date`는 한국 거래일, `fetched_at`은 조회 완료 시각이다. 평가 시점을 확인할 수 없으면 `valuation_at`은 NULL로 둔다. 확인한 시각은 조회 완료 시각보다 늦을 수 없다. 요약 수정 시 트리거가 `updated_at`을 갱신한다.
- 금액은 원 단위 NUMERIC(24,4), 두 단가는 NUMERIC(24,8)이다. 총자산은 한투 총평가금액을 그대로 저장한다. 순자산 미확인은 NULL이며, 예수금·D+2 추정 예수금과 평가손익은 음수를 허용한다. 요약의 매입금액은 계좌 합계, 상세의 매입금액은 종목별 금액이다.
- 보유 내역은 스냅샷별로 한투 종목코드(`symbol`)가 고유하다. 활성 종목이 정확히 하나면 `stock_id`를 연결하고 트리거로 코드 일치를 검증한다. 미등록·비활성·중복으로 확정할 수 없으면 `stock_id`만 NULL로 두고 수량과 금액을 모두 저장한다. 마스터가 바뀌어도 당시 종목코드는 유지한다.
- 기본 상태는 `PENDING`이다. 모든 보유 내역의 합계를 대조해 일치하면 `CONFIRMED`, 불일치하면 `MISMATCH`로 구분한다. 종목 ID 연결 여부는 판정에 영향을 주지 않는다. 평가단가를 공식 종가로 간주하지 않는다.

## 매매 이력과 정정 기록

- [V25](../src/main/resources/db/migration/V25__create_trading_history.sql)의 `trading_history_days`는 계좌와 한국 날짜별 주문·손익 수집 결과다. 날짜가 있어야 거래가 없었던 날과 수집에 실패한 날을 구분할 수 있다. 주말과 휴장일도 포함한다.
- `is_current`가 참인 행은 계좌와 날짜별로 하나만 허용한다. `fetched_at`은 해당 버전을 처음 수집한 시각이고 `checked_at`은 같은 내용을 마지막으로 확인한 시각이다. 수량·손익·수수료 등이 바뀌면 이전 버전과 상세 행을 유지하고 그날의 주문·손익을 함께 새 버전으로 저장한다.
- `broker_order_history`는 버전·지점·주문번호가 기본 키다. 지점을 확인할 수 없으면 빈 문자열을 저장하고 조회 시 미확인으로 처리한다. 주문 시각과 누적 체결량·대금은 건별 체결 시각과 구분한다. 앱 외부 주문도 보관하며 앱 주문 ID는 조회 시 원장과 일치하는 경우에만 연결한다.
- `broker_trade_profits`는 버전·종목·매매 구분·대출일이 고유하다. 대출일 미제공도 같은 키로 취급한다. 매매 수량과 원 단위 대금은 BIGINT, 단가와 수익률은 NUMERIC이다. 실현손익·수수료·세금의 미제공은 NULL이다. 주문과 손익 사이에 일대일 관계를 만들지 않는다.
- 수집 완료 후 저장 직전에 회원과 연결 상태를 다시 확인하고 해제 작업과 같은 계좌 행을 잠근다. DB 트리거도 가상·해제 계좌 쓰기를 거부한다. 버전 행을 삭제하면 해당 버전의 두 상세 테이블만 함께 삭제한다. 과거 거래 동의 철회 시 연결일 이전의 모든 버전을, 사용자 계좌 해제 시 전체 이력을 삭제한다.
- [자동 수집·재시도 및 조회 정책](trading-history.md#과거-매매-이력-자동-저장)을 참고한다. 인증 정보, 한투 응답 전문, 가상 체결은 저장 대상에서 제외한다.

## 계좌 입출금 명세

[계좌 변동 조회](accounts.md#계좌-변동)에서 잔고 사진 두 장 사이의 입출금을 확인하기 위한 자료다. 예수금 차이, 주문 체결 대금, 배당, 이자를 입출금으로 기록하지 않는다.

- [V26](../src/main/resources/db/migration/V26__account_cash_flows.sql)의 `cash_flow_windows`는 같은 계좌의 시작·종료 스냅샷을 각각 복합 외래키로 참조한다. 기간은 이전 `fetched_at` 직후부터 당일 `fetched_at`까지이며 주말과 휴장일의 이체도 포함한다.
- `cash_flow_entries`는 외부 이체 건별로 계좌 안에서 고유한 거래 참조값, 발생 시각, 입금(`DEPOSIT`) 또는 출금(`WITHDRAWAL`), 양수 금액을 저장한다. 거래 참조값에 계좌번호나 원문을 넣지 않는다. 원 단위 금액은 NUMERIC(24,4)다.
- [CashFlowLedger.save](../src/main/java/com/stock/api/account/CashFlowLedger.java)는 신뢰할 수 있는 수집기가 제공하는 명세를 위한 내부 저장 경로다. 활성 계좌 소유권을 확인하고 한 구간과 그 상세를 한 트랜잭션으로 갱신한다. 같은 시각 또는 이전에 확인한 명세는 무시한다. 중복 참조나 저장 오류가 있으면 전체 변경을 되돌린다. V25의 트리거로 모의·해제 계좌 쓰기도 거부한다.
- 수집기가 전체 구간을 확인했을 때만 `expected_entries`에 원본 건수를 넣는다. 일부만 받았으면 NULL이다. 직전 거래일과 두 시각이 맞고, 모든 건이 구간 안에 있으며, 저장 건수가 원본과 같아야 합계를 제공한다. 확인한 0건만 0원으로 표시한다. 명세가 없거나 근거가 부족하면 `UNVERIFIED`이며 금액은 null이다.
- 실전 입출금 수집기와 외부 쓰기 API는 연결하지 않았다. 계좌 변동 계산 결과는 조회 시점의 최신 매매 정정 내역과 입출금 명세에서 계산하므로 별도 결과 테이블에 복제하지 않는다.

## 계좌 손실 한도와 사용액

- [V27](../src/main/resources/db/migration/V27__account_loss_limits.sql)의 `loss_limit_policies`는 연결 계좌와 변경 버전으로 구분한다. 금액과 버전은 양수다. `effective_at`은 요청 시각 `changed_at`과 같거나 늦다. 계좌 행을 잠그고 마지막 요청 버전을 검사한 뒤 새 버전을 추가한다. 대체된 예약도 유지한다.
- [손실 한도 서비스](../src/main/java/com/stock/api/analysis/LossLimitService.java)는 관측 시각까지 적용된 가장 높은 버전을 고른다. 한도 하향으로 전에 예약한 상향이 취소된 경우도 이 규칙을 따른다.
- `loss_limit_observations`는 계좌와 관측 시각이 고유하다. 관측 당시 한도 버전을 계좌와 함께 복합 외래키로 참조한다. 사용액은 0 이상 유한한 NUMERIC이며, 산출 방식은 `ORDER_GROSS_LOSS_V1`이다. 같은 시각 재수집은 원래 기록을 유지한다.
- 두 테이블 모두 V25의 활성 실전계좌 검증 트리거 함수를 재사용한다. [사용률과 일별 최고치](performance-reports.md#손실-한도-근접일과-도달일)는 관측 이력에서 계산한다. 회원 공통 `live_buy_limits`의 주문 제한과 분리한다.

## 기본 스키마의 물리 ERD

V20까지 적용된 DB에서는 V21 자산 스냅샷, V22 주문 취소 요청, V23 전량 매도 표시, V24 매수 이유, V25 매매 이력, V26 입출금, V27 손실 한도, V28 계좌 동의, V29 매수 한도 보존 순으로 적용한다. V21이 이미 적용된 경우에도 배포 파일에 V21을 포함해야 Flyway가 기존 이력을 검증할 수 있다. 이전 시연 전용 V21·V22를 적용한 임시 DB는 재사용하지 않는다.

아래 그림은 기본 스키마의 전체 테이블과 외래키를 표시한다. 열은 일부만 표시하며 복합 외래키는 연결선 하나로 그린다.

| 버전 | 변경 범위 |
| --- | --- |
| V1~V2 | 회원, 연결 계좌, 계좌 인증 정보 |
| V3 · [#17](https://github.com/jungle4team/backend/pull/17) | 종목·섹터·시장별 동기화 기록 |
| V4~V8 · [#37](https://github.com/jungle4team/backend/pull/37) | 분봉, 실전 주문·매수 한도, 체결 누계·통보, 감시·알림, 계좌 소유권 검사 |
| V9 · [#38](https://github.com/jungle4team/backend/pull/38) | ETF 프로필과 섹터 분류 |
| V10~V12 · [#27](https://github.com/jungle4team/backend/pull/27) | 정정·취소 원주문 참조, 주문 초안 예상 단가·비중, 계좌별 거래 잠금·종목별 수량 한도 |
| [V13](../src/main/resources/db/migration/V13__split_social_accounts.sql) | 소셜 로그인 식별자 분리, 회원 상태 추가 |
| [V14](../src/main/resources/db/migration/V14__signup_profile_and_consent.sql) | 회원 프로필과 약관 버전·항목별 동의 기록 |
| [V15](../src/main/resources/db/migration/V15__live_change_baseline.sql) | 정정·취소 전 원주문 취소 누계 기준값 |
| [V16](../src/main/resources/db/migration/V16__pending_execution_notices.sql) | 접수번호 확인 전 주문 후보별 통보 보관 |
| V17~V18 | 실전 주문의 거래소와 원주문 거래소 일치 제약, 종목별 NXT 권한 |
| [V19](../src/main/resources/db/migration/V19__member_watchlists.sql) | [회원별 관심종목](watchlists.md). 회원을 물리 삭제하면 함께 삭제한다. 종목 비활성화 시 기존 참조를 유지한다. |
| [V20](../src/main/resources/db/migration/V20__execution_fill_amount.sql) | `live_executions.filled_amount_krw`에 해당 시점 누적 체결 대금을 저장한다. 과거·미확인 값은 NULL이다. |
| [V21](../src/main/resources/db/migration/V21__create_asset_snapshots.sql) | 일별 실전계좌 자산과 보유 종목. 공유 DB는 [마이그레이션 적용 순서](../README.md#flyway-마이그레이션-순서)를 확인한다. |
| [V22](../src/main/resources/db/migration/V22__receipt_cancellations.sql) | 외부 주문과 NXT 취소 요청을 원주문 경로별로 기록하고 미확정 요청의 중복 전송을 방지한다. |
| [V23](../src/main/resources/db/migration/V23__sell_all_review.sql) | 전량 매도 초안을 표시한다. 계좌·거래일·종목별 전량 매도 진행 건을 한 건으로 제한한다. |
| [V24](../src/main/resources/db/migration/V24__create_trade_reasons.sql) | 매수 원주문별 이유와 전체 버전. 공유 DB는 [V22·V23 적용 순서](../README.md#flyway-마이그레이션-순서)를 확인한다. |
| [V25](../src/main/resources/db/migration/V25__create_trading_history.sql) | 계좌별 주문·매매손익과 정정 이력. 공유 DB에는 [선행 PR의 V22~V24](../README.md#flyway-마이그레이션-순서)를 먼저 적용한다. |
| [V26](../src/main/resources/db/migration/V26__account_cash_flows.sql) | [입출금 수집 구간과 건별 이체](#계좌-입출금-명세). V21의 잔고와 V25의 실전계좌 검증 함수를 사용한다. |
| [V27](../src/main/resources/db/migration/V27__account_loss_limits.sql) | [계좌 손실 한도와 사용액](#계좌-손실-한도와-사용액). V25의 실전계좌 검증 함수를 사용한다. |
| [V28](../src/main/resources/db/migration/V28__account_privacy.sql) | 과거 거래 동의, 계좌 소유권 복합키, 선택 활동 원본과 파생 결과. 공유 DB에는 V26·V27 선적용 필요 |
| [V29](../src/main/resources/db/migration/V29__preserve_daily_buy_budget.sql) | 해제 계좌의 당일 사용분을 회원의 일일 한도에 합산한다. 계좌 ID와 주문 원본은 남기지 않는다 |
| [V30](../src/main/resources/db/migration/V30__live_reconciliation_leases.sql) | 계좌·거래일별 주문 대조 실행권 |
| [V31](../src/main/resources/db/migration/V31__kiwoom_ingest.sql) | 키움 수신 순번·분봉 |
| [V32](../src/main/resources/db/migration/V32__kiwoom_stock_seed.sql) | 키움 종목 초기 적재와 ISIN 검증 |
| [V33](../src/main/resources/db/migration/V33__kiwoom_trading_days.sql) | 키움 실전 개장 근거 |
| [V34](../src/main/resources/db/migration/V34__kiwoom_history_lookup.sql) | 키움 분봉의 수집기·종목·날짜·분 조회 인덱스 |
| [V35](../src/main/resources/db/migration/V35__live_permission_audit.sql) | 운영 주문 권한 변경 이력 |
| [V36](../src/main/resources/db/migration/V36__member_market_alerts.sql) | 회원별 시세 감시와 알림 이력 |

```mermaid
erDiagram
    users ||--o{ social_accounts : authenticates
    users ||--o| user_profiles : has
    users ||--o{ user_consents : records
    users ||--o{ broker_accounts : owns
    broker_accounts ||--o| broker_account_credentials : authenticates
    broker_accounts ||--o{ asset_snapshots : closes
    asset_snapshots ||--o{ asset_snapshot_positions : contains
    stocks o|--o{ asset_snapshot_positions : identifies
    broker_accounts ||--o{ trading_history_days : collects
    trading_history_days ||--o{ broker_order_history : records
    trading_history_days ||--o{ broker_trade_profits : reports
    asset_snapshots ||--o{ cash_flow_windows : starts
    asset_snapshots ||--o| cash_flow_windows : ends
    cash_flow_windows ||--o{ cash_flow_entries : contains
    broker_accounts ||--o{ loss_limit_policies : configures
    loss_limit_policies ||--o{ loss_limit_observations : measures
    loss_limit_policies {
        bigint broker_account_id PK,FK
        bigint version PK
        bigint limit_krw
        timestamptz changed_at
        timestamptz effective_at
    }
    loss_limit_observations {
        bigint broker_account_id PK,FK
        bigint policy_version FK
        timestamptz observed_at PK
        numeric used_loss_krw
        text basis
    }
    cash_flow_windows {
        bigint broker_account_id PK,FK
        date trading_date PK,FK
        date previous_trading_date FK
        timestamptz start_exclusive
        timestamptz end_inclusive
        int expected_entries "nullable"
        timestamptz checked_at
    }
    cash_flow_entries {
        bigint broker_account_id PK,FK
        varchar transfer_ref PK
        date trading_date FK
        timestamptz occurred_at
        varchar direction
        numeric amount_krw
    }
    trading_history_days {
        bigint id PK
        bigint broker_account_id FK
        date trading_day
        timestamptz fetched_at
        timestamptz checked_at
        boolean is_current
    }
    broker_order_history {
        bigint day_id PK,FK
        varchar branch PK
        text order_no PK
        timestamptz ordered_at
        varchar symbol
        bigint filled_quantity
        numeric filled_amount_krw
    }
    broker_trade_profits {
        bigint id PK
        bigint day_id FK
        varchar symbol
        text trade_type
        date loan_date
        bigint realized_profit_krw
        bigint fee_krw
        bigint tax_krw
    }
    users ||--o{ watchlists : saves
    stocks ||--o{ watchlists : appears_in
    watchlists {
        bigint user_id PK,FK
        bigint stock_id PK,FK
        timestamptz added_at
    }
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
    users ||--o{ live_receipt_cancels : owns
    broker_accounts ||--o{ live_receipt_cancels : receives
    users ||--o{ live_orders : owns
    broker_accounts ||--o{ live_orders : receives
    live_orders {
        uuid id PK
        bigint user_id FK
        bigint account_id FK
        date trading_day FK
        varchar symbol FK
        varchar side FK
        uuid original_id FK
        varchar action_kind
        varchar state
        bigint quantity
        bigint parent_canceled_before
        boolean sell_all
    }
    live_orders |o--o{ live_orders : changes
    live_orders |o--o{ live_orders : same_venue
    live_orders ||--o{ live_order_events : records
    live_orders ||--o{ live_order_alerts : notifies
    live_orders ||--o{ live_execution_notices : observes
    live_orders ||--o{ live_pending_notices : stages
    live_orders ||--o{ live_executions : reconciles
    live_orders ||--o| trade_reasons : explains
    trade_reasons ||--|{ trade_reason_versions : records
    trade_reasons {
        uuid id PK
        uuid order_id FK,UK
    }
    trade_reason_versions {
        uuid reason_id PK,FK
        bigint version PK
        text goal
        text_array tags
        varchar memo
        timestamptz saved_at
    }
    users ||--o{ live_buy_limits : sets
    live_buy_limits {
        bigint user_id PK,FK
        date trading_day PK
        bigint daily_amount
        bigint daily_orders
        bigint charged_amount
        bigint charged_orders
    }
    live_buy_limits ||--o{ live_buy_blocks : blocks
    live_buy_limits ||--o{ live_trading_permissions : scopes
    broker_accounts ||--o{ live_trading_permissions : authorizes
    live_trading_permissions ||--o{ live_symbol_limits : permits
    alert_watches |o--o| alert_notices : triggers
```

- **종목과 시장** · `stocks.market`은 상장시장(KOSPI/KOSDAQ)이다. ETF의 섹터는 `etf_profiles.sector_id`에 둔다. 분봉과 주문은 6자리 종목코드 `symbol`을 직접 저장한다.
- **실전 주문** · 초안부터 `live_orders` 한 행으로 관리한다. 정정·취소는 같은 회원·계좌·거래일·종목·방향의 원주문을 참조한다. 예상 단가와 비중은 초안 생성 시점의 값이다.
  - 정정·취소의 복합 외래키는 `(original_id, user_id, account_id, trading_day, symbol, side)`로 원주문의 `(id, user_id, account_id, trading_day, symbol, side)`를 참조한다.
  - V15의 `parent_canceled_before`는 변경 요청 전 원주문의 취소 누계다. `NULL`은 기준을 모르는 경우 또는 해당 없음이며, `0`은 확인된 누계가 0주인 경우다. 기존 주문은 `NULL`로 남기고 사후 조회값으로 추정하지 않는다.
  - DB는 `original_id`가 있고 상태가 `DRAFT`가 아닌 행에서만 값을 허용한다. 허용 범위는 0부터 `9223372036854775807 - quantity`까지다. 이 제약은 저장 시점이나 이후 덮어쓰기를 제한하지 않는다.
- **체결 대조** · `live_pending_notices`는 주문 후보별로 접수번호를 기다리는 통보다. `live_execution_notices`는 접수번호가 일치한 실시간 통보이고 `live_executions`는 조회로 확인한 누계다. 누계가 3주에서 10주로 바뀌면 총 체결량은 10주다.
- **거래 권한** · 회원·거래일별 매수 한도 아래 계좌별 권한과 종목별 수량 상한을 둔다. 기존 주문으로 권한을 자동 생성하지 않는다. 권한 행의 기본값은 잠금이다.

> 이전 개발 DB에 실전 주문 변경이 V9로 적용됐다면 위 ETF V9와 이력이 겹친다. 기존 DB를 보존하고 새 DB 또는 빈 스키마에서 검증한다.

### 매수 이유와 버전

- [매수 이유 API](buy-reasons.md)는 매수 원주문의 소유자와 체결 여부를 원장에서 확인한다. 기본 스키마의 `order_id`는 `live_orders.id`, 녹화 스키마의 `order_id`는 `virtual_orders.id`만 참조한다. 두 환경 모두 주문당 기록은 최대 한 건이다.
- 최초 작성은 버전 1이다. 같은 트랜잭션에서 연결과 첫 버전을 저장한다. 수정·삭제는 연결 행을 잠근 뒤 최신 버전을 다시 읽는다. 다른 탭이 먼저 저장했으면 409로 거부한다. 같은 내용은 버전을 추가하지 않는다.
- 각 버전에 목적, 태그 배열, 본문과 서버 저장 시각을 남긴다. 목적은 생략할 수 있으며 태그 한 개 이상 또는 공백이 아닌 본문이 필요하다. 복합 기본 키 `(reason_id, version)`로 최신 버전과 다음 10개를 역순 조회한다. 저장 횟수 제한과 자동 정리 작업은 없다.
- 사용자가 명시적으로 삭제하면 해당 매수 이유의 버전만 외래키 `ON DELETE CASCADE`로 함께 지운다. 주문과 체결은 유지하며, 다시 작성하면 새 UUID를 발급한다. 계좌 연결 해제 시 기록은 남고 API 접근은 차단된다.

## 팀 논리 설계와 구현 후보

이 문서는 패키지 간 데이터 소유권과 참조 관계를 맞추는 설계안이다. 화면 흐름과 세부 정책은 [팀 기능명세서](https://app.notion.com/p/43fc061d38508015b7fbed7085b4188b)에서 관리한다. 실제 DB 스키마의 기준은 병합된 Flyway SQL이다. 회원 테이블은 [V1__create_users.sql](../src/main/resources/db/migration/V1__create_users.sql)에서 생성한다. 이후 번호는 [Flyway 병합 순서](../README.md#flyway-마이그레이션-순서)에 맞춘다.

## 민희 담당 구현 범위

[실제 테이블과 물리 ERD](minhee-storage.md)에 분봉, 실전 원장, 가상 주문, 예약과 알림의 키·제약·복구 조건을 정리했다. 아래는 팀 전체의 논리 설계다. 민희 영역의 실제 키와 자료형은 물리 ERD와 SQL을 따른다.

| 논리 모델 | 현재 구현 |
| --- | --- |
| 시세 | minute_candles |
| orders, order_drafts, order_events | live_orders, live_order_events 및 별도 가상 주문 테이블 |
| executions | live_executions 누계, live_execution_notices 관측, virtual_executions 가상 체결 |
| price_alerts, conditional_orders | alert_watches의 감시 조건과 선택적 모의 예약 |
| notifications | live_order_alerts와 녹화용 alert_notices |

## 팀 논리 ERD

```mermaid
erDiagram
    users ||--o{ social_accounts : authenticates
    users ||--o| user_profiles : has
    users ||--o{ broker_accounts : owns
    broker_accounts ||--o| broker_account_credentials : authenticates
    users ||--o{ watchlists : saves
    sectors |o--o{ stocks : classifies
    stocks ||--o| etf_profiles : tracks
    sectors |o--o{ etf_profiles : classifies
    stock_master_syncs {
        varchar market PK
        date source_date
        timestamptz synced_at
    }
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
    users ||--o{ optional_activity_records : generates
    broker_accounts |o--o{ optional_activity_records : scopes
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
    asset_snapshots ||--o{ asset_snapshot_positions : contains
    stocks o|--o{ asset_snapshot_positions : identifies
    broker_accounts ||--o{ trading_history_days : collects
    trading_history_days ||--o{ broker_order_history : records
    trading_history_days ||--o{ broker_trade_profits : reports
    asset_snapshots ||--o{ cash_flow_windows : starts
    asset_snapshots ||--o| cash_flow_windows : ends
    cash_flow_windows ||--o{ cash_flow_entries : contains
    broker_accounts ||--o{ loss_limit_policies : configures
    loss_limit_policies ||--o{ loss_limit_observations : measures
    broker_accounts ||--o{ holding_snapshots : holds
    stocks ||--o{ holding_snapshots : contains
    users ||--o{ notification_channels : connects
    users ||--o{ ai_usage_logs : consumes
    orders ||--o| trade_reasons : explains
    trade_reasons ||--|{ trade_reason_versions : records
```

## 논리 모델의 테이블과 제약 조건

기본적으로 `id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY`와 `created_at TIMESTAMPTZ NOT NULL DEFAULT now()`를 둔다. [V2 계좌 인증 정보](../src/main/resources/db/migration/V2__create_broker_accounts.sql)는 계좌와 일대일이므로 계좌 FK를 기본 키로 사용한다. 아래 표에서 `?`는 NULL 허용이다. 참조 컬럼은 BIGINT 외래키로 정의하고 조회에 쓰는 외래키에는 인덱스를 둔다. 복합 UNIQUE의 선두 컬럼과 중복되는 인덱스는 피한다.

| 테이블 | 담당 | 주요 컬럼 | 제약과 조회 기준 |
| --- | --- | --- | --- |
| users | 동연 | status, kis_connected_at?, created_at | 내부 회원 ID를 유지한다. 신규 회원은 PENDING이며 가입 완료는 ACTIVE, 신규 탈퇴 요청은 회원과 소셜 연결을 삭제한다. 기존 WITHDRAWN 행은 로그인 거부를 유지한다 |
| user_profiles | 동연 | user_id, nickname, investment_style, interests, registered_at | [V14](../src/main/resources/db/migration/V14__signup_profile_and_consent.sql). 회원 ID가 PK이자 FK이다. 관심 분야는 선택 순서의 text[]다 |
| user_consents | 동연 | user_id, version, kind, accepted, decided_at | 회원·약관 버전·항목 복합 PK. 가입할 때 필수 2건과 선택 3건을 저장한다. 선택 항목은 생략하면 false다 |
| social_accounts | 동연 | provider, provider_user_id, user_id | PK(provider, provider_user_id). user_id는 users.id를 참조한다. 구글은 검증된 sub로 구분하며 이메일로 계정을 합치지 않는다 |
| broker_accounts | 동연 | user_id, broker, is_mock, account_ref, disconnected_at?, history_consent_at? | UNIQUE(user_id, broker, is_mock, account_ref). UNIQUE(user_id, id). 동의 시각이 NULL이면 연결일 전 수집 금지 |
| optional_activity_records | 동연 | user_id, broker_account_id?, source_kinds, record_type, payload, created_at | 회원과 계좌 복합 외래키. 원본과 파생 결과는 출처별로 동의를 확인하고 한 항목이라도 철회하면 해당 행을 삭제한다 |
| asset_snapshots | 동연 | broker_account_id, trading_date, total_assets_krw, net_assets_krw?, deposit_krw, d2_estimated_deposit_krw, holdings_value_krw, purchase_amount_krw, evaluation_pnl_krw, valuation_at?, fetched_at, status, updated_at | UNIQUE(broker_account_id, trading_date). [일별 실전계좌 잔고](#일별-실전계좌-잔고) |
| asset_snapshot_positions | 동연 | asset_snapshot_id, stock_id?, symbol, quantity, average_price_krw, purchase_amount_krw, valuation_price_krw, evaluation_amount_krw, evaluation_pnl_krw | UNIQUE(asset_snapshot_id, symbol). stock_id에 별도 인덱스 |
| trading_history_days | 동연 | broker_account_id, trading_day, fetched_at, checked_at, is_current | 계좌·날짜별 최신 버전 하나. 정정 이전 버전 유지 |
| cash_flow_windows | 동연 | broker_account_id, trading_date, previous_trading_date, start_exclusive, end_inclusive, expected_entries?, checked_at | PK(broker_account_id, trading_date). 당일·직전 계좌 스냅샷 참조 |
| cash_flow_entries | 동연 | broker_account_id, transfer_ref, trading_date, occurred_at, direction, amount_krw | PK(broker_account_id, transfer_ref). 계좌·거래일별 확인 구간 참조 |
| loss_limit_policies | 동연 | broker_account_id, version, limit_krw, changed_at, effective_at | PK(broker_account_id, version). 계좌별 설정 및 변경 예약 |
| loss_limit_observations | 동연 | broker_account_id, observed_at, policy_version, used_loss_krw, basis | PK(broker_account_id, observed_at). 관측 당시 계좌와 한도 버전 참조 |
| broker_order_history | 동연 | day_id, branch, order_no, original_order_no?, ordered_at, symbol, venue?, division?, side, status, quantity, filled_quantity, filled_amount_krw | 버전·지점·주문번호 복합 PK. KRX·NXT·SOR 구분과 내부 주문 구분 코드 보관 |
| broker_trade_profits | 동연 | day_id, symbol, trade_type, loan_date?, buy_amount_krw, sell_amount_krw, realized_profit_krw?, fee_krw?, tax_krw? | 버전·종목·매매 구분·대출일별 고유 |
| broker_account_credentials | 동연 | broker_account_id, account_fingerprint, key_version, nonce, ciphertext | 별도 id 없이 계좌 FK를 PK로 사용한다. UNIQUE(account_fingerprint), UNIQUE(key_version, nonce). 연결 해제 시 삭제한다 |
| sectors | 동연 | code, name | UNIQUE(code). 팀 섹터 분류 |
| etf_profiles | 동연 | stock_id, isin, listing_name, index_name?, multiplier?, asset_type, region, strategy, sector_id?, basis, needs_review, as_of? | [V9](../src/main/resources/db/migration/V9__create_etf_profiles.sql). stock_id는 stocks.id를 참조하는 PK 겸 FK다. sector_id는 sectors.id를 참조한다. |
| stocks | 동연 | market, symbol, isin, name, stock_type, currency, sector_id?, sector_source_symbol?, sector_basis?, sector_needs_review, sector_as_of?, is_active, updated_at | UNIQUE(market, symbol). 상장시장과 6자리 코드를 키로 갱신하며 사라진 종목은 비활성화한다. sector_id는 sectors.id 참조 |
| stock_master_syncs | 동연 | market, source_date, synced_at | market이 PK다. 두 시장의 ZIP 기준일과 마지막 성공 시각을 함께 기록한다 |
| watchlists | 동연 | user_id, stock_id | 관심 종목 한 건당 한 행. PRIMARY KEY(user_id, stock_id) |
| orders | 민희 | broker_account_id, stock_id, client_order_id, side, order_type, quantity, limit_price?, status, broker_order_no?, draft_id?, conditional_order_id?, source, fee?, tax? | UNIQUE(broker_account_id, client_order_id). 계좌와 생성 시각으로 조회 |
| executions | 민희 | order_id, broker_execution_id, quantity, price, executed_at, fee?, tax? | UNIQUE(order_id, broker_execution_id). 부분 체결마다 한 행. 증권사 체결 식별자 범위는 연동 시 검증 |
| price_alerts | 민희 | user_id, stock_id?, scope, direction, target_price?, drop_percent?, enabled | 가격 또는 하락률 중 하나를 지정. 보유 전체 조건은 stock_id 없이 신규 매수도 포함한다. 활성 조건은 stock_id로 조회 |
| notifications | 민희 | user_id, order_id?, execution_id?, price_alert_id?, type, message, read_at? | 주문 거부·체결·가격 중 유형에 맞는 원본 하나만 연결. 수신자와 원본 소유자가 같은지 검증. (user_id, created_at) 인덱스 |
| workspaces | 명준 | user_id, name, layout JSONB | 사용자별 복수 탭 허용. layout의 형식과 크기를 저장 전에 검증 |
| 선택 기록 수집기 | 동연 | `optional_activity_records`에 적용할 입력 계약 | 허용한 필드와 해당하는 모든 동의 항목을 표시한다. 수집기 구현은 별도다 |

## 종목 마스터

[V3](../src/main/resources/db/migration/V3__create_stock_catalog.sql)는 V2 다음에 적용한다. `stocks.market`은 상장시장(KOSPI/KOSDAQ)이며 시세·주문 시장(KRX/NXT/통합)과 구분한다. 기존 주문·관심 종목·잔고는 비활성화한 종목의 ID로도 이력을 참조할 수 있다. 같은 상장시장과 코드로 다시 등장하면 ID를 유지한다. 시장이 바뀌면 새 행을 만들고 이전 시장의 행을 비활성화한다.

`stock_master_syncs`에는 성공한 시장별 최신 상태만 저장한다. 갱신 트랜잭션 중에만 쓰는 임시 테이블 `stock_stage`는 이력 테이블이 아니다. [분류 기준과 갱신 실패 처리](stocks.md)를 참고한다.

### ETF 분류

ETF의 `stocks.sector_id`는 V3 제약에 따라 비워 둔다. [분류표](stocks.md#etf-분류표)의 코드·ISIN·종목명이 일치하고 단일 산업이 명확한 주식형 ETF에만 `etf_profiles.sector_id`를 채운다. 검색 API는 일반 종목과 ETF의 섹터를 같은 `sector` 필드로 반환한다.

마스터 갱신 시 활성 ETF의 프로필을 같은 트랜잭션에서 갱신한다. 분류표와 불일치하면 `UNMAPPED`로 덮어써서 이전 매핑을 제거한다. 같은 시장·코드가 다른 유형의 활성 종목에 재사용되면 마스터 갱신과 ETF 단독 동기화 모두 기존 프로필을 삭제한다. 비활성 ETF의 프로필은 유지하고 검색에서 제외한다.

배포 전 로컬에서 ETF 시험용 V4를 적용했다면 이 브랜치의 분봉 V4와 이력이 달라진다. 기존 DB를 보존하고 새 개발 DB 또는 빈 스키마에서 [Flyway 적용 순서](../README.md#flyway-마이그레이션-순서)를 따른다.

## 추가 설계 대상

아래는 구현 후보이며 Flyway 번호를 선점하지 않는다. 담당은 기존 도메인 기준 제안이다.

| 테이블 | 담당 | 주요 컬럼 | 제약과 동작 |
| --- | --- | --- | --- |
| user_settings | 동연 | user_id, onboarding_step, automation_paused, trading_locked_at? | UNIQUE(user_id). 마지막 완료 단계와 잠금 상태를 복원한다 |
| order_limits | 동연·민희 | broker_account_id, kind, limit_value, effective_at | 계좌·항목·적용 시각으로 현재 한도와 변경 예정값을 구분한다 |
| order_drafts | 민희 | broker_account_id, stock_id, side, quantity, order_type, limit_price?, expires_at, version | 수정 시 버전을 증가시키고 제출 시 현재 버전과 만료 확인 |
| conditional_orders | 민희 | broker_account_id, stock_id, side, direction, trigger_price, limit_price, quantity, expires_at, status, confirmed_at | 사용자 확인 후 지정가만 저장. 조건과 주문값은 변경 불가. 만료 후 재개 금지 |
| order_events | 민희 | order_id?, draft_id?, event_type, result_code, occurred_at | 주문 또는 초안 참조 필수. 제출 전 검사·접수 불명·정정·취소·체결을 시간순으로 기록 |
| holding_snapshots | 동연 | broker_account_id, stock_id, quantity, average_price, as_of | UNIQUE(broker_account_id, stock_id). 최신 감시용 잔고이며 주문 직전에는 다시 조회 |
| notification_channels | 동연 | user_id, channel_type, destination_ref, verified_at?, revoked_at? | 발송 대상은 보호된 저장소의 참조값으로 관리. 해제된 대상은 전송 제외 |
| ai_usage_logs | 공통 | user_id, request_id, model, cost, currency, latency_ms, outcome | UNIQUE(user_id, request_id). 사용량만 기록하고 질문·도구 결과 원문은 제외 |
| trade_reasons | 동연 | id, order_id | UUID PK, UNIQUE(order_id). 매수 원주문당 선택 입력 |
| trade_reason_versions | 동연 | reason_id, version, goal?, tags, memo?, saved_at | 기록·버전 복합 PK. 본문은 최대 300자이며 변경한 내용 전체를 저장 |

- 앱 주문에는 draft_id, 조건 주문에는 conditional_order_id를 각각 UNIQUE로 두고 외부 주문은 두 값 모두 비운다. 주문 출처를 APP, CONDITIONAL, EXTERNAL로 구분한다. 주문의 최종 수수료·세금은 체결 합계와 중복 집계하지 않는다.
- 예약은 한 트랜잭션에서 상태를 조건부로 바꾸고 주문을 생성한다. 한도, 계좌 활성 상태, 시세 신선도, 자동 실행 중지를 전송 전에 재검사한다. 접수 불명 주문은 자동 재전송하지 않는다.
- 선택 자료는 `optional_activity_records`에서 주문 원장과 분리한다. 이번 변경은 동의와 삭제를 처리하며 수집기를 실행하지 않는다. [계좌·기록 관리](account-privacy.md)를 따른다.
- V28의 `check_optional_activity`는 Google 프로필이 PostgreSQL 연결마다 설정하는 `stock.terms_version`과 일치하는 동의만 인정한다. 설정이 없거나 비어 있으면 기록을 거부한다. 수집기는 [해당 버전](google-login.md#운영-가입과-약관-버전)의 모든 출처 항목에 동의한 이후의 자료만 저장할 수 있다.
- 계좌를 해제하면 그 계좌의 예약과 감시를 중단한다. 감시용 잔고는 더 이상 사용하지 않는다. 회원 전체와 개별 계좌의 범위가 섞이지 않도록 한다.

## 기능 구현 시 지킬 사항

- [V13](../src/main/resources/db/migration/V13__split_social_accounts.sql)은 기존 회원의 제공자와 식별자를 내부 회원 ID와 함께 옮긴 뒤 users의 두 컬럼을 제거한다. V1과 V2 및 기존 계좌 FK를 유지한다. V1에는 가입 완료 근거가 없으므로 기존 회원도 PENDING으로 시작한다.
- 이전 애플리케이션이 users의 제공자 컬럼에 의존하므로 구버전 쓰기를 중지하고 백업한 뒤 적용한다. 적용 전후 회원 수와 이전한 연결 수, 계좌 소유자를 확인한다. [로그인 브랜치 실행 조건](google-login.md)을 먼저 확인한다.

- 테이블명은 복수형, 컬럼명은 snake_case로 쓴다. 시각은 TIMESTAMPTZ, 금액은 NUMERIC과 Java BigDecimal을 쓴다. 수량과 가격은 양수로 제한한다. 상태는 VARCHAR와 CHECK로 허용값을 명시한다.
  - 주문 가격을 정수 원 단위로 저장하는 경우에는 BIGINT를 쓴다. 주문 수량도 BIGINT로 저장한다.
- `orders`의 소유자는 연결 계좌에서 결정한다. 중복 요청은 같은 client_order_id로 조회하고, 다른 내용으로 재사용하면 409를 반환한다. 증권사 응답이 끊기면 접수 여부를 확인하기 전까지 재주문하지 않는다. 사용자 계좌 해제 시 주문·체결 기록도 삭제한다.
- `users.kis_connected_at`은 화면 표시용이다. 계좌 연결·해제 시 활성 계좌와 함께 갱신한다. 주문 전에는 해당 계좌의 소유권과 활성 상태를 다시 확인한다.
- 한투 개인 키는 본인 로컬 개발 환경에서만 사용한다. 앱키, 시크릿, 토큰, 계좌번호 원문을 DB·로그·알림·화면 배치에 기록하지 않는다. 공용 서버 연동은 별도 검토가 필요하다.
- 현재가와 호가는 영구 저장 대상에서 제외한다. 구독이나 캐시를 구현할 때 사용자별로 분리한다.
