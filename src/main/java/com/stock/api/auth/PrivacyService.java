package com.stock.api.auth;

import com.stock.api.common.exception.AccessDenied;
import com.stock.api.kis.KisProfiles;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile(KisProfiles.MEMBER_ACCOUNT)
@Transactional
class PrivacyService {
    private final JdbcTemplate db;
    private final BrokerAccountService accounts;
    private final KisAccountResolver resolver;
    private final ApplicationEventPublisher events;
    private final SignupTerms terms;

    PrivacyService(JdbcTemplate db, BrokerAccountService accounts, KisAccountResolver resolver,
                   ApplicationEventPublisher events, SignupTerms terms) {
        this.terms = terms;
        this.db = db;
        this.accounts = accounts;
        this.resolver = resolver;
        this.events = events;
    }

    enum Choice { views, acts, asks }

    record Notice(String confirmation, String message) {
        void check(String supplied) {
            if (!confirmation.equals(supplied)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    static final Notice DISCONNECT = new Notice("disconnect-v1",
            "앱키와 연결 계좌의 주문·체결, 매수 이유, 자산·분석 기록을 즉시 삭제합니다. 다시 연결해도 복구되지 않습니다. 한투 계좌와 이미 접수된 주문은 그대로 유지됩니다.");
    static final Notice WITHDRAW = new Notice("withdraw-v1",
            "모든 세션을 종료하고 회원 정보와 모든 계좌의 서비스 기록을 즉시 삭제합니다. 재가입해도 복구되지 않습니다. 한투에 접수된 주문은 취소되지 않습니다.");
    static final Notice HISTORY = new Notice("history-v1",
            "연결일 이전의 거래 수집을 중단하고 해당 주문·손익 수집 기록을 즉시 삭제합니다. 다시 동의하면 한투에서 새로 조회합니다.");

    static Notice revoke(Choice kind) {
        String label = switch (kind) {
            case views -> "종목 열람";
            case acts -> "주문 행동";
            case asks -> "AI 질문";
        };
        return new Notice("revoke-" + kind + "-v1", label +
                " 수집을 중단하고 해당 기록과 이를 사용한 분석 결과를 즉시 삭제합니다. 복구할 수 없습니다. 거래 내역과 직접 작성한 매수 이유는 유지됩니다.");
    }

    record ChoiceState(boolean accepted, Notice revoke) {}
    record AccountState(long accountId, boolean importPastYear) {}
    record Settings(Map<Choice, ChoiceState> consents, List<AccountState> accounts,
                    Notice disconnect, Notice withdraw, Notice revokeHistory) {}

    @Transactional(readOnly = true)
    public Settings settings(long user) {
        var choices = new LinkedHashMap<Choice, ChoiceState>();
        for (Choice kind : Choice.values()) choices.put(kind, new ChoiceState(false, revoke(kind)));
        db.query("""
                SELECT kind, accepted FROM user_consents
                WHERE user_id = ? AND version = ? AND kind IN ('views','acts','asks')
                """, rs -> {
            var kind = Choice.valueOf(rs.getString(1));
            choices.put(kind, new ChoiceState(rs.getBoolean(2), revoke(kind)));
        }, user, terms.version());
        var linked = db.query("""
                SELECT a.id, a.history_consent_at IS NOT NULL FROM broker_accounts a
                JOIN broker_account_credentials c ON c.broker_account_id = a.id
                WHERE a.user_id = ? AND a.broker = 'KIS' AND NOT a.is_mock AND a.disconnected_at IS NULL
                ORDER BY a.id
                """, (rs, i) -> new AccountState(rs.getLong(1), rs.getBoolean(2)), user);
        return new Settings(choices, linked, DISCONNECT, WITHDRAW, HISTORY);
    }

    private void lockMember(long user) {
        if (db.queryForList("SELECT id FROM users WHERE id = ? AND status = 'ACTIVE' FOR UPDATE",
                Long.class, user).isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    public void changeChoice(long user, Choice kind, boolean accepted) {
        lockMember(user);
        db.update("""
                INSERT INTO user_consents(user_id, version, kind, accepted, decided_at)
                VALUES (?, ?, ?, ?, clock_timestamp())
                ON CONFLICT (user_id, version, kind) DO UPDATE
                SET accepted = excluded.accepted, decided_at = excluded.decided_at
                WHERE user_consents.accepted <> excluded.accepted
                """, user, terms.version(), kind.name(), accepted);
        if (!accepted) {
            db.update("DELETE FROM optional_activity_records WHERE user_id = ? AND ? = ANY(source_kinds)",
                    user, kind.name());
        }
    }

    public void history(long user, long account, boolean accepted) {
        lockMember(user);
        var scope = resolver.historyScope(new KisAccountResolver.Binding(user, account), true);
        if (accepted) {
            db.update("UPDATE broker_accounts SET history_consent_at = now() WHERE id = ? AND history_consent_at IS NULL", account);
        } else {
            db.update("UPDATE broker_accounts SET history_consent_at = NULL WHERE id = ?", account);
            db.update("DELETE FROM trading_history_days WHERE broker_account_id = ? AND trading_day < ?",
                    account, scope.linkedOn());
        }
    }

    public void disconnect(long user, long account) {
        lockMember(user);
        accounts.disconnect(user, account);
        eraseAccount(user, account, true);
    }

    public void withdraw(AccountSession member) {
        if (!member.consented()) throw new AccessDenied(AccessDenied.Reason.CONSENT_REQUIRED);
        long user = member.userId();
        lockMember(user);
        // Include old suspended connections. Replay rooms have independent identifiers and no users FK.
        for (long account : db.queryForList("SELECT id FROM broker_accounts WHERE user_id = ? ORDER BY id FOR UPDATE",
                Long.class, user)) {
            eraseAccount(user, account, false);
            events.publishEvent(new BrokerAccountService.AccountRemoved(account));
        }
        db.update("DELETE FROM live_buy_blocks WHERE user_id = ?", user);
        db.update("DELETE FROM live_buy_limits WHERE user_id = ?", user);
        db.update("DELETE FROM users WHERE id = ?", user);
        events.publishEvent(new BrokerAccountService.ConnectionsChanged(user));
        events.publishEvent(new MemberSessions.Withdrawn(user));
    }

    // V22, V24, V26 and V27 live on separate PR branches. Never query a replay schema.
    private boolean installed(String table) {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT to_regclass(quote_ident(current_schema()) || '.' || ?) IS NOT NULL", Boolean.class, table));
    }

    private void eraseAccount(long user, long account, boolean keepMember) {
        // Lock existing claims before deleting children. The account row is already locked.
        var states = db.queryForList("SELECT state FROM live_orders WHERE account_id = ? FOR UPDATE", String.class, account);
        if (states.contains("SUBMITTING")) throw new ResponseStatusException(HttpStatus.CONFLICT);
        // Keep the same remaining member budget as JdbcLiveOrderJournal.limits, without the account ledger.
        if (keepMember) {
            db.update("""
                    UPDATE live_buy_limits l SET charged_amount = l.charged_amount + used.amount,
                        charged_orders = l.charged_orders + used.orders
                    FROM (
                        SELECT trading_day, sum(coalesce(limit_price, market_risk_price)::numeric * quantity) AS amount,
                               count(*) AS orders
                        FROM live_orders WHERE user_id = ? AND account_id = ? AND side = 'BUY'
                            AND action_kind <> 'CANCEL' AND state NOT IN ('DRAFT','REJECTED')
                            AND trading_day = (now() AT TIME ZONE 'Asia/Seoul')::date
                        GROUP BY trading_day
                    ) used WHERE l.user_id = ? AND l.trading_day = used.trading_day
                    """, user, account, user);
        }
        if (installed("live_receipt_cancels")) {
            var cancels = db.queryForList("SELECT state FROM live_receipt_cancels WHERE account_id = ? FOR UPDATE",
                    String.class, account);
            if (cancels.contains("SUBMITTING")) throw new ResponseStatusException(HttpStatus.CONFLICT);
            db.update("DELETE FROM live_receipt_cancels WHERE account_id = ?", account);
        }
        if (installed("trade_reasons")) {
            db.update("DELETE FROM trade_reasons WHERE order_id IN (SELECT id FROM live_orders WHERE account_id = ?)", account);
        }
        for (String table : List.of("live_order_alerts", "live_execution_notices", "live_executions", "live_order_events")) {
            db.update("DELETE FROM " + table + " WHERE order_id IN (SELECT id FROM live_orders WHERE account_id = ?)", account);
        }
        db.update("DELETE FROM live_orders WHERE account_id = ?", account);
        db.update("DELETE FROM live_trading_permissions WHERE account_id = ?", account);
        db.update("DELETE FROM trading_history_days WHERE broker_account_id = ?", account);
        if (installed("loss_limit_policies")) {
            db.update("DELETE FROM loss_limit_observations WHERE broker_account_id = ?", account);
            db.update("DELETE FROM loss_limit_policies WHERE broker_account_id = ?", account);
        }
        if (installed("cash_flow_windows")) {
            db.update("DELETE FROM cash_flow_windows WHERE broker_account_id = ?", account);
        }
        db.update("""
                DELETE FROM asset_snapshot_positions WHERE asset_snapshot_id IN
                    (SELECT id FROM asset_snapshots WHERE broker_account_id = ?)
                """, account);
        db.update("DELETE FROM asset_snapshots WHERE broker_account_id = ?", account);
        db.update("DELETE FROM broker_account_credentials WHERE broker_account_id = ?", account);
        if (db.update("DELETE FROM broker_accounts WHERE user_id = ? AND id = ?", user, account) != 1) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }
}
