package com.stock.api.kis;

import static com.stock.api.kis.MockKisConfig.key;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class KisVaultTests {
    @TempDir Path directory;
    private final KisCredentials input = new KisCredentials("REAL", "dummy", "secret-123", "00000001", "01", "hts");
    private final KisVault.Owner owner = new KisVault.Owner(10, UUID.randomUUID());

    private KisVault vault(int version, int firstKey) throws Exception {
        Path file = directory.resolve("keys.properties");
        Files.writeString(file, "activeVersion=" + version + "\naes.1=" + key(firstKey)
                + "\naes.2=" + key(2) + "\nfingerprint=" + key(3));
        return new KisVault(new JsonMapper(), file.toString());
    }

    @Test void restartAndKeyRotationPreserveIdentity() throws Exception {
        var original = vault(1, 1).seal(owner, input);
        var restarted = vault(2, 1);
        assertEquals(input, restarted.open(owner, original));
        var rotated = restarted.seal(owner, restarted.open(owner, original));
        assertEquals(2, rotated.version());
        assertEquals(input, restarted.open(owner, rotated));
        assertArrayEquals(original.fingerprint(), rotated.fingerprint());
        assertFalse(Arrays.equals(original.nonce(), rotated.nonce()));
        assertFalse(Arrays.equals(rotated.ciphertext(), restarted.seal(owner, input).ciphertext()));
        assertFalse(input.toString().contains(input.appSecret()));
    }

    @Test void rejectsMockCredentialsAndSeparatesTokenScopes() throws Exception {
        var vault = vault(1, 1);
        var legacy = new KisCredentials("MOCK", "dummy", "secret-123", "00000001", "01", "hts");
        var other = new KisCredentials("REAL", "dummy", "secret-123", "00000002", "01", "hts");
        assertThrows(IllegalArgumentException.class, () -> vault.seal(owner, legacy));
        assertNotEquals(vault.tokenRef(10, input), vault.tokenRef(10, legacy));
        assertNotEquals(vault.tokenRef(10, input), vault.tokenRef(10, other));
    }

    @Test void changedOwnerReferenceOrKeyFailsClosed() throws Exception {
        var vault = vault(1, 1);
        var sealed = vault.seal(owner, input);
        var wrong = vault(1, 4);
        assertThrows(IllegalStateException.class, () -> wrong.open(owner, sealed));
        assertThrows(IllegalStateException.class, () -> vault.open(new KisVault.Owner(11, owner.accountRef()), sealed));
        assertThrows(IllegalStateException.class, () -> vault.open(new KisVault.Owner(10, UUID.randomUUID()), sealed));
        sealed.fingerprint()[0] ^= 1;
        assertThrows(IllegalStateException.class, () -> vault.open(owner, sealed));
        assertThrows(IllegalStateException.class, () -> vault(1, 3));
        assertThrows(IllegalStateException.class, () -> new KisVault(new JsonMapper(), "").seal(owner, input));
    }
}
