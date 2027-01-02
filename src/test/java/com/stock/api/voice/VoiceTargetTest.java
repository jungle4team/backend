package com.stock.api.voice;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class VoiceTargetTest {
    @Test void productionOnlyAcceptsInternalServiceAndExactOrigin() {
        var token = UUID.randomUUID().toString();
        String base = "http://ai.jay-load.svc.cluster.local:8000";
        String origin = "https://just-say.me";
        try (var target = new VoiceTarget(true,base,origin,token)) {
            assertEquals(base+"/__jay/voice", target.http.toString());
            assertEquals("ws://ai.jay-load.svc.cluster.local:8000/__jay/voice/events",target.events.toString());
            assertFalse(target.toString().contains(token));
        }
        for (var bad : List.of(base+"/redirect",base+"@example.com",base+"?key=value","http://localhost:8000","https://example.com"))
            assertThrows(IllegalStateException.class, () -> new VoiceTarget(true,bad,origin,token));
        assertThrows(IllegalStateException.class, () -> new VoiceTarget(true,base,origin,""));
        assertThrows(IllegalStateException.class, () -> new VoiceTarget(true,base,"http://just-say.me",token));
        assertThrows(IllegalStateException.class, () -> new VoiceTarget(false,base,origin,token));
    }
}
