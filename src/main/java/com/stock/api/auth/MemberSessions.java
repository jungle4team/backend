package com.stock.api.auth;

import jakarta.servlet.http.HttpSession;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/** One application instance owns all the HTTP sessions and WebSocket principals. */
@Component
@Profile("google & !demo")
class MemberSessions {
    record Withdrawn(long userId) {}
    private final ConcurrentHashMap<Long, Set<HttpSession>> sessions = new ConcurrentHashMap<>();
    private final UserRepository users;

    MemberSessions(UserRepository users) {
        this.users = users;
    }

    void bind(HttpSession session, long userId, boolean registered) {
        session.removeAttribute(AccountSession.ATTRIBUTE);
        session.setAttribute(AccountSession.ATTRIBUTE, new AccountSession(userId, registered, this));
        // Withdrawal may have committed between OIDC lookup and registration of this session.
        if (users.findById(userId).isEmpty()) {
            session.invalidate();
            throw new IllegalStateException("Member no longer exists");
        }
    }

    void added(long userId, HttpSession session) {
        sessions.compute(userId, (id, current) -> {
            var group = current == null ? new HashSet<HttpSession>() : current;
            group.add(session);
            return group;
        });
    }

    void removed(long userId, HttpSession session) {
        sessions.computeIfPresent(userId, (id, current) -> {
            current.remove(session);
            return current.isEmpty() ? null : current;
        });
    }

    @TransactionalEventListener
    public void withdrawn(Withdrawn event) {
        var group = sessions.remove(event.userId());
        if (group == null) return;
        for (var session : group) {
            try {
                session.invalidate();
            } catch (IllegalStateException alreadyExpired) {
                // Logout or expiry won the race.
            }
        }
    }
}
