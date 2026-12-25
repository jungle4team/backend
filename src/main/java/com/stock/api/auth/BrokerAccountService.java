package com.stock.api.auth;

import com.stock.api.kis.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class BrokerAccountService {
    public record Summary(long accountId, String broker, String environment, String status) {
        static Summary connected(long id) { return new Summary(id, "KIS", "MOCK", "CONNECTED"); }
    }
    record Connection(boolean created, long accountId) implements KisBalanceClient.ConnectionResult {}
    public record Authorized(long id, KisVault.Owner owner, KisVault.Sealed sealed) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KisVault vault;
    private final KisBalanceClient client;
    private final KisTokenProvider tokens;

    BrokerAccountService(JdbcTemplate jdbc, TransactionTemplate tx, KisVault vault,
                         KisBalanceClient client, KisTokenProvider tokens) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.vault = vault;
        this.client = client;
        this.tokens = tokens;
    }

    Connection connect(long userId, KisCredentials input) {
        var owner = new KisVault.Owner(userId, UUID.randomUUID());
        var sealed = vault.seal(owner, input);
        // 외부 호출 도중에는 DB 트랜잭션이나 회원 잠금을 잡지 않는다.
        return client.verifyAndConnect(userId, input, () -> tx.execute(status -> save(owner, sealed)));
    }

    private Connection save(KisVault.Owner owner, KisVault.Sealed sealed) {
        // 같은 회원의 동시 연결을 직렬화해 기존 계좌 재사용과 신규 생성을 구분한다.
        long userId = owner.userId();
        if (jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, userId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        var existing = jdbc.queryForList("""
                SELECT a.id FROM broker_accounts a
                JOIN broker_account_credentials c ON c.broker_account_id = a.id
                WHERE a.user_id = ? AND a.broker = 'KIS' AND a.is_mock AND a.disconnected_at IS NULL
                AND c.account_fingerprint = ?
                """, Long.class, userId, sealed.fingerprint());
        if (!existing.isEmpty()) return new Connection(false, existing.getFirst());

        long id = jdbc.queryForObject("""
                INSERT INTO broker_accounts (user_id, broker, is_mock, account_ref)
                VALUES (?, 'KIS', true, ?) RETURNING id
                """, Long.class, userId, owner.accountRef());
        jdbc.update("""
                INSERT INTO broker_account_credentials
                (broker_account_id, account_fingerprint, key_version, nonce, ciphertext)
                VALUES (?, ?, ?, ?, ?)
                """, id, sealed.fingerprint(), sealed.version(), sealed.nonce(), sealed.ciphertext());
        jdbc.update("UPDATE users SET kis_connected_at = COALESCE(kis_connected_at, now()) WHERE id = ?", userId);
        return new Connection(true, id);
    }

    List<Summary> list(long userId) {
        return jdbc.query("""
                SELECT id FROM broker_accounts
                WHERE user_id = ? AND broker = 'KIS' AND is_mock AND disconnected_at IS NULL ORDER BY id
                """, (rs, i) -> Summary.connected(rs.getLong(1)), userId);
    }

    public Authorized requireOwnedAccount(long userId, long accountId) {
        var owner = jdbc.query("""
                SELECT account_ref FROM broker_accounts
                WHERE user_id = ? AND id = ? AND broker = 'KIS' AND is_mock AND disconnected_at IS NULL
                """, (rs, i) -> new KisVault.Owner(userId, rs.getObject(1, UUID.class)), userId, accountId)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var sealed = jdbc.queryForObject("""
                SELECT key_version, nonce, ciphertext, account_fingerprint
                FROM broker_account_credentials WHERE broker_account_id = ?
                """, (rs, i) -> new KisVault.Sealed(rs.getInt(1), rs.getBytes(2), rs.getBytes(3), rs.getBytes(4)),
                accountId);
        return new Authorized(accountId, owner, sealed);
    }

    void refreshToken(long accountId) {
        var users = jdbc.queryForList("""
                SELECT user_id FROM broker_accounts
                WHERE id = ? AND broker = 'KIS' AND is_mock AND disconnected_at IS NULL
                """, Long.class, accountId);
        if (users.isEmpty()) {
            tokens.evict(accountId);
            return;
        }
        var account = requireOwnedAccount(users.getFirst(), accountId);
        tokens.refresh(account.id(), account.owner(), account.sealed());
    }

    void disconnect(long userId, long accountId) {
        tx.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, userId);
            int changed = jdbc.update("""
                    UPDATE broker_accounts SET disconnected_at = now()
                    WHERE user_id = ? AND id = ? AND broker = 'KIS' AND is_mock AND disconnected_at IS NULL
                    """, userId, accountId);
            if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            jdbc.update("DELETE FROM broker_account_credentials WHERE broker_account_id = ?", accountId);
            jdbc.update("""
                    UPDATE users SET kis_connected_at = NULL WHERE id = ?
                    AND NOT EXISTS (SELECT 1 FROM broker_accounts WHERE user_id = ? AND disconnected_at IS NULL)
                    """, userId, userId);
        });
        tokens.evict(accountId);
    }
}
