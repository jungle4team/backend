package com.stock.api.auth;

import com.stock.api.common.exception.AccessDenied;
import com.stock.api.kis.KisProfiles;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.servlet.handler.MappedInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
@Profile("!demo & (google | (local & !prod))")
class AccountAccessConfig implements WebMvcConfigurer {
    static final String USER = "currentUser";
    private final UserRepository users;
    private final boolean google;

    AccountAccessConfig(UserRepository users, Environment environment) {
        this.users = users;
        this.google = environment.matchesProfiles("google");
    }

    // Covers both MVC requests and the WebSocket handler mapping before the upgrade.
    @Bean
    @Profile(KisProfiles.PRODUCTION)
    MappedInterceptor productionMarketSession() {
        return new MappedInterceptor(new String[]{"/api/stocks/*/**", "/ws/market",
                "/api/price-alerts", "/api/price-alerts/**", "/api/notifications", "/api/notifications/**"}, new SessionGuard(true));
    }

    @Bean
    @Profile(KisProfiles.ACCOUNT)
    @ConditionalOnProperty(name = "voice.relay.enabled", havingValue = "true")
    MappedInterceptor voiceSessionGuard() {
        return new MappedInterceptor(new String[]{"/__jay/voice", "/__jay/voice/events"}, new SessionGuard(true));
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SessionGuard(true)).addPathPatterns(
                "/api/accounts", "/api/accounts/**", "/api/trading/status",
                "/api/watchlists", "/api/watchlists/**", "/api/briefing/**",
                "/api/auth/privacy", "/api/auth/consents/**");
        if (google) registry.addInterceptor(new SessionGuard(false)).addPathPatterns("/api/auth/**")
                .excludePathPatterns("/api/auth/privacy", "/api/auth/consents/**");
    }

    private final class SessionGuard implements HandlerInterceptor {
        private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
        private final boolean requireConsent;

        SessionGuard(boolean requireConsent) {
            this.requireConsent = requireConsent;
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            response.setHeader("Cache-Control", "no-store");
            var session = request.getSession(false);
            if (session == null || !(session.getAttribute(AccountSession.ATTRIBUTE) instanceof AccountSession member)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
            if (google) {
                User user = users.findById(member.userId()).orElse(null);
                // 다른 세션의 가입 완료로 이 세션의 기존 CSRF 토큰에 새 권한을 부여하지 않는다.
                if (user == null || user.status() == User.Status.WITHDRAWN
                        || member.consented() != (user.status() == User.Status.ACTIVE)) {
                    session.invalidate();
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                }
                request.setAttribute(USER, user);
            }
            if (requireConsent && !member.consented()) {
                throw new AccessDenied(AccessDenied.Reason.CONSENT_REQUIRED);
            }
            if (!SAFE_METHODS.contains(request.getMethod())) {
                String header = request.getHeader("X-CSRF-TOKEN");
                if (header == null || !MessageDigest.isEqual(member.csrfToken().getBytes(StandardCharsets.UTF_8),
                        header.getBytes(StandardCharsets.UTF_8))) {
                    throw new AccessDenied(AccessDenied.Reason.CSRF_INVALID);
                }
            }
            request.setAttribute(AccountSession.ATTRIBUTE, member);
            return true;
        }
    }
}
