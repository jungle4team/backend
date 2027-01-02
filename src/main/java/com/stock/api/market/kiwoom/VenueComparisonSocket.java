package com.stock.api.market.kiwoom;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

/** One WSS session, three independent, fenced DB cursors. Never publishes to live market or order channels. */
final class VenueComparisonSocket extends TextWebSocketHandler {
    static final String PATH = "/internal/kiwoom/compare/v1";
    private static final String RUN = VenueComparisonSocket.class.getName();
    private static final int MAX = 512 * 1024;
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");
    private static final Pattern UNSIGNED = Pattern.compile("[0-9]{1,17}");
    private static final Pattern FIELD = Pattern.compile("[+-]?[0-9]{1,17}");
    private static final Pattern EXECUTION = Pattern.compile("[A-Za-z0-9_-]{0,16}");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final String id;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    VenueComparisonSocket(String id, JdbcTemplate db, TransactionTemplate tx, ObjectMapper json, Clock clock) {
        this.id = id;
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
    }

    private record Channel(String name, KiwoomStore store, KiwoomStore.Cursor cursor) {}
    private record Run(Set<String> symbols, Map<Venue, Channel> channels) {}

    @Override public void afterConnectionEstablished(WebSocketSession socket) {
        socket.setTextMessageSizeLimit(MAX);
    }

    @Override protected void handleTextMessage(WebSocketSession socket, TextMessage message) throws IOException {
        try {
            if (message.getPayloadLength() > MAX) throw new IllegalArgumentException();
            var body = JSON.readTree(message.getPayload());
            var session = body.path("sessionUs");
            if (!body.path("v").isIntegralNumber() || !body.path("v").canConvertToInt() || body.path("v").asInt() != 1 ||
                    !session.isIntegralNumber() || !session.canConvertToLong()) throw new IllegalArgumentException();
            var run = (Run) socket.getAttributes().get(RUN);
            long us = session.asLong();
            String type = body.path("type").asString("");
            if (run == null) {
                if (!"HELLO".equals(type)) throw new IllegalArgumentException();
                var started = open(us, body.path("symbols"));
                socket.getAttributes().put(RUN, started);
                var ack = new TreeMap<String, Long>();
                started.channels.forEach((venue, ch) -> ack.put(venue.name(), ch.cursor.ack()));
                reply(socket, us, Map.of("ack", ack));
            } else {
                if (run.channels.get(Venue.KRX).cursor.session() != us) throw new IllegalArgumentException();
                if ("BATCH".equals(type)) {
                    var venue = Venue.valueOf(body.path("venue").asString(""));
                    long ack = append(run, venue, body.path("rows"));
                    reply(socket, us, Map.of("venue", venue.name(), "ack", ack));
                } else if ("SUMMARY".equals(type)) {
                    reply(socket, us, Map.of("totals", summary(run)));
                } else throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException | ArithmeticException | DateTimeException |
                 KiwoomStore.Gap | tools.jackson.core.JacksonException invalid) {
            socket.close(CloseStatus.BAD_DATA);
        } catch (RuntimeException unavailable) {
            socket.close(CloseStatus.SERVER_ERROR);
        }
    }

    private Run open(long us, JsonNode list) {
        if (us < 1_000_000_000_000_000L || KiwoomRow.instant(us).isAfter(clock.instant().plusSeconds(3))
                || !list.isArray() || list.size() != 10) throw new IllegalArgumentException();
        var symbols = new TreeSet<String>();
        for (var node : list) {
            if (!node.isString() || !CODE.matcher(node.asString()).matches() || !symbols.add(node.asString()))
                throw new IllegalArgumentException();
        }
        return tx.execute(status -> {
            var channels = new EnumMap<Venue, Channel>(Venue.class);
            for (var venue : Venue.values()) {
                // A changed roster must never inherit an earlier capture's offsets.
                String name = "compare:" + id + ":" + us + ":" + String.join(",", symbols) + ":" + venue;
                var store = new KiwoomStore(name, db, tx, json, null, venue);
                var cursor = store.connect(us);
                channels.put(venue, new Channel(name, store, cursor));
            }
            return new Run(symbols, channels);
        });
    }

    private long append(Run run, Venue venue, JsonNode rows) {
        if (!rows.isArray() || rows.isEmpty() || rows.size() > 256) throw new IllegalArgumentException();
        var ch = run.channels.get(venue);
        var values = new ArrayList<List<String>>();
        var parsed = new ArrayList<KiwoomRow>();
        String suffix = switch (venue) {
            case KRX -> "";
            case NXT -> "_NX";
            case INTEGRATED -> "_AL";
        };
        var now = clock.instant();
        for (var row : rows) {
            if (!row.isArray() || (row.size() != 19 && row.size() != 72)) throw new IllegalArgumentException();
            var raw = new ArrayList<String>(row.size());
            for (var cell : row) {
                if (!cell.isString() || cell.asString().length() > 20) throw new IllegalArgumentException();
                raw.add(cell.asString());
            }
            boolean trade = raw.getFirst().equals("T");
            int width = trade ? 17 : 70;
            if ((!trade && !raw.getFirst().equals("B")) || raw.size() != width + 2) throw new IllegalArgumentException();
            String code = raw.get(4), key = raw.get(width), fid = raw.getLast();
            String registered = code + suffix;
            if (!run.symbols.contains(code) || !(key.equals(registered) || key.equals("A" + registered)
                    || key.equals("Q" + registered)) || !(trade ? EXECUTION.matcher(fid).matches() : fid.isEmpty()))
                throw new IllegalArgumentException();
            var fields = new ArrayList<>(raw.subList(0, width));
            for (int i = 1; i < width; i++) {
                if (i >= 6 && fields.get(i).isEmpty()) fields.set(i, "0");
                if (!(i < 6 ? UNSIGNED : FIELD).matcher(fields.get(i)).matches()) throw new IllegalArgumentException();
            }
            var result = KiwoomRow.parse(fields, ch.cursor.day(), now, MarketPhase.UNKNOWN, null, venue);
            if (result.received().isBefore(KiwoomRow.instant(ch.cursor.session()))
                    || (!parsed.isEmpty() && result.seq() != parsed.getLast().seq() + 1))
                throw new IllegalArgumentException();
            parsed.add(result);
            values.add(raw);
        }
        return ch.store.append(ch.cursor, values, parsed, ignored -> {}).ack();
    }

    private Map<String, Object> summary(Run run) {
        var result = new TreeMap<String, Object>();
        run.channels.forEach((venue, ch) -> {
            var counts = db.queryForObject("""
                    SELECT ack FROM kiwoom_cursor WHERE collector=? AND feed_id=?
                    """, Long.class, ch.name, ch.cursor.feed());
            var bars = db.queryForList("""
                    SELECT symbol, sum(trades)::bigint AS trades, sum(volume)::bigint AS volume
                    FROM kiwoom_minutes WHERE collector=? GROUP BY symbol ORDER BY symbol
                    """, ch.name);
            result.put(venue.name(), Map.of("rows", counts, "bars", bars));
        });
        return result;
    }

    private static void reply(WebSocketSession socket, long us, Map<String, ?> data) throws IOException {
        var body = new HashMap<String, Object>(data);
        body.put("v", 1);
        body.put("sessionUs", us);
        socket.sendMessage(new TextMessage(JSON.writeValueAsString(body)));
    }
}
