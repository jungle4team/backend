package com.stock.api.kis;

import com.stock.api.market.recovery.MarketRecovery;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in. Live public quotes only, no account or order requests. */
@EnabledIfEnvironmentVariable(named = "KIS_LIVE_QUOTE_FILE", matches = ".+")
class KisLiveTest {
    @Test void subscribeAndReconnect() throws Exception {
        var credentials = new Properties();
        try (var in = Files.newBufferedReader(Path.of(System.getenv("KIS_LIVE_QUOTE_FILE")))) {
            credentials.load(in);
        }
        var results = new LinkedBlockingQueue<String>();
        var listener = new KisMarketSession.Events() {
            @Override public void subscribed(long generation, MarketRecovery.Channel channel, boolean accepted) {
                results.add(generation + " " + channel + " " + accepted);
            }
            @Override public void failure(long generation, String stage) {
                results.add(generation + " failed " + stage);
            }
        };
        try (var client = new KisMarketClient();
             var session = client.open("005930", value(credentials, "KIS_APP_KEY"),
                     value(credentials, "KIS_APP_SECRET"), new MarketRecovery.Policy(5000, 10000, 90000, 12000),
                     CompletableFuture::new, listener)) {
            for (int i = 1; i <= 2; i++) {
                var pending = EnumSet.allOf(MarketRecovery.Channel.class);
                while (!pending.isEmpty()) {
                    String event = results.poll(13, TimeUnit.SECONDS);
                    assertNotNull(event, "KIS subscription timeout");
                    System.out.println("KIS " + event);
                    assertTrue(event.startsWith(i + " ") && event.endsWith(" true"), event);
                    assertTrue(pending.remove(MarketRecovery.Channel.valueOf(event.split(" ")[1])));
                }
                assertEquals(MarketRecovery.State.RECOVERING, session.state());
                if (i == 1) session.reconnect();
            }
        }
    }

    private static String value(Properties p, String name) {
        return p.getProperty(name, "").strip().replaceAll("^[\\\"']|[\\\"']$", "");
    }
}
