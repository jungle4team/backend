package com.stock.api.order.mock;

import com.stock.api.kis.ReplayMarketProvider;
import com.stock.api.market.recovery.MarketRecovery.Policy;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.order.port.OrderGateway.VirtualAccount;
import com.stock.api.order.port.VirtualBalanceReader.Balance;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Explicit offline test entry point. Never started by the web application. */
public final class MockReplayMain {
    private MockReplayMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("Expected tape, port, virtual UUID and initial KRW");
        var seed = new Balance(new VirtualAccount(UUID.fromString(args[2])), Long.parseLong(args[3]), 0, Map.of());
        var receiver = new AtomicReference<MockOrderServer>();
        try (var replay = new ReplayMarketProvider(Path.of(args[0]), 1, new Policy(5000, 10000, 90000, 12000),
                    event -> {
                        if (event instanceof MarketEvent.Book book) receiver.get().onBook(book);
                    });
             var server = new MockOrderServer(Integer.parseInt(args[1]), System.getenv("MOCK_ORDER_TOKEN"),
                     replay, 1, seed)) {
            receiver.set(server);
            var input = new BufferedReader(new InputStreamReader(System.in));
            System.out.println("Local mock orders on port " + server.port() + " (paused, 1/2/5/pause/quit)");
            for (String line; (line = input.readLine()) != null;) {
                switch (line.strip()) {
                    case "quit" -> { return; }
                    case "pause" -> replay.pause();
                    case "1", "2", "5" -> {
                        if (!replay.finished()) replay.play(Integer.parseInt(line.strip()));
                    }
                    default -> System.out.println("Use 1/2/5/pause/quit");
                }
            }
        }
    }
}
