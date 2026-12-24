# 데이터베이스 설계 초안

이 문서는 기능별 SQL을 작성하기 전에 맞출 기준이다. 현재 브랜치에서는 테이블을 생성하지 않는다. `V1__create_users.sql`은 로그인 작업에서 관리한다. 이후 번호는 [Flyway 병합 순서](../README.md#flyway-마이그레이션-순서)에 맞춘다.

```mermaid
erDiagram
    users ||--o{ broker_accounts : owns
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
```

## 테이블과 제약 조건

모든 테이블은 `id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY`와 `created_at TIMESTAMPTZ NOT NULL DEFAULT now()`를 둔다. 아래 표에서 `?`는 NULL 허용이다. 참조 컬럼은 BIGINT 외래키로 정의하고 조회에 쓰는 외래키에는 인덱스를 둔다. 복합 UNIQUE의 선두 컬럼과 중복되는 인덱스는 피한다.

| 테이블 | 담당 | 주요 컬럼 | 제약과 조회 기준 |
| --- | --- | --- | --- |
| users | 동연 | provider, provider_user_id, kis_connected_at? | UNIQUE(provider, provider_user_id). 이메일로 계정을 합치지 않는다 |
| broker_accounts | 동연 | user_id, broker, is_mock, account_ref, disconnected_at? | UNIQUE(user_id, broker, is_mock, account_ref). account_ref는 원문과 무관한 내부 식별자 |
| stocks | 동연 | market, symbol, name, currency | UNIQUE(market, symbol). 종목 코드의 앞자리 0을 보존한다 |
| watchlists | 동연 | user_id, stock_id | 관심 종목 한 건당 한 행. UNIQUE(user_id, stock_id) |
| orders | 민희 | broker_account_id, stock_id, client_order_id, side, order_type, quantity, limit_price?, status, broker_order_no?, scheduled_at? | UNIQUE(broker_account_id, client_order_id). 계좌와 생성 시각으로 조회 |
| executions | 민희 | order_id, broker_execution_id, quantity, price, executed_at | UNIQUE(order_id, broker_execution_id). 부분 체결마다 한 행. 증권사 체결 식별자 범위는 연동 시 검증 |
| price_alerts | 민희 | user_id, stock_id, direction, target_price, enabled | 방향은 ABOVE 또는 BELOW. 활성 조건은 stock_id로 조회 |
| notifications | 민희 | user_id, execution_id?, price_alert_id?, message, read_at? | 체결 또는 가격 조건 중 하나만 연결. 수신자와 원본 소유자가 같은지 검증. (user_id, created_at) 인덱스 |
| workspaces | 명준 | user_id, name, layout JSONB | 사용자별 복수 탭 허용. layout의 형식과 크기를 저장 전에 검증 |
| activity_logs | 동연 | user_id, event_type, metadata JSONB | (user_id, created_at) 인덱스. 허용한 필드만 기록 |

## 기능 구현 시 지킬 사항

- 테이블명은 복수형, 컬럼명은 snake_case로 쓴다. 시각은 TIMESTAMPTZ, 금액은 NUMERIC과 Java BigDecimal을 쓴다. 수량과 가격은 양수로 제한한다. 상태는 VARCHAR와 CHECK로 허용값을 명시한다.
- `orders`의 소유자는 연결 계좌에서 결정한다. 중복 요청은 같은 client_order_id로 조회하고, 다른 내용으로 재사용하면 409를 반환한다. 증권사 응답이 끊기면 접수 여부를 확인하기 전까지 재주문하지 않는다. 계좌 연결을 끊어도 주문·체결 기록은 연쇄 삭제하지 않는다.
- `users.kis_connected_at`은 화면 표시용이다. 계좌 연결·해제 시 활성 계좌와 함께 갱신한다. 주문 전에는 해당 계좌의 소유권과 활성 상태를 다시 확인한다.
- 한투 개인 키는 본인 로컬 개발 환경에서만 사용한다. 앱키, 시크릿, 토큰, 계좌번호 원문을 DB·로그·알림·화면 배치에 기록하지 않는다. 공용 서버 연동은 별도 검토가 필요하다.
- 현재가와 호가는 영구 저장 대상에서 제외한다. 구독이나 캐시를 구현할 때 사용자별로 분리한다.
