package com.stock.api.analysis;

import com.stock.api.analysis.LossLimitUsage.Basis;
import com.stock.api.analysis.LossLimitUsage.Day;
import com.stock.api.analysis.LossLimitUsage.Observation;
import com.stock.api.auth.KisAccountResolver;
import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.KisProfiles;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile(KisProfiles.ACCOUNT)
class LossLimitService {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final int PAGE_SIZE = 10;
    @Schema(name = "LossLimitPolicy")
    record Policy(long version, long limitKrw, Instant changedAt, Instant effectiveAt) {}
    @Schema(name = "LossLimitSettings")
    record Settings(long accountId, @Schema(description = "예약 포함 최종 요청 버전. 미설정은 0")
                    long latestVersion, Policy current, Policy scheduled,
                    @Schema(nullable = true, description = "오늘 관측 당시의 한도 기준. 현재 버전과 다를 수 있음")
                    Day today) {}
    @Schema(name = "LossLimitHistory")
    record History(List<Policy> items, Long nextBeforeVersion) {}

    private static final RowMapper<Policy> POLICY = (rs, i) -> new Policy(rs.getLong("version"),
            rs.getLong("limit_krw"), rs.getTimestamp("changed_at").toInstant(),
            rs.getTimestamp("effective_at").toInstant());
    private final JdbcTemplate jdbc;
    private final KisAccountResolver accounts;

    LossLimitService(JdbcTemplate jdbc, KisAccountResolver accounts) {
        this.jdbc = jdbc;
        this.accounts = accounts;
    }

    private void requireActive(Binding owner) {
        if (!accounts.active(owner.userId(), owner.accountId()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Settings read(Binding owner) {
        requireActive(owner);
        return settings(owner.accountId(), Instant.now());
    }

    @Transactional(readOnly = true)
    public History history(Binding owner, Long beforeVersion) {
        requireActive(owner);
        if (beforeVersion != null && beforeVersion <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var rows = jdbc.query("""
                SELECT version, limit_krw, changed_at, effective_at FROM loss_limit_policies
                WHERE broker_account_id = ? AND (?::bigint IS NULL OR version < ?)
                ORDER BY version DESC LIMIT ?
                """, POLICY, owner.accountId(), beforeVersion, beforeVersion, PAGE_SIZE + 1);
        if (rows.size() <= PAGE_SIZE) return new History(rows, null);
        var items = rows.subList(0, PAGE_SIZE);
        return new History(items, items.getLast().version);
    }

    @Transactional
    public Settings change(Binding owner, long expectedVersion, long limitKrw, Clock clock) {
        if (limitKrw <= 0 || expectedVersion < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        accounts.lockHistoryOwner(owner);
        var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var previous = settings(owner.accountId(), now);
        if (previous.latestVersion != expectedVersion) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var latest = previous.scheduled == null ? previous.current : previous.scheduled;
        if (latest != null && latest.limitKrw == limitKrw) return previous;

        // Compare against the effective amount, even when another increase is pending.
        var effective = previous.current != null && limitKrw > previous.current.limitKrw
                ? now.atZone(SEOUL).toLocalDate().plusDays(1).atStartOfDay(SEOUL).toInstant() : now;
        jdbc.update("""
                INSERT INTO loss_limit_policies(broker_account_id, version, limit_krw, changed_at, effective_at)
                VALUES (?, ?, ?, ?, ?)
                """, owner.accountId(), expectedVersion + 1, limitKrw, utc(now), utc(effective));
        return settings(owner.accountId(), now);
    }

    private Settings settings(long account, Instant at) {
        var current = effectiveAt(account, at);
        var scheduled = jdbc.query("""
                SELECT version, limit_krw, changed_at, effective_at FROM loss_limit_policies
                WHERE broker_account_id = ? AND version > ? AND effective_at > ?
                ORDER BY version DESC LIMIT 1
                """, POLICY, account, current == null ? 0L : current.version, utc(at)).stream().findFirst().orElse(null);
        var day = at.atZone(SEOUL).toLocalDate();
        long version = scheduled != null ? scheduled.version : current != null ? current.version : 0;
        return new Settings(account, version, current, scheduled, observedDays(account, day, day).get(day));
    }

    // A newer immediate change also cancels any older increase scheduled for midnight.
    private Policy effectiveAt(long account, Instant at) {
        return jdbc.query("""
                SELECT version, limit_krw, changed_at, effective_at FROM loss_limit_policies
                WHERE broker_account_id = ? AND effective_at <= ?
                ORDER BY version DESC LIMIT 1
                """, POLICY, account, utc(at)).stream().findFirst().orElse(null);
    }

    Policy forCollection(Binding owner, Instant at) {
        requireActive(owner);
        return effectiveAt(owner.accountId(), at);
    }

    @Transactional
    public void observe(Binding owner, long expectedPolicy, Instant at, BigDecimal used) {
        accounts.lockHistoryOwner(owner);
        at = at.truncatedTo(ChronoUnit.MICROS);
        var policy = effectiveAt(owner.accountId(), at);
        if (policy == null || policy.version != expectedPolicy) return;
        jdbc.update("""
                INSERT INTO loss_limit_observations(broker_account_id, policy_version, observed_at, used_loss_krw, basis)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (broker_account_id, observed_at) DO NOTHING
                """, owner.accountId(), policy.version, utc(at), used, Basis.ORDER_GROSS_LOSS_V1.name());
    }

    // Caller has resolved the active account inside the same read transaction.
    Map<LocalDate, Day> observedDays(long account, LocalDate from, LocalDate to) {
        var days = new HashMap<LocalDate, Day>();
        jdbc.query("""
                SELECT o.observed_at, o.policy_version, p.limit_krw, o.used_loss_krw, o.basis
                FROM loss_limit_observations o JOIN loss_limit_policies p
                  ON p.broker_account_id = o.broker_account_id AND p.version = o.policy_version
                WHERE o.broker_account_id = ? AND o.observed_at >= ? AND o.observed_at < ?
                ORDER BY o.observed_at
                """, rs -> {
            var at = rs.getTimestamp("observed_at").toInstant();
            var sample = Observation.of(at, rs.getLong("policy_version"), rs.getLong("limit_krw"),
                    rs.getBigDecimal("used_loss_krw"), Basis.valueOf(rs.getString("basis")));
            days.compute(at.atZone(SEOUL).toLocalDate(), (key, prior) ->
                    prior == null ? new Day(1, sample, sample) : prior.append(sample));
        }, account, from.atStartOfDay(SEOUL).toOffsetDateTime(), to.plusDays(1).atStartOfDay(SEOUL).toOffsetDateTime());
        return days;
    }

    private static OffsetDateTime utc(Instant at) {
        return at.atOffset(ZoneOffset.UTC);
    }
}
