package com.stock.api.common.config;

import com.stock.api.kis.KisProfiles;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Observe Boot's traffic signal. A closed context must never reopen for new orders. */
@Component
public final class ServiceTraffic {
    private final ApplicationAvailability availability;
    private final boolean validProfile;
    private final boolean databaseOptional;
    private volatile boolean closing;

    public ServiceTraffic(ApplicationAvailability availability, Environment env) {
        this.availability = availability;
        databaseOptional = env.matchesProfiles("demo & !prod & !mock-orders");
        validProfile = !env.matchesProfiles("prod") || env.matchesProfiles(KisProfiles.PRODUCTION);
    }

    @EventListener(ContextClosedEvent.class)
    public void stopAccepting() { closing = true; }

    public boolean databaseOptional() { return databaseOptional; }

    public boolean accepting() {
        return validProfile && !closing && availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
    }
}
