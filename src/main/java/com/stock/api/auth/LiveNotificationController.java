package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.ExecutionSubscriptions;
import com.stock.api.kis.ExecutionFeedStatus;
import java.util.Optional;
import com.stock.api.order.persistence.JdbcLiveInbox;
import com.stock.api.order.persistence.JdbcLiveInbox.Notice;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** The committed inbox is the source for both replay and new events, including direct refusals. */
@RestController
@Profile(KisProfiles.TRADING)
@RequestMapping("/api/accounts/{accountId}/live-notifications")
final class LiveNotificationController implements AutoCloseable {
    private final JdbcLiveInbox inbox;
    private final long streamTimeoutMs;
    private final KisAccountResolver accounts;
    private final Optional<ExecutionSubscriptions> subscriptions;
    private final Optional<ExecutionFeedStatus> feed;
    private static final Logger log = LoggerFactory.getLogger(LiveNotificationController.class);
    private final SimpleAsyncTaskExecutor workers = new SimpleAsyncTaskExecutor("live-notifications-");

    LiveNotificationController(JdbcLiveInbox inbox, KisAccountResolver accounts,
                               Optional<ExecutionSubscriptions> subscriptions, Optional<ExecutionFeedStatus> feed,
                               @Value("${live.notifications.stream-timeout-ms:300000}") long streamTimeoutMs) {
        if (streamTimeoutMs <= 0) throw new IllegalArgumentException("Invalid SSE stream timeout");
        this.streamTimeoutMs = streamTimeoutMs;
        this.feed = feed;
        this.subscriptions = subscriptions;
        this.inbox = inbox;
        this.accounts = accounts;
        workers.setVirtualThreads(true);
        workers.setConcurrencyLimit(64);
        workers.setRejectTasksWhenLimitReached(true);
        workers.setCancelRemainingTasksOnClose(true);
    }

    private BrokerAccount owned(AccountSession login, long accountId) {
        if (!accounts.active(login.userId(), accountId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return new BrokerAccount(accountId);
    }

    @GetMapping
    ApiResponse<List<Notice>> list(
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,
            @PathVariable long accountId, @RequestParam(required = false) Long before) {
        if (before != null && before <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return new ApiResponse<>(inbox.latest(login.userId(), owned(login, accountId), before));
    }

    @PostMapping("/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void read(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,
              @PathVariable long accountId, @PathVariable long id) {
        if (!inbox.read(login.userId(), owned(login, accountId), id))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,
                      HttpSession session, @PathVariable long accountId,
                      @RequestHeader(value = "Last-Event-ID", required = false) Long last,
                      @RequestParam(defaultValue = "0") long after) throws IOException {
        long cursor = last == null ? after : last;
        if (cursor < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var account = owned(login, accountId);
        var emitter = new SseEmitter(streamTimeoutMs);
        emitter.send(SseEmitter.event().comment("connected"));
        Future<?> task;
        try {
            task = workers.submit(() -> deliver(session, login, account, cursor, emitter));
        } catch (TaskRejectedException busy) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        }
        emitter.onCompletion(() -> task.cancel(true));
        emitter.onTimeout(() -> {
            task.cancel(true);
            emitter.complete();
        });
        emitter.onError(error -> task.cancel(true));
        return emitter;
    }

    private boolean valid(HttpSession session, AccountSession login, BrokerAccount account) {
        try {
            return session.getAttribute(AccountSession.ATTRIBUTE) == login && login.consented()
                    && accounts.active(login.userId(), account.id());
        } catch (IllegalStateException expired) {
            return false;
        }
    }

    private void deliver(HttpSession session, AccountSession login, BrokerAccount account,
                         long cursor, SseEmitter emitter) {
        Runnable release = () -> {};
        try {
            if (valid(session, login, account) && subscriptions.isPresent()) {
                var member = new AccountMarketHandshake.Member(session, login, account.id());
                release = subscriptions.get().subscribe(member);
            }
            ExecutionFeedStatus.Snapshot previous = null;
            int idle = 0;
            polling: while (!Thread.currentThread().isInterrupted() && valid(session, login, account)) {
                // Ephemeral, no event ID: never advance the durable notification cursor.
                if (feed.isPresent()) {
                    var current = feed.get().snapshot(login.userId(), account.id());
                    if (current != null && !current.equals(previous)) {
                        emitter.send(SseEmitter.event().name("execution-feed").data(current, MediaType.APPLICATION_JSON));
                        previous = current;
                    }
                }
                var page = inbox.after(login.userId(), account, cursor);
                for (var notice : page) {
                    if (Thread.currentThread().isInterrupted() || !valid(session, login, account)) break polling;
                    emitter.send(SseEmitter.event().name("live-notification").id(Long.toString(notice.id()))
                            .data(notice, MediaType.APPLICATION_JSON));
                    cursor = notice.id();
                }
                if (!page.isEmpty()) idle = 0;
                else if (++idle == 15) {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                    idle = 0;
                }
                if (page.size() < 100) Thread.sleep(1000);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException disconnected) {
            // The servlet container handles write failures. Reconnect uses the last received ID.
            return;
        } catch (RuntimeException unavailable) {
            log.warn("실전 알림 전송 중단 ({})", unavailable.getClass().getSimpleName());
        } finally {
            release.run();
        }
        emitter.complete();
    }

    @Override public void close() { workers.close(); }
}
