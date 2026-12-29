package com.stock.api.kis;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.*;

public final class EncryptedNoticeFixture {
    private EncryptedNoticeFixture() {}

    public static void deliver(KisExecutionSession session, Clock clock, String row) throws Exception {
        deliver(session, clock, row, "Y");
    }

    public static void deliver(KisExecutionSession session, Clock clock, String row, String ackFlag) throws Exception {
        var done = new CompletableFuture<Void>();
        var observed = spy(session);
        doAnswer(call -> {
            try {
                var result = call.callRealMethod();
                done.complete(null);
                return result;
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
                throw failure;
            }
        }).when(observed).onNotice(anyString());
        String key = "k".repeat(32), iv = "i".repeat(16);
        try (var feed = new KisExecutionFeed("demo-user", observed, () -> true, clock)) {
            feed.subscription("test", 0);
            feed.ack(new ObjectMapper().readTree("""
                    {"header":{"tr_id":"H0STCNI0","tr_key":"demo-user","encrypt":"%s"},
                     "body":{"rt_cd":"0","msg_cd":"OPSP0000","output":{"key":"%s","iv":"%s"}}}
                    """.formatted(ackFlag,key,iv)));
            var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8),"AES"),
                    new IvParameterSpec(iv.getBytes(StandardCharsets.UTF_8)));
            feed.receive("001", Base64.getEncoder().encodeToString(cipher.doFinal(row.getBytes(StandardCharsets.UTF_8))));
            done.get(5, TimeUnit.SECONDS);
        }
    }
}
