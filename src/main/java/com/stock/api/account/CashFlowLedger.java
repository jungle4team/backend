package com.stock.api.account;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.KisProfiles;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Profile(KisProfiles.ACCOUNT)
public class CashFlowLedger {
    public enum Direction { DEPOSIT, WITHDRAWAL }
    public record Entry(String transferRef, Instant occurredAt, Direction direction, BigDecimal amountKrw) {}
    public record Statement(LocalDate previousDay, LocalDate day, Instant startExclusive, Instant endInclusive,
                            Instant checkedAt, Integer expectedEntries, List<Entry> entries) {
        public Statement {
            entries = List.copyOf(entries);
            for (var entry : entries) {
                if (!entry.occurredAt().isAfter(startExclusive) || entry.occurredAt().isAfter(endInclusive)
                        || entry.amountKrw().signum() <= 0 || entry.amountKrw().stripTrailingZeros().scale() > 4)
                    throw new IllegalArgumentException("Invalid cash flow entry");
            }
        }
    }

    public enum CashFlowStatus { VERIFIED, UNVERIFIED }
    public record CashFlow(CashFlowStatus status,
                           @Schema(nullable = true) BigDecimal depositsKrw,
                           @Schema(nullable = true) BigDecimal withdrawalsKrw,
                           @Schema(nullable = true) BigDecimal netFlowKrw) {
        static CashFlow unverified() {
            return new CashFlow(CashFlowStatus.UNVERIFIED, null, null, null);
        }
    }
    record Window(LocalDate previousDay, CashFlow totals) {}

    private final JdbcTemplate db;
    private final KisAccountResolver accounts;

    CashFlowLedger(JdbcTemplate db, KisAccountResolver accounts) {
        this.db = db;
        this.accounts = accounts;
    }

    /**
     * 신뢰할 수 있는 수집기가 계좌별 입출금 명세를 넘기는 내부 경로다.
     * 전체 구간을 확인하지 못했으면 expectedEntries를 null로 둔다. 예수금 차이로 만들지 않는다.
     */
    @Transactional
    public void save(Binding owner, Statement statement) {
        accounts.lockHistoryOwner(owner);
        int updated = db.update("""
                INSERT INTO cash_flow_windows (broker_account_id, trading_date, previous_trading_date,
                    start_exclusive, end_inclusive, checked_at, expected_entries)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (broker_account_id, trading_date) DO UPDATE SET
                    previous_trading_date=excluded.previous_trading_date, start_exclusive=excluded.start_exclusive,
                    end_inclusive=excluded.end_inclusive, checked_at=excluded.checked_at,
                    expected_entries=excluded.expected_entries
                WHERE cash_flow_windows.checked_at < excluded.checked_at
                """, owner.accountId(), statement.day(), statement.previousDay(),
                statement.startExclusive().atOffset(ZoneOffset.UTC), statement.endInclusive().atOffset(ZoneOffset.UTC),
                statement.checkedAt().atOffset(ZoneOffset.UTC), statement.expectedEntries());
        if (updated == 0) return;
        db.update("DELETE FROM cash_flow_entries WHERE broker_account_id=? AND trading_date=?",
                owner.accountId(), statement.day());
        if (!statement.entries().isEmpty()) db.batchUpdate("""
                INSERT INTO cash_flow_entries (broker_account_id, trading_date, transfer_ref,
                                               occurred_at, direction, amount_krw)
                VALUES (?, ?, ?, ?, ?, ?)
                """, statement.entries().stream().map(entry -> new Object[] {
                owner.accountId(), statement.day(), entry.transferRef(), entry.occurredAt().atOffset(ZoneOffset.UTC),
                entry.direction().name(), entry.amountKrw()
        }).toList());
    }

    /** 실제 조회 시각과 구간 경계, 수집 완료 건수, 각 이체 시각이 모두 일치해야 0원을 포함한 합계를 제공한다. */
    Map<LocalDate, Window> read(long accountId, LocalDate from, LocalDate to) {
        var flows = new HashMap<LocalDate, Window>();
        db.query("""
                SELECT w.trading_date, w.previous_trading_date,
                       COALESCE(sum(e.amount_krw) FILTER (WHERE e.direction='DEPOSIT'), 0) AS deposits,
                       COALESCE(sum(e.amount_krw) FILTER (WHERE e.direction='WITHDRAWAL'), 0) AS withdrawals
                FROM cash_flow_windows w
                JOIN asset_snapshots p ON p.broker_account_id=w.broker_account_id
                    AND p.trading_date=w.previous_trading_date AND p.fetched_at=w.start_exclusive
                JOIN asset_snapshots s ON s.broker_account_id=w.broker_account_id
                    AND s.trading_date=w.trading_date AND s.fetched_at=w.end_inclusive
                LEFT JOIN cash_flow_entries e ON e.broker_account_id=w.broker_account_id AND e.trading_date=w.trading_date
                WHERE w.broker_account_id=? AND w.trading_date BETWEEN ? AND ? AND w.expected_entries IS NOT NULL
                GROUP BY w.broker_account_id, w.trading_date
                HAVING count(e.transfer_ref)=w.expected_entries
                   AND count(*) FILTER (WHERE e.occurred_at<=w.start_exclusive OR e.occurred_at>w.end_inclusive)=0
                """, rs -> {
            var deposits = rs.getBigDecimal("deposits");
            var withdrawals = rs.getBigDecimal("withdrawals");
            flows.put(rs.getObject("trading_date", LocalDate.class),
                    new Window(rs.getObject("previous_trading_date", LocalDate.class),
                            new CashFlow(CashFlowStatus.VERIFIED, deposits, withdrawals, deposits.subtract(withdrawals))));
        }, accountId, from, to);
        return flows;
    }
}
