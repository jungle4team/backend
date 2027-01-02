package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;
import com.stock.api.kis.KisVault;
import com.stock.api.common.exception.AccessDenied;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** 계좌 연결 서비스에 의존하지 않고 소유권과 저장된 인증 정보를 한 번에 확인한다. */
@Service
@Profile(KisProfiles.ACCOUNT)
public class KisAccountResolver {
    public record Binding(long userId, long accountId) {}
    public record Authorized(KisVault.Owner owner, KisVault.Sealed sealed) {}

    private final JdbcTemplate jdbc;

    KisAccountResolver(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 예약 조회 대상만 반환한다. 실제 조회 시에는 소유권과 연결 상태를 다시 확인한다. */
    public List<Binding> activeBindings() {
        return jdbc.query("""
                SELECT a.user_id, a.id FROM broker_accounts a
                JOIN users u ON u.id = a.user_id AND u.status = 'ACTIVE'
                JOIN broker_account_credentials c ON c.broker_account_id = a.id
                WHERE a.broker = 'KIS' AND NOT a.is_mock AND a.disconnected_at IS NULL
                ORDER BY a.id
                """, (rs, i) -> new Binding(rs.getLong(1), rs.getLong(2)));
    }

    public void lockHistoryOwner(Binding binding) {
        historyScope(binding, true);
    }

    public record HistoryScope(LocalDate linkedOn, LocalDate consentedOn) {
        public LocalDate firstDay() {
            if (consentedOn == null || consentedOn.minusYears(1).isAfter(linkedOn)) return linkedOn;
            return consentedOn.minusYears(1);
        }

        public void require(LocalDate from) {
            if (from.isBefore(firstDay())) throw new AccessDenied(AccessDenied.Reason.HISTORY_CONSENT_REQUIRED);
        }
    }

    /** A write locks the account only after the broker calls, then checks the current decision again. */
    public HistoryScope historyScope(Binding binding, boolean forUpdate) {
        return jdbc.query("""
                SELECT (a.created_at AT TIME ZONE 'Asia/Seoul')::date AS linked_on,
                       (a.history_consent_at AT TIME ZONE 'Asia/Seoul')::date AS consented_on
                FROM broker_accounts a
                JOIN users u ON u.id = a.user_id AND u.status = 'ACTIVE'
                JOIN broker_account_credentials c ON c.broker_account_id = a.id
                WHERE a.user_id = ? AND a.id = ? AND a.broker = 'KIS'
                  AND NOT a.is_mock AND a.disconnected_at IS NULL
                """ + (forUpdate ? " FOR UPDATE OF a" : ""),
                (rs, i) -> new HistoryScope(rs.getObject("linked_on", LocalDate.class),
                        rs.getObject("consented_on", LocalDate.class)), binding.userId(), binding.accountId())
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /** Ambiguous ownership is rejected until a server-side default account is configured. */
    public long requireSingleActive(long userId) {
        var ids = activeCandidates(userId);
        if (ids.size() != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return ids.getFirst();
    }

    // Two rows suffice to distinguish a single account from an ambiguous selection.
    List<Long> activeCandidates(long userId) {
        return jdbc.queryForList("""
                SELECT id FROM broker_accounts
                WHERE user_id = ? AND broker = 'KIS' AND NOT is_mock AND disconnected_at IS NULL
                ORDER BY id LIMIT 2
                """, Long.class, userId);
    }

    /** Streaming inbox reads need only the active binding, never the credential payload. */
    public boolean active(long userId, long accountId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM broker_accounts a
                JOIN broker_account_credentials c ON c.broker_account_id = a.id
                WHERE a.user_id = ? AND a.id = ? AND a.broker = 'KIS'
                  AND NOT a.is_mock AND a.disconnected_at IS NULL)
                """, Boolean.class, userId, accountId));
    }

    /** 인증 원문 없이 소유권을 검증하고 현재 DB 트랜잭션이 끝날 때까지 연결 해제와 경합을 막는다. */
    public void lockActiveBinding(long userId, long accountId) {
        if (jdbc.queryForList("""
                SELECT a.id FROM broker_accounts a
                JOIN broker_account_credentials c ON c.broker_account_id = a.id
                WHERE a.user_id = ? AND a.id = ? AND a.broker = 'KIS'
                  AND NOT a.is_mock AND a.disconnected_at IS NULL FOR SHARE OF a, c
                """, Long.class, userId, accountId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    public Authorized requireOwnedAccount(long userId, long accountId) {
        return jdbc.query("""
                SELECT a.account_ref, c.key_version, c.nonce, c.ciphertext, c.account_fingerprint
                FROM broker_accounts a
                JOIN broker_account_credentials c ON c.broker_account_id = a.id
                WHERE a.user_id = ? AND a.id = ? AND a.broker = 'KIS'
                  AND NOT a.is_mock AND a.disconnected_at IS NULL
                """, (rs, i) -> new Authorized(
                        new KisVault.Owner(userId, rs.getObject(1, UUID.class)),
                        new KisVault.Sealed(rs.getInt(2), rs.getBytes(3), rs.getBytes(4), rs.getBytes(5))),
                userId, accountId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
