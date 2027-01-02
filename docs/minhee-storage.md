# 시세·주문·체결·알림 저장 구조

[팀 논리 설계](database.md)의 민희 담당 영역을 PostgreSQL에 구현한 물리 ERD다. 스키마 변경 기준은 [Flyway SQL](../src/main/resources/db/migration)이다. 주문 금액과 수량은 원·주 단위 정수로 저장한다. 종목 단축코드는 앞자리 0을 유지하는 영문 대문자·숫자 6자리 문자열이다. 코드 형식만으로 거래 가능 여부를 판정하지 않는다.

## 실전 주문과 시세

```mermaid
erDiagram
    users ||--o{ live_orders : owns
    broker_accounts ||--o{ live_orders : receives
    users ||--o{ live_buy_limits : sets
    live_buy_limits ||--o{ live_buy_blocks : blocks
    live_buy_limits ||--o{ live_trading_permissions : requires
    broker_accounts ||--o{ live_trading_permissions : scopes
    live_trading_permissions ||--o{ live_symbol_limits : permits
    live_trading_permissions {
        bigint user_id PK,FK
        bigint account_id PK,FK
        date trading_day PK,FK
        boolean locked
    }
    live_symbol_limits {
        bigint user_id PK,FK
        bigint account_id PK,FK
        date trading_day PK,FK
        string symbol PK
        bigint max_quantity
    }
    live_buy_limits {
        bigint user_id PK,FK
        date trading_day PK
        bigint per_order
        bigint daily_amount
        bigint daily_orders
        boolean loss_limit_reached
    }
    live_buy_blocks {
        bigint user_id PK,FK
        date trading_day PK,FK
        varchar symbol PK
    }
    live_orders |o--o{ live_orders : changes
    live_orders ||--o{ live_order_events : records
    live_orders ||--o{ live_execution_notices : observes
    live_orders ||--o{ live_pending_notices : stages
    live_orders ||--o{ live_executions : reconciles
    live_orders ||--o{ live_order_alerts : notifies
    live_orders {
        uuid id PK
        bigint user_id FK
        bigint account_id FK
        uuid client_order_id
        date trading_day
        string symbol
        string side
        bigint quantity
        string action_kind
        uuid original_id FK
        bigint estimated_price
        decimal projected_weight_percent
        bigint market_risk_price
        bigint limit_price
        string state
        string broker_branch
        string broker_order_no
    }
    live_order_events {
        bigint id PK
        uuid order_id FK
        varchar event_type
        timestamptz recorded_at
    }
    live_pending_notices {
        uuid candidate_id FK
        string broker_branch
        string broker_order_no
        varchar receipt_code
        varchar event_type
        time notice_time
        bigint quantity
        bigint price
    }
    live_execution_notices {
        uuid order_id PK,FK
        bigint sequence_no PK
        varchar receipt_code
        varchar event_type
        time notice_time
        bigint quantity
        bigint price
    }
    live_executions {
        uuid order_id PK,FK
        bigint sequence_no PK
        bigint filled
        bigint remaining
        bigint canceled
        bigint rejected
        string state
        string alert_kind
        timestamptz delivered_at
    }
    live_order_alerts {
        bigint id PK
        uuid order_id FK
        string kind
        bigint cumulative
        timestamptz read_at
    }
    minute_candles {
        string symbol PK
        string venue PK
        date trading_day PK
        time minute_start PK
        bigint open_price
        bigint high_price
        bigint low_price
        bigint close_price
        bigint volume
        string state
    }
```

| 대상 | 저장·복구 규칙 |
| --- | --- |
| 분봉 V4 | 종목·시장·거래일·분 단위 OHLCV. KRX, NXT, 통합을 구분한다. 진행 중 봉과 확정 봉을 구분한다. |
| 주문 V5 | 초안부터 한 행을 사용한다. 계좌별 client_order_id와 계좌·거래일·지점·한투 주문번호 조합이 각각 유일하다. 제출 선점과 결과는 live_order_events에 남긴다. |
| 매수 한도 V5 | 사용자·거래일 단위로 잠가 여러 계좌의 동시 매수를 검사한다. 초안과 거절을 제외한 건은 취소 후에도 당일 매수 총액과 횟수에 보수적으로 포함한다. |
| 체결 V6·V16 | 접수번호보다 먼저 온 통보는 live_pending_notices에 보관한다. 주문과 지점·주문번호가 일치한 관측만 live_execution_notices에 기록한다. 계좌·거래일별 조회 누계는 live_executions에 순서대로 저장한다. 예를 들어 3주, 3주, 10주가 오면 누계 3주와 10주만 기록한다. 합산하면 안 된다. 개별 체결 단가·시각을 추정하지 않는다. |
| 실전 알림 V5·V6 | 거절·체결 알림과 원장 변경을 함께 커밋한다. 주문·유형·누계로 중복을 막는다. 읽음 시각과 내부 이벤트 전달 시각은 독립적이다. 외부 발송 성공을 의미하지 않는다. |
| 계좌 참조 V8 | users, broker_accounts는 계좌 모듈 소유다. 신규 주문의 소유자·실전 여부·연결 상태를 검사한다. 연결 해제 뒤에도 기존 주문의 결과는 기록할 수 있다. |
| 주문 변경 V10 | 기존 주문은 LIMIT다. MARKET과 시장가 정정은 market_risk_price에 한도 평가 단가를 저장한다. REVISE와 CANCEL은 같은 회원·계좌·거래일·종목·방향의 원주문을 참조한다. 같은 원주문에 SUBMITTING 또는 UNKNOWN인 변경은 최대 한 건이다. |
| [초안 V11](live-order-preview.md) | 예상 단가와 비중을 초안 생성 시점에 저장한다. 기존 행에는 임의의 예상값을 채우지 않는다. |
| [거래 권한 V12](live-order-guard.md) | 사용자와 거래일의 매수 한도를 먼저 확인한다. 계좌별 허가와 종목별 수량 상한은 별도로 설정하며 이전 주문을 근거로 생성하지 않는다. |

접수 성공은 OPEN이다. 이후 확정 누계가 증가하면 PARTIALLY_FILLED 또는 FILLED가 된다. 전송 결과를 모르면 SUBMITTING 또는 UNKNOWN을 유지한다. 응답이 없다는 이유로 다시 주문하지 않는다. 한투 번호가 없는 미확정 주문은 별도 대조가 필요하다.

JdbcLiveOrderJournal과 JdbcLiveInbox는 demo 외 프로필에서 사용한다. ExecutionRecovery.jdbc는 서버가 권한을 확인한 계좌·거래일과 조회 함수를 전달받아 실행한다. 이 변경은 한투 전송이나 주기 조회를 시작하지 않는다. 실전 주문 알림함은 아래 경로에서 커밋된 기록을 읽는다.

### 실전 체결·거부 알림

`local` 프로필에서 `prod`, `demo`, `mock-orders`가 모두 꺼져 있어야 한다. 주문 전송이 비활성화된 경우에도 로그인과 필수 동의를 마친 회원은 본인에게 연결된 실전계좌의 기록을 확인할 수 있다. 기본 경로는 `/api/accounts/{accountId}/live-notifications`다.

- 기본 경로에 `GET`을 보내면 `data`에 최신 100건을 반환한다. 이전 페이지는 `?before={가장 작은 id}`로 조회한다.
- `GET /stream?after={마지막 id}`는 그 다음부터 오름차순으로 SSE `live-notification`을 보낸다. 최초 목록을 표시한 후 가장 큰 ID를 전달한다. 빈 목록은 0을 쓴다. 커서를 생략하면 처음부터 재생한다. 자동 재접속 시 `Last-Event-ID` 헤더가 우선한다. 클라이언트는 계좌별로 ID를 저장하고 같은 ID를 한 번만 표시한다.
- `POST /{id}/read`에는 `X-CSRF-TOKEN`이 필요하다. 204 응답 후 재요청해도 최초 읽음 시각이 유지된다.
- 목록 항목과 SSE 데이터에는 `id`, `orderId`, `symbol`, `kind`, `cumulative`, `createdAt`, `readAt`이 있다. `FILL`은 누적 체결량, `REJECTION`은 누적 거부량이다. 접수 전 차단과 즉시 거부의 누계는 0이다. 조회와 전송으로는 읽음 처리되지 않는다.

스트림은 약 1초마다 커밋된 알림을 조회하며 각 전송 직전 로그인과 연결 상태를 다시 확인한다. 로그인 교체나 계좌 연결 해제 시 전송을 종료한다. 서버당 최대 64개 연결을 허용한다. 운영 기본 연결 제한은 30분이고 로컬은 5분이다. [SSE 재연결 규칙](krx-live-frontend.md#sse와-재연결)을 따른다. 개인 체결통보가 활성화된 경우 구독을 연결하며 주문을 전송하지 않는다.

## 녹화 시연과 조건부 예약

```mermaid
erDiagram
    virtual_orders ||--o{ virtual_executions : fills
    virtual_orders ||--o{ virtual_order_events : records
    alert_watches |o--o| alert_notices : triggers
    alert_watches {
        uuid id PK
        bigint user_id
        bigint scope_id
        uuid room_id
        string audience
        date trading_day
        string symbol
        string venue
        string condition
        uuid order_id UK
        string side
        bigint limit_price
        bigint quantity
        string status
    }
    alert_notices {
        uuid id PK
        uuid alert_id FK
        uuid order_id
        string execution_id
        string kind
        timestamptz event_at
        timestamptz read_at
    }
```

- [가상 주문](../src/main/resources/db/order/virtual_orders.sql)은 독립된 녹화 스키마 V1에 저장한다. 재시작하면 새 가상 계좌가 생긴다. 이전 잔액과 미체결을 새 계좌로 이월하지 않는다.
- 감시·알림 SQL은 V7이며 녹화 스키마에서는 같은 SQL을 V2로 패키징한다. 사용자·시세 구독 범위·녹화 식별자·대상·거래일로 분리한다. WTS는 녹화 파일 내용이 같으면 감시 상태와 읽음 시각을 복원한다.
- 가격 알림은 조건당 한 번만 기록한다. 가상 체결·거절은 주문 키와 체결 식별자로 중복을 막는다. 예약 시점에는 가상 주문 행이 없을 수 있어 order_id는 연관 키다.
- 예약 가능한 모의 방은 조건이 맞으면 ACTIVE에서 TRIGGERED로 변경하고 가격 알림까지 한 번에 커밋한 뒤 가상 주문을 시도한다. 복원 시 기존 키로 결과만 조회한다. 접수 여부가 불명확하면 재전송하지 않는다. 기존 가상 계좌 식별자를 유지해야 같은 예약을 찾을 수 있다.
- [공유 WTS](replay-wts.md)는 관찰 전용이다. 가격 감시와 수동 가상 주문을 지원하며 조건부 자동 주문 요청은 거절한다. 한투 실전 자동 주문 경로는 없다.

## 적용 순서

기본 스키마는 로그인 V1 → 계좌 V2 → 종목 V3 → 분봉·원장·알림·소유권 V4~V8 → [ETF V9](../src/main/resources/db/migration/V9__create_etf_profiles.sql) → 주문 변경·초안·거래 권한 V10~V12 → 회원 로그인·가입 V13~V14 → [정정·취소 전 누계 V15](live-receipt-recovery.md) → [접수 전 체결통보 V16](kis-executions.md) 순으로 적용한다.

**기존 DB에 적용하기 전** Flyway 이력에서 V9의 설명과 체크섬을 확인한다. 이전 실험용 주문 SQL이 V9~V11로 적용된 DB는 이 통합본과 버전이 겹친다. 해당 DB는 그대로 보존하고 새 DB 또는 빈 스키마를 사용한다. 이번 [검증](after27-integration.md)은 신규 설치와 V8 → ETF V9 → V12 경로를 다룬다.

V12는 V2의 계좌 테이블과 V8의 소유권 검사 함수가 필요하다. `demo` 프로필은 별도 `wts_replay` 스키마와 `db/replay` 이력을 사용한다.
