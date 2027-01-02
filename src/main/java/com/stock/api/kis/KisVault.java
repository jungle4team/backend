package com.stock.api.kis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("!demo")
public class KisVault {
    public record Owner(long userId, UUID accountRef) {}
    public record Sealed(int version, byte[] nonce, byte[] ciphertext, byte[] fingerprint) {}

    private final ObjectMapper json;
    private final SecureRandom random = new SecureRandom();
    private final Map<Integer, SecretKeySpec> keys = new HashMap<>();
    private final SecretKeySpec lookupKey;
    private final int active;

    public KisVault(ObjectMapper json, @Value("${kis.keys-file:}") String keyFile) {
        this.json = json;
        if (keyFile.isBlank()) {
            // 계좌 연동을 사용하지 않는 개발자도 다른 API를 실행할 수 있다.
            lookupKey = null;
            active = 0;
            return;
        }
        var props = new Properties();
        try (var stream = Files.newInputStream(Path.of(keyFile))) {
            props.load(stream);
            active = Integer.parseInt(props.getProperty("activeVersion"));
            var unique = new HashSet<String>();
            lookupKey = readKey(props.getProperty("fingerprint"), "HmacSHA256", unique);
            for (String name : props.stringPropertyNames()) {
                if (name.startsWith("aes.")) {
                    int version = Integer.parseInt(name.substring(4));
                    if (version <= 0 || keys.put(version, readKey(props.getProperty(name), "AES", unique)) != null) {
                        throw new IllegalArgumentException();
                    }
                }
            }
            requireKey(active);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("한투 키 파일을 확인하세요.");
        }
    }

    private static SecretKeySpec readKey(String value, String algorithm, Set<String> unique) {
        byte[] key = Base64.getDecoder().decode(value);
        if (key.length != 32 || !unique.add(Base64.getEncoder().encodeToString(key))) {
            throw new IllegalArgumentException();
        }
        return new SecretKeySpec(key, algorithm);
    }

    boolean configured() { return active > 0; }

    private SecretKeySpec requireKey(int version) {
        SecretKeySpec key = keys.get(version);
        if (key == null) throw new IllegalStateException("한투 저장 키가 없습니다.");
        return key;
    }

    public Sealed seal(Owner owner, KisCredentials input) {
        if (!KisCredentials.REAL.equals(input.environment())) throw new IllegalArgumentException();
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] plaintext = json.writeValueAsBytes(input);
        try {
            byte[] ciphertext = cipher(Cipher.ENCRYPT_MODE, owner, active, nonce).doFinal(plaintext);
            return new Sealed(active, nonce, ciphertext, fingerprint(owner.userId(), input));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("한투 인증 정보 저장 실패");
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    KisCredentials open(Owner owner, Sealed sealed) {
        byte[] plaintext = null;
        try {
            plaintext = cipher(Cipher.DECRYPT_MODE, owner, sealed.version(), sealed.nonce())
                    .doFinal(sealed.ciphertext());
            var input = json.readValue(plaintext, KisCredentials.class);
            if (!KisCredentials.REAL.equals(input.environment()) || !java.security.MessageDigest.isEqual(
                    sealed.fingerprint(), fingerprint(owner.userId(), input))) throw new IllegalStateException();
            return input;
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalStateException("한투 인증 정보 복원 실패");
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
        }
    }

    private Cipher cipher(int mode, Owner owner, int version, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, requireKey(version), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(json.writeValueAsBytes(List.of("KIS", KisCredentials.REAL,
                owner.userId(), owner.accountRef(), version)));
        return cipher;
    }

    public byte[] fingerprint(long userId, KisCredentials input) {
        return mac(List.of("account", userId, "KIS", input.environment(),
                input.accountNumber(), input.productCode()));
    }

    String tokenRef(long userId, KisCredentials input) {
        // 잘못 입력한 시크릿으로 기존 토큰을 재사용하지 않는다.
        return Base64.getEncoder().encodeToString(mac(List.of("token", userId, input.environment(),
                input.accountNumber(), input.productCode(), input.appKey(), input.appSecret())));
    }

    // 계좌번호를 수정해도 같은 회원이 같은 앱 인증 정보로 연결을 다시 검증할 수 있다.
    String connectionRef(long userId, KisCredentials input) {
        return Base64.getEncoder().encodeToString(mac(List.of("connect", userId, input.environment(),
                input.appKey(), input.appSecret())));
    }

    private byte[] mac(List<?> parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(lookupKey);
            return mac.doFinal(json.writeValueAsBytes(parts));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("한투 내부 참조 생성 실패");
        }
    }
}
