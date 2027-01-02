package com.stock.api.market.kiwoom;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.http.server.*;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/** Direct TLS and machine credentials only. Each listener accepts exactly one path. */
final class CollectorHandshake implements HandshakeInterceptor {
    private final String path, id;
    private final boolean requireLive;
    private final byte[] authorization, liveToken;

    CollectorHandshake(String path, String id, String token, boolean requireLive, String live) {
        this.path = path;
        this.requireLive = requireLive;
        if (!id.matches("[A-Za-z0-9_-]{1,48}") || !token.matches("[A-Za-z0-9_-]{43,128}"))
            throw new IllegalArgumentException("Invalid collector credentials");
        if (requireLive != !live.isEmpty() || !live.isEmpty() &&
                (!live.matches("[A-Za-z0-9_-]{43,128}") || token.equals(live)))
            throw new IllegalArgumentException("Use distinct live collector credentials");
        liveToken=live.getBytes(StandardCharsets.US_ASCII);
        authorization=("Bearer "+token).getBytes(StandardCharsets.US_ASCII);
        this.id=id;
    }

    @Override public boolean beforeHandshake(ServerHttpRequest req,ServerHttpResponse res,
                                             WebSocketHandler handler,Map<String,Object> attributes) {
        var headers=req.getHeaders();
        var auth=headers.get(HttpHeaders.AUTHORIZATION);
        var secret=headers.get("X-Live-Feed-Token");
        if (!(req instanceof ServletServerHttpRequest servlet && servlet.getServletRequest().isSecure()
                && servlet.getServletRequest().getAttribute("jakarta.servlet.request.cipher_suite") != null)
                || !path.equals(req.getURI().getRawPath())
                || !List.of(id).equals(headers.get("X-Collector-Id"))
                || !requireLive && secret!=null
                || req.getURI().getRawQuery()!=null || headers.containsHeader(HttpHeaders.ORIGIN)
                || headers.containsHeader(HttpHeaders.COOKIE)
                || requireLive && (secret==null || secret.size()!=1 ||
                    !MessageDigest.isEqual(liveToken,secret.getFirst().getBytes(StandardCharsets.US_ASCII)))
                || auth==null || auth.size()!=1
                || !MessageDigest.isEqual(authorization,auth.getFirst().getBytes(StandardCharsets.US_ASCII))) {
            res.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }
        return true;
    }

    @Override public void afterHandshake(ServerHttpRequest req,ServerHttpResponse res,
                                         WebSocketHandler handler,Exception exception) {}
}
