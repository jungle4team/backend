package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;
import java.lang.annotation.*;
import org.springframework.context.annotation.*;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Production always reconciles existing orders. Local sessions keep their explicit opt-in. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Profile(KisProfiles.TRADING)
@Conditional(LiveMonitoring.Enabled.class)
@interface LiveMonitoring {
    final class Enabled implements Condition {
        @Override public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            return env.matchesProfiles(KisProfiles.PRODUCTION)
                    || "true".equalsIgnoreCase(env.getProperty("orders.live.enabled"));
        }
    }
}
