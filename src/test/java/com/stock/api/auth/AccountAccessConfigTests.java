package com.stock.api.auth;

import static org.junit.jupiter.api.Assertions.*;

import com.stock.api.common.exception.AccessDenied;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;

class AccountAccessConfigTests {
    @Test void onlySafeMethodsSkipCsrfAndAllMethodsStillRequireConsent() throws Exception {
        var registry = new InterceptorRegistry() {
            MappedInterceptor guard() {
                return (MappedInterceptor) getInterceptors().getFirst();
            }
        };
        new AccountAccessConfig(org.mockito.Mockito.mock(UserRepository.class),
                new org.springframework.mock.env.MockEnvironment()).addInterceptors(registry);
        var guard = registry.guard();
        var session = new AccountSession(1, true);
        var response = new MockHttpServletResponse();
        for (String method : List.of("GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE", "TRACE")) {
            var request = new MockHttpServletRequest(method, "/api/accounts/1");
            request.getSession().setAttribute(AccountSession.ATTRIBUTE, new AccountSession(1, false));
            assertThrows(AccessDenied.class, () -> guard.preHandle(request, response, this));
            request.getSession().setAttribute(AccountSession.ATTRIBUTE, session);
            if (!List.of("GET", "HEAD", "OPTIONS").contains(method)) {
                assertThrows(AccessDenied.class, () -> guard.preHandle(request, response, this));
                request.addHeader("X-CSRF-TOKEN", "wrong");
                assertThrows(AccessDenied.class, () -> guard.preHandle(request, response, this));
                request.removeHeader("X-CSRF-TOKEN");
                request.addHeader("X-CSRF-TOKEN", session.csrfToken());
            }
            assertTrue(guard.preHandle(request, response, this));
        }
    }
}
