package com.stock.api.voice;

import com.stock.api.auth.AccountSession;
import com.stock.api.kis.KisProfiles;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@Profile(KisProfiles.ACCOUNT)
@ConditionalOnProperty(name = "voice.relay.enabled", havingValue = "true")
final class VoiceHttp {
    private static final int MAX_SDP = 65536;
    private static final Duration SETTINGS = Duration.ofSeconds(5), SESSION = Duration.ofSeconds(30);
    private static final String CONNECTION = "X-Jay-Voice-Connection-Id";
    private final VoiceTarget target;
    private final VoiceLimits limits;

    VoiceHttp(VoiceTarget target, VoiceLimits limits) {
        this.target = target;
        this.limits = limits;
    }

    @RequestMapping(value = VoiceTarget.PATH, method = {RequestMethod.GET, RequestMethod.POST})
    ResponseEntity<byte[]> relay(HttpServletRequest request,
            @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession login) throws IOException {
        boolean post = "POST".equals(request.getMethod());
        if (!post && !"GET".equals(request.getMethod())) throw new ResponseStatusException(METHOD_NOT_ALLOWED);
        if (request.getQueryString() != null) throw new ResponseStatusException(BAD_REQUEST);
        var origin = one(request, "Origin");
        if (!"1".equals(one(request,"X-Jay-Voice")) || (post || origin != null) && !target.origin.equals(origin))
            throw new ResponseStatusException(FORBIDDEN);

        var upstream = HttpRequest.newBuilder(target.http).timeout(post ? SESSION : SETTINGS)
                .header("Authorization",target.authorization()).header("X-Jay-Voice","1");
        if (origin != null) upstream.header("Origin",origin);
        if (post) {
            if (!"application/sdp".equals(one(request,"Content-Type")) || request.getHeader("Content-Encoding") != null)
                throw new ResponseStatusException(UNSUPPORTED_MEDIA_TYPE);
            String connection = one(request,CONNECTION);
            if (connection != null) {
                if (!connection.matches("[A-Za-z0-9_.~-]{1,256}")) throw new ResponseStatusException(BAD_REQUEST);
                upstream.header(CONNECTION,connection);
            }
            if (request.getContentLengthLong() > MAX_SDP) throw new ResponseStatusException(CONTENT_TOO_LARGE);
            var body = request.getInputStream().readNBytes(MAX_SDP + 1);
            if (body.length > MAX_SDP) throw new ResponseStatusException(CONTENT_TOO_LARGE);
            if (body.length == 0) throw new ResponseStatusException(BAD_REQUEST);
            upstream.header("Content-Type","application/sdp").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        }

        if (!limits.enter()) return refuse(SERVICE_UNAVAILABLE,"지금 음성 요청이 많아요. 잠시 후 다시 시도해 주세요.");
        try {
            return post ? start(upstream.build(),request,login) : exchange(upstream.build(),request,login);
        } finally {
            limits.leave();
        }
    }

    private ResponseEntity<byte[]> start(HttpRequest upstream, HttpServletRequest request, AccountSession login) {
        switch (limits.start(login.userId())) {
            case IN_PROGRESS -> { return refuse(CONFLICT,"이미 음성 연결을 준비 중이에요."); }
            case HOURLY_LIMIT -> {
                return refuse(TOO_MANY_REQUESTS,"음성은 1시간에 " + VoiceLimits.HOURLY + "번까지 시작할 수 있어요. 잠시 후 다시 시도해 주세요.");
            }
            case ACCEPTED -> {}
        }
        boolean counted = true;
        try {
            var reply = exchange(upstream,request,login);
            counted = !reply.getStatusCode().isError();
            return reply;
        } catch (ResponseStatusException e) {
            counted = !(e.getCause() instanceof ConnectException || e.getCause() instanceof HttpConnectTimeoutException);
            throw e;
        } finally {
            limits.finish(login.userId(),counted);
        }
    }

    private static ResponseEntity<byte[]> refuse(HttpStatus status, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                .body(("{\"error\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8));
    }

    private ResponseEntity<byte[]> exchange(HttpRequest upstream, HttpServletRequest request, AccountSession login) {
        // Never forward browser cookies, CSRF, inbound Authorization, redirects or upstream cookies.
        var call = target.client.sendAsync(upstream, info -> new JsonBytes());
        try {
            var result = call.get(upstream.timeout().orElse(SESSION).toSeconds(),TimeUnit.SECONDS);
            int status = result.statusCode();
            String type = result.headers().firstValue("content-type").orElse("").split(";",2)[0].trim();
            if ((status != 200 && (status < 400 || status > 599)) || !"application/json".equalsIgnoreCase(type))
                throw new ResponseStatusException(BAD_GATEWAY);
            if (!stillSignedIn(request,login)) throw new ResponseStatusException(UNAUTHORIZED);
            return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON).body(result.body());
        } catch (TimeoutException e) {
            throw new ResponseStatusException(GATEWAY_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        } catch (ExecutionException e) {
            throw new ResponseStatusException(e.getCause() instanceof HttpTimeoutException ? GATEWAY_TIMEOUT : BAD_GATEWAY,
                    null, e.getCause());
        } finally {
            if (!call.isDone()) call.cancel(true);
        }
    }

    private static boolean stillSignedIn(HttpServletRequest request, AccountSession login) {
        try {
            var session = request.getSession(false);
            return session != null && session.getAttribute(AccountSession.ATTRIBUTE) == login;
        } catch (IllegalStateException expired) {
            return false;
        }
    }

    private static String one(HttpServletRequest request,String name) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size()>1) throw new ResponseStatusException(BAD_REQUEST);
        return values.isEmpty() ? null : values.getFirst();
    }

    /** Limit chunked AI replies too. Do not report upstream response bodies in exceptions. */
    private static final class JsonBytes implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> bytes = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining = 256 * 1024;
        public CompletionStage<byte[]> getBody() { return bytes.getBody(); }
        public void onSubscribe(Flow.Subscription s) { subscription=s; bytes.onSubscribe(s); }
        public void onNext(List<ByteBuffer> part) {
            for (var buffer:part) {
                if (buffer.remaining()>remaining) {
                    subscription.cancel();
                    bytes.onError(new IOException("Voice response too large"));
                    return;
                }
                remaining-=buffer.remaining();
            }
            bytes.onNext(part);
        }
        public void onError(Throwable error) { bytes.onError(error); }
        public void onComplete() { bytes.onComplete(); }
    }
}
