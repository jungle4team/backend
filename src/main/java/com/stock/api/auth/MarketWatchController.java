package com.stock.api.auth;

import com.stock.api.alert.MarketWatch;
import com.stock.api.alert.MarketWatch.Notice;
import com.stock.api.alert.MarketWatchStore;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import static org.springframework.http.HttpStatus.*;

@RestController
@Profile(KisProfiles.PRODUCTION)
@RequestMapping("/api")
final class MarketWatchController implements AutoCloseable {
    private final MarketWatchStore store;
    private final UserRepository users;
    private final SimpleAsyncTaskExecutor streams=new SimpleAsyncTaskExecutor("market-alert-sse-");

    MarketWatchController(MarketWatchStore store, UserRepository users) {
        this.store=store;
        this.users=users;
        streams.setVirtualThreads(true);
        streams.setConcurrencyLimit(64);
        streams.setRejectTasksWhenLimitReached(true);
        streams.setCancelRemainingTasksOnClose(true);
    }

    @PostMapping("/price-alerts")
    ApiResponse<MarketWatch> register(@RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,
                                      @RequestBody MarketWatch.Request request) {
        return new ApiResponse<>(store.create(login.userId(),request));
    }
    @GetMapping("/price-alerts")
    ApiResponse<List<MarketWatch>> list(@RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login) {
        return new ApiResponse<>(store.list(login.userId()));
    }
    @PostMapping("/price-alerts/{id}/{action:PAUSE|RESUME}")
    ApiResponse<MarketWatch> change(@RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,
                                     @PathVariable UUID id,@PathVariable String action) {
        return new ApiResponse<>(store.change(login.userId(),id,"RESUME".equals(action)));
    }
    @DeleteMapping("/price-alerts/{id}")
    @ResponseStatus(NO_CONTENT)
    void delete(@RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,@PathVariable UUID id) {
        store.delete(login.userId(),id);
    }

    @GetMapping("/notifications")
    ApiResponse<List<Notice>> inbox(@RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,
                                     @RequestParam(required=false) Long before) {
        if (before!=null && before<=0) throw new ResponseStatusException(BAD_REQUEST);
        return new ApiResponse<>(store.inbox(login.userId(),before));
    }
    @PostMapping("/notifications/{id}/read")
    ApiResponse<Notice> read(@RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,@PathVariable long id) {
        return new ApiResponse<>(store.read(login.userId(),id));
    }

    @GetMapping(value="/notifications/stream",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(@RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login,HttpSession session,
            @RequestHeader(value="Last-Event-ID",required=false) Long last,
            @RequestParam(defaultValue="0") long after) throws IOException {
        long cursor=last==null?after:last;
        if (cursor<0) throw new ResponseStatusException(BAD_REQUEST);
        var emitter=new SseEmitter(360000L);
        try {
            var task=streams.submit(()->deliver(emitter,login,session,cursor));
            emitter.onCompletion(()->task.cancel(true));
            emitter.onTimeout(()->task.cancel(true));
            emitter.onError(e->task.cancel(true));
        } catch (TaskRejectedException busy) { throw new ResponseStatusException(TOO_MANY_REQUESTS); }
        emitter.send(SseEmitter.event().comment("connected"));
        return emitter;
    }

    private void deliver(SseEmitter out,AccountSession login,HttpSession session,long cursor) {
        try {
            int idle=0;
            while (!Thread.currentThread().isInterrupted() && session.getAttribute(AccountSession.ATTRIBUTE)==login &&
                    users.findById(login.userId()).map(u->u.status()==User.Status.ACTIVE).orElse(false)) {
                var page=store.after(login.userId(),cursor);
                for (var event:page) {
                    if (session.getAttribute(AccountSession.ATTRIBUTE)!=login) { out.complete(); return; }
                    out.send(SseEmitter.event().name("market-alert").id(Long.toString(event.id()))
                            .data(event, MediaType.APPLICATION_JSON));
                    cursor=event.id();
                }
                if (!page.isEmpty()) idle=0;
                else if (++idle>=15) { out.send(SseEmitter.event().comment("keepalive")); idle=0; }
                if (page.size()<100) Thread.sleep(1000);
            }
        } catch (IOException closed) { return; }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        catch (RuntimeException revoked) { /* close, never bypass revalidation */ }
        out.complete();
    }

    @Override public void close() { streams.close(); }
}
