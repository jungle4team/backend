package com.stock.api.kis;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;

/** Socket-side state is confined to the provider monitor. Only the worker touches recovery. */
final class KisExecutionFeed implements AutoCloseable {
    private static final int WIDTH = 26;
    private static final long INTERVAL_MS = 30_000;
    private final String htsId;
    private final KisExecutionSession session;
    private final BooleanSupplier active;
    private final Clock clock;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64), Thread.ofPlatform().daemon().name("kis-executions").factory());
    private final Runnable refresh = this::refresh;
    private volatile Keys keys;
    private volatile boolean closed;
    private volatile boolean refreshing;
    private boolean pending;
    private long retryAt = Long.MIN_VALUE, refreshAt = Long.MIN_VALUE;

    KisExecutionFeed(String htsId, KisExecutionSession session, BooleanSupplier active, Clock clock) {
        this.htsId = htsId;
        this.session = session;
        this.active = active;
        this.clock = clock;
    }

    boolean current() {
        return !closed && active.getAsBoolean() && LocalDate.now(clock).equals(session.scope().day());
    }

    boolean subscribed() {
        return keys != null && current();
    }

    boolean needsSubscription(long now) {
        return keys == null && now >= retryAt;
    }

    String subscription(String approval, long now) {
        pending = true;
        retryAt = now + INTERVAL_MS;
        return KisFrames.executionSubscription(approval, htsId);
    }

    void ack(JsonNode message) {
        if (!pending || !current() || !htsId.equals(message.at("/header/tr_key").asString(""))) return;
        pending = false;
        // Only the subscription response may be plain JSON. KisFrames requires encrypted private data.
        String flag = message.at("/header/encrypt").asString("");
        if (!("N".equals(flag) || "Y".equals(flag))
                || !"0".equals(message.at("/body/rt_cd").asString(""))
                || !"OPSP0000".equals(message.at("/body/msg_cd").asString(""))) return;
        var key = message.at("/body/output/key").asString("").getBytes(StandardCharsets.UTF_8);
        var iv = message.at("/body/output/iv").asString("").getBytes(StandardCharsets.UTF_8);
        if (key.length != 32 || iv.length != 16) return;
        keys = new Keys(key, iv);
        refreshAt = Long.MIN_VALUE;
    }

    void disconnected() {
        pending = false;
        keys = null;
        if (!closed) worker.getQueue().removeIf(task -> task != refresh);
        retryAt = Long.MIN_VALUE;
    }

    /** REST remains available during a socket outage or a rejected subscription. */
    void poll(long now) {
        if (refreshing || now < refreshAt) return;
        refreshing = true;
        try {
            worker.execute(refresh);
            refreshAt = now + INTERVAL_MS;
        } catch (RejectedExecutionException full) {
            refreshing = false;
        }
    }

    private void refresh() {
        try {
            if (current()) session.refresh();
        } catch (RuntimeException unavailable) {
            // A failed lookup never implies a fill. Retry on the next interval.
        } finally {
            refreshing = false;
        }
    }

    void receive(String count, String payload) {
        var generation = keys;
        if (generation == null || !count.matches("[0-9]{1,4}") || !current()) return;
        int records = Integer.parseInt(count);
        if (records < 1 || records > 1000 || payload.length() > 2048 * records) return;
        try {
            worker.execute(() -> decode(generation, records, payload));
        } catch (RejectedExecutionException full) {
            refreshAt = Long.MIN_VALUE;
        }
    }

    private void decode(Keys generation, int records, String payload) {
        try {
            if (generation != keys || !current()) return;
            var fields = generation.decrypt(payload).split("\\^", -1);
            int expected = records * WIDTH;
            if (fields.length != expected && !(fields.length == expected + 1 && fields[expected].isEmpty())) return;
            for (int i = 0; i < expected; i += WIDTH) {
                if (generation != keys || !current()) return;
                try {
                    session.onNotice(String.join("^", Arrays.asList(fields).subList(i, i + WIDTH)));
                } catch (RuntimeException invalidOrUnavailable) {
                    // One HTS ID can receive notices for other accounts. Never log customer fields.
                }
            }
        } catch (GeneralSecurityException | IOException | IllegalArgumentException malformed) {
            // Do not send private decoding errors to market listeners.
        }
    }

    @Override public void close() {
        closed = true;
        disconnected();
        worker.getQueue().clear();
        worker.execute(() -> {
            try { session.close(); } catch (IOException ignored) {}
        });
        worker.shutdown();
    }

    private static final class Keys {
        private final SecretKeySpec key;
        private final IvParameterSpec iv;

        Keys(byte[] key, byte[] iv) {
            this.key = new SecretKeySpec(key, "AES");
            this.iv = new IvParameterSpec(iv);
        }

        String decrypt(String payload) throws GeneralSecurityException, IOException {
            var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, key, iv);
            var plain = cipher.doFinal(Base64.getDecoder().decode(payload));
            try {
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plain)).toString();
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        }
    }
}
