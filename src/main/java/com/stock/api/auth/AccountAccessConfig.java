package com.stock.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
@Profile("local & !prod")
class AccountAccessConfig implements WebMvcConfigurer {
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SessionGuard()).addPathPatterns("/api/accounts", "/api/accounts/**");
    }

    private static final class SessionGuard implements HandlerInterceptor {
        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            response.setHeader("Cache-Control", "no-store");
            var session = request.getSession(false);
            if (session == null || !(session.getAttribute(AccountSession.ATTRIBUTE) instanceof AccountSession member)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
            if (!member.consented()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            if ("POST".equals(request.getMethod())) {
                String header = request.getHeader("X-CSRF-TOKEN");
                if (header == null || !MessageDigest.isEqual(member.csrfToken().getBytes(StandardCharsets.UTF_8),
                        header.getBytes(StandardCharsets.UTF_8))) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                }
            }
            request.setAttribute(AccountSession.ATTRIBUTE, member);
            return true;
        }
    }
}
