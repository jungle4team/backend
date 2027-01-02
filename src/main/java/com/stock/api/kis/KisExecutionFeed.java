package com.stock.api.kis;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import com.stock.api.order.execution.ExecutionRecovery;
import com.stock.api.kis.ExecutionFeedStatus.Rest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;

/** Socket-side state is confined to the provider monitor. Only the worker touches recovery. */
final class KisExecutionFeed implements AutoCloseable {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(KisExecutionFeed.class);
    private static final int WIDTH = 26;
    private static final long INTERVAL_MS = 30_000;
    private static final long RECOVERY_MS = 4_000;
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
    // Worker and socket can both signal a gap. Only poll owns the provider clock.
    private final AtomicLong deferredMs = new AtomicLong(Long.MAX_VALUE);
    private boolean pending;
    private volatile Rest reconciliation = Rest.NOT_CHECKED;
    private volatile Instant lastNoticeAt;

    ExecutionFeedStatus.Snapshot snapshot(boolean healthy) {
        var phase = !healthy ? ExecutionFeedStatus.Phase.DISCONNECTED
                : subscribed() ? ExecutionFeedStatus.Phase.SUBSCRIBED
                : pending || retryAt == Long.MIN_VALUE ? ExecutionFeedStatus.Phase.CONNECTING
                : ExecutionFeedStatus.Phase.DISCONNECTED;
        return new ExecutionFeedStatus.Snapshot(phase, reconciliation, lastNoticeAt);
    }

    private void checked(ExecutionRecovery.Report report, String stage) {
        Rest result = report == null ? Rest.FAILED : report.complete() ? Rest.COMPLETE : Rest.INCOMPLETE;
        if (result != Rest.COMPLETE) {
            defer(RECOVERY_MS);
            log.warn("KIS executions stage={} reason={} missing={}", stage,
                    report == null ? "NO_REPORT" : report.diagnostic(), report == null ? 0 : report.missing().size());
        }
        reconciliation = result;
    }

    private void defer(long delay) {
        deferredMs.accumulateAndGet(delay, Math::min);
    }

    private void noticeGap(Keys generation, String reason) {
        if (generation != keys || !current()) return;
        defer(RECOVERY_MS);
        failure(reason);
    }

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
        if (pending) failure("ACK_TIMEOUT");
        pending = true;
        retryAt = now + INTERVAL_MS;
        return KisFrames.executionSubscription(approval, htsId);
    }

    void failure(String stage) {
        log.warn("KIS private WS stage={}", stage);
    }

    void ack(JsonNode message) {
        if (!pending || !current()) return;
        var code = message.at("/body/msg_cd").asString("");
        if (!"0".equals(message.at("/body/rt_cd").asString("")) || !"OPSP0000".equals(code)) {
            // Even a rejection without tr_key is useful. Never log the raw response or identity.
            failure("ACK_REJECTED code=" + (code.matches("OPSP[0-9]{4}") ? code : "OTHER"));
            pending = false;
            return;
        }
        if (!htsId.equals(message.at("/header/tr_key").asString(""))) {
            failure("ACK_ID_MISMATCH");
            return;
        }
        pending = false;
        String flag = message.at("/header/encrypt").asString("");
        if (!("N".equals(flag) || "Y".equals(flag))) { failure("ACK_FORMAT"); return; }
        var key = message.at("/body/output/key").asString("").getBytes(StandardCharsets.UTF_8);
        var iv = message.at("/body/output/iv").asString("").getBytes(StandardCharsets.UTF_8);
        if (key.length != 32 || iv.length != 16) { failure("ACK_KEY_FORMAT"); return; }
        keys = new Keys(key, iv);
        refreshAt = Long.MIN_VALUE;
        log.info("KIS private WS stage=SUBSCRIBED");
    }

    void disconnected() {
        pending = false;
        keys = null;
        if (!closed) worker.getQueue().removeIf(task -> task != refresh);
        retryAt = Long.MIN_VALUE;
    }

    /** REST remains available during a socket outage or a rejected subscription. */
    void poll(long now) {
        long delay = deferredMs.getAndSet(Long.MAX_VALUE);
        if (delay != Long.MAX_VALUE) refreshAt = Math.min(refreshAt, now + delay);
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
            if (!current()) return;
            checked(session.refresh(), "REST_INCOMPLETE");
        } catch (RecoveryLease.Busy busy) {
            defer(1_000);
        } catch (RuntimeException unavailable) {
            defer(RECOVERY_MS);
            reconciliation = Rest.FAILED;
            log.warn("KIS executions stage=REST_FAILED type={}", unavailable.getClass().getSimpleName());
        } finally {
            refreshing = false;
        }
    }

    void receive(String count, String payload) {
        var generation = keys;
        if (generation == null || !current()) return;
        int records = count.matches("[0-9]{1,4}") ? Integer.parseInt(count) : 0;
        if (records < 1 || records > 1000 || payload.length() > 2048 * records) {
            noticeGap(generation, "NOTICE_FORMAT");
            return;
        }
        try {
            worker.execute(() -> decode(generation, records, payload));
        } catch (RejectedExecutionException full) {
            failure("QUEUE_FULL");
            refreshAt = Long.MIN_VALUE;
        }
    }

    private void decode(Keys generation, int records, String payload) {
        try {
            if (generation != keys || !current()) return;
            var fields = generation.decrypt(payload).split("\\^", -1);
            int expected = records * WIDTH;
            if (fields.length != expected && !(fields.length == expected + 1 && fields[expected].isEmpty())) {
                noticeGap(generation, "NOTICE_WIDTH");
                return;
            }
            for (int i = 0; i < expected; i += WIDTH) {
                if (generation != keys || !current()) return;
                var receivedAt = clock.instant();
                try {
                    var report = session.onNotice(String.join("^", Arrays.asList(fields).subList(i, i + WIDTH)));
                    if (generation != keys || !current()) return;
                    if (report != null) {
                        lastNoticeAt = receivedAt;
                        checked(report, "NOTICE_PENDING");
                    }
                } catch (RecoveryLease.Busy busy) {
                    // The notice is durable. Retry only the lookup, never the notice.
                    if (generation == keys && current()) {
                        reconciliation = Rest.NOT_CHECKED;
                        defer(1_000);
                        lastNoticeAt = receivedAt;
                    }
                } catch (RuntimeException invalidOrUnavailable) {
                    noticeGap(generation, "NOTICE_UNMAPPED_OR_UNAVAILABLE");
                }
            }
        } catch (GeneralSecurityException | IOException | IllegalArgumentException malformed) {
            noticeGap(generation, "DECODE_FAILED");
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
