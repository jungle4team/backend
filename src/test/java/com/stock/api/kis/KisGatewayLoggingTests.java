package com.stock.api.kis;

import static org.junit.jupiter.api.Assertions.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class KisGatewayLoggingTests {
    @Test void dailyLookupTreatsLedgerLimitAsTemporaryUnavailability() throws Exception {
        var config = new MockKisConfig();
        try (var stub = config.stub()) {
            var gateway = config.localGateway(new JsonMapper(), stub);
            var input = new KisCredentials("REAL", "fixture-key", "fixture-secret", "00123456", "01", "user");
            var token = new KisGateway.Token("fixture-token", Instant.now().plusSeconds(120));
            stub.reply("{\"rt_cd\":\"1\",\"msg_cd\":\"EGW00215\"}");
            var error = assertThrows(ResponseStatusException.class,
                    () -> gateway.dailyOrders(input, token, java.time.LocalDate.now(), "", "", false));
            assertEquals(503, error.getStatusCode().value());
        }
    }

    @Test void onlyTransactionAndSafeErrorCodesReachLogs() throws Exception {
        var config = new MockKisConfig();
        var logger = (Logger) LoggerFactory.getLogger(KisGateway.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try (var stub = config.stub()) {
            var gateway = config.localGateway(new JsonMapper(), stub);
            var input = new KisCredentials("REAL", "fixture-key", "fixture-secret", "12345678", "01", "user");
            var token = new KisGateway.Token("fixture-token", Instant.now().plusSeconds(120));
            stub.reply("{\"rt_cd\":\"1\",\"msg_cd\":\"APBK1234\",\"msg1\":\"fixture-secret\"}");
            assertThrows(ResponseStatusException.class, () -> gateway.balance(input, token, "", "", false));
            stub.reply(500, "{\"msg_cd\":\"EGW00121\\nfixture-token\",\"msg1\":\"12345678\"}", "");
            assertThrows(ResponseStatusException.class, () -> gateway.sellableQuantity(input, token, "0001A0"));
            stub.reply(403, "{\"error_code\":\"EGW00133\",\"error_description\":\"fixture-key\"}", "");
            assertThrows(ResponseStatusException.class, () -> gateway.issue(input));
            assertEquals(3, events.list.size());
            assertEquals("KIS tr_id=TTTC8434R msg_cd=APBK1234", events.list.get(0).getFormattedMessage());
            assertEquals("KIS tr_id=TTTC8408R msg_cd=UNKNOWN", events.list.get(1).getFormattedMessage());
            assertEquals("KIS tr_id=TOKEN msg_cd=EGW00133", events.list.get(2).getFormattedMessage());
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }
}
