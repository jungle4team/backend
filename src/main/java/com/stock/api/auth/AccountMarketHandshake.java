package com.stock.api.auth;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

/** Only an existing, consented HTTP login can mint a market principal. */
public final class AccountMarketHandshake extends DefaultHandshakeHandler implements HandshakeInterceptor {
    private static final String KEY = Member.class.getName();

    public static final class Member implements Principal {
        private final HttpSession session;
        private final AccountSession login;

        private final Long account;

        private Member(HttpSession session, AccountSession login) { this(session, login, null); }

        Member(HttpSession session, AccountSession login, Long account) {
            this.account = account;
            this.session = session;
            this.login = login;
        }

        @Override public String getName() { return "market-member"; }
        public long userId() { return login.userId(); }
        public boolean belongsTo(AccountSession current) { return login == current && valid(); }

        public boolean permits(long accountId) { return account == null || account == accountId; }

        public boolean valid() {
            try {
                return session.getAttribute(AccountSession.ATTRIBUTE) == login && login.consented();
            } catch (IllegalStateException expired) {
                return false;
            }
        }
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        response.getHeaders().setCacheControl(CacheControl.noStore());
        if (!(request instanceof ServletServerHttpRequest servlet) || request.getURI().getRawQuery() != null) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }
        try {
            var session = servlet.getServletRequest().getSession(false);
            if (session != null && session.getAttribute(AccountSession.ATTRIBUTE) instanceof AccountSession login) {
                if (!login.consented()) {
                    response.setStatusCode(HttpStatus.FORBIDDEN);
                    return false;
                }
                attributes.put(KEY, new Member(session, login));
                return true;
            }
        } catch (IllegalStateException expired) {
            // The HTTP session can disappear during the upgrade.
        }
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return false;
    }

    @Override protected Principal determineUser(ServerHttpRequest request, WebSocketHandler handler,
                                                Map<String, Object> attributes) {
        return (Member) attributes.get(KEY);
    }

    @Override public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                         WebSocketHandler handler, Exception failure) {}
}
