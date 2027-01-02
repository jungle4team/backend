package com.stock.api.voice;

import com.stock.api.auth.AccountMarketHandshake;
import com.stock.api.kis.KisProfiles;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.web.socket.config.annotation.*;

@Configuration(proxyBeanMethods = false)
@EnableWebSocket
@Profile(KisProfiles.ACCOUNT)
@ConditionalOnProperty(name = "voice.relay.enabled", havingValue = "true")
class VoiceConfiguration {
    @Bean
    VoiceTarget voiceTarget(Environment env, @Value("${voice.ai.url:}") String address,
                             @Value("${voice.allowed.origin:}") String origin,
                             @Value("${voice.backend.token:}") String token) {
        return new VoiceTarget(env.matchesProfiles("prod"), address, origin, token);
    }

    @Bean
    VoiceLimits voiceLimits() { return new VoiceLimits(); }

    @Bean
    VoiceSocket voiceSocket(VoiceTarget target, VoiceLimits limits) { return new VoiceSocket(target, limits); }

    @Bean
    WebSocketConfigurer voiceRoutes(VoiceTarget target, VoiceSocket socket) {
        var member = new AccountMarketHandshake();
        return registry -> registry.addHandler(socket, VoiceTarget.EVENTS)
                .addInterceptors(member, socket).setHandshakeHandler(member).setAllowedOrigins(target.origin);
    }
}

/** Fixed destinations only. The browser never supplies the host, credentials or an upstream path. */
final class VoiceTarget implements AutoCloseable {
    static final String PATH = "/__jay/voice";
    static final String EVENTS = PATH + "/events";
    static final Duration CONNECT = Duration.ofSeconds(5);
    static final String SERVICE = "ai.jay-load.svc.cluster.local:8000";
    final URI http, events;
    final String origin;
    private final String token;
    final HttpClient client;

    VoiceTarget(boolean prod, String base, String origin, String token) {
        boolean accepted = prod
                ? (base.equals("http://" + SERVICE) || base.equals("https://" + SERVICE))
                    && origin.equals("https://just-say.me")
                : loopback(base) && loopback(origin);
        if (!accepted || !token.matches("[a-zA-Z0-9._~+/=-]{32,512}"))
            throw new IllegalStateException("Invalid voice destination, allowed origin or shared credential");
        this.origin = origin;
        this.token = token;
        http = URI.create(base + PATH);
        events = URI.create("ws" + base.substring(4) + EVENTS);
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT).followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY).build();
    }

    private static boolean loopback(String address) {
        return address.matches("https?://(127[.]0[.]0[.]1|localhost):[1-9][0-9]{0,4}")
                && URI.create(address).getPort() <= 65535;
    }

    String authorization() { return "Bearer " + token; }

    @Override public void close() { client.shutdownNow(); }
}
