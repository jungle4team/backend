package com.stock.api.voice;

import static com.stock.api.voice.VoiceLimits.Start.*;
import static org.junit.jupiter.api.Assertions.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class VoiceLimitsTest {
    private long now;
    private final VoiceLimits limits = new VoiceLimits(() -> now);

    private void started(long user) {
        assertEquals(ACCEPTED,limits.start(user));
        limits.finish(user,true);
    }

    @Test void hourlyWindowRollsAndMembersAreIndependent() {
        started(1);
        now += Duration.ofMinutes(30).toNanos();
        for (int i=1;i<VoiceLimits.HOURLY;i++) started(1);
        assertEquals(HOURLY_LIMIT,limits.start(1));
        started(2);
        now += Duration.ofMinutes(30).toNanos();
        started(1);
        assertEquals(HOURLY_LIMIT,limits.start(1));
    }

    @Test void refusedAttemptsAreReturnedAndOnlyOneRunsAtATime() {
        for (int i=0;i<VoiceLimits.HOURLY*2;i++) {
            assertEquals(ACCEPTED,limits.start(1));
            assertEquals(IN_PROGRESS,limits.start(1));
            limits.finish(1,false);
        }
        started(1);
    }

    @Test void relaySlotsAreBoundedAndReusable() {
        for (int i=0;i<VoiceLimits.RELAYS;i++) assertTrue(limits.enter());
        assertFalse(limits.enter());
        limits.leave();
        assertTrue(limits.enter());
    }
}
