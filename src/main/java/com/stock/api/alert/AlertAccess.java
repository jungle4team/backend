package com.stock.api.alert;

import jakarta.servlet.http.HttpServletRequest;
import java.util.function.ToLongFunction;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.UNAUTHORIZED;

/** Resolve the verified server session and consent. Never use a request parameter for identity. */
@FunctionalInterface
public interface AlertAccess {
    long currentUserId();

    /** Use a request-scoped proxy. Only the authentication guard may populate this request attribute
     * after login, consent and (on POST) CSRF checks. A raw session attribute is insufficient. */
    static <T> AlertAccess verifiedRequest(HttpServletRequest request, String attribute,
                                          Class<T> type, ToLongFunction<T> userId) {
        return () -> {
            var member = request.getAttribute(attribute);
            if (!type.isInstance(member)) throw new ResponseStatusException(UNAUTHORIZED);
            long id = userId.applyAsLong(type.cast(member));
            if (id <= 0) throw new ResponseStatusException(UNAUTHORIZED);
            return id;
        };
    }
}
