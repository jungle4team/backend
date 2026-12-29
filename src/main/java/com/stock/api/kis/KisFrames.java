package com.stock.api.kis;

import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.OrderBook;
import java.util.Map;
import java.util.function.Function;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class KisFrames {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String EXECUTIONS = "H0STCNI0";

    record Route(String symbol, Venue venue, Channel channel) {}

    private enum Feed {
        H0STCNT0(Venue.KRX, Channel.TRADE, 47),
        H0NXCNT0(Venue.NXT, Channel.TRADE, 47),
        H0UNCNT0(Venue.INTEGRATED, Channel.TRADE, 47),
        H0STASP0(Venue.KRX, Channel.BOOK, 63),
        H0NXASP0(Venue.NXT, Channel.BOOK, 62, 65),
        H0UNASP0(Venue.INTEGRATED, Channel.BOOK, 66);

        final Venue venue;
        final Channel channel;
        final int[] widths;

        Feed(Venue venue, Channel channel, int... widths) {
            this.venue = venue;
            this.channel = channel;
            this.widths = widths;
        }

        static Feed byId(String tr) {
            for (var feed : values()) if (feed.name().equals(tr)) return feed;
            return null;
        }

        int width(String[] fields, int count) {
            if (count > 0 && count <= 1000) {
                for (int width : widths) {
                    if (fields.length == count * width || fields.length == count * width + 1
                            && fields[fields.length - 1].isEmpty()) return width;
                }
            }
            throw new IllegalArgumentException("Unexpected KIS record layout for " + name());
        }
    }

    interface Receiver {
        default void executionAck(JsonNode ack) {}
        default void encrypted(String count, String payload) {}
        void pong(String payload);
        void ack(Channel channel, boolean success);
        default void released(Channel channel) {}
        void trade(TradeTick tick);
        void book(OrderBook book);
    }

    static String subscription(String approval, String symbol, Channel channel) {
        return subscription(approval, symbol, channel, true);
    }

    static String subscription(String approval, String symbol, Channel channel, boolean register) {
        return subscription(approval, new Route(symbol, Venue.KRX, channel), register);
    }

    static String subscription(String approval, Route route, boolean register) {
        String tr = java.util.Arrays.stream(Feed.values())
                .filter(feed -> feed.venue == route.venue() && feed.channel == route.channel())
                .findFirst().orElseThrow().name();
        return subscription(approval, tr, route.symbol(), register);
    }

    static String executionSubscription(String approval, String htsId) {
        return subscription(approval, EXECUTIONS, htsId, true);
    }

    private static String subscription(String approval, String tr, String key, boolean register) {
        return JSON.writeValueAsString(Map.of(
                "header", Map.of("approval_key", approval, "custtype", "P",
                        "tr_type", register ? "1" : "2", "content-type", "utf-8"),
                "body", Map.of("input", Map.of("tr_id", tr, "tr_key", key))));
    }

    static void read(String message, String symbol, Receiver receiver) {
        route(message, receiver, key -> symbol.equals(key) ? receiver : null);
    }

    /** Dispatch each record in a batch independently. Unkeyed errors belong to the connection. */
    static void route(String message, Receiver connection, Function<String, Receiver> lookup) {
        routeMarkets(message, connection, r -> r.venue() == Venue.KRX ? lookup.apply(r.symbol()) : null);
    }

    static void routeMarkets(String message, Receiver connection, Function<Route, Receiver> lookup) {
        if (message.startsWith("{")) {
            var json = JSON.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(message);
            var header = json.path("header");
            String tr = header.path("tr_id").asString("");
            if (tr.equals("PINGPONG")) {
                connection.pong(message);
                return;
            }
            if (EXECUTIONS.equals(tr) || (tr.isEmpty() && "1".equals(json.at("/body/rt_cd").asString("")))) {
                connection.executionAck(json);
                return;
            }
            var feed = Feed.byId(tr);
            if (feed == null) return;
            var channel = feed.channel;
            var body = json.path("body");
            boolean success = "0".equals(body.path("rt_cd").asString(""))
                    && "OPSP0000".equals(body.path("msg_cd").asString(""));
            String key = header.path("tr_key").asString("");
            var receiver = key.isEmpty() && !success ? connection : lookup.apply(new Route(key, feed.venue, channel));
            if (receiver == null) return;
            if ("0".equals(body.path("rt_cd").asString("")) && "OPSP0001".equals(body.path("msg_cd").asString("")))
                receiver.released(channel);
            else receiver.ack(channel, success);
            return;
        }
        String[] parts = message.split("\\|", 4);
        if (parts.length != 4) return;
        if ("1".equals(parts[0]) && EXECUTIONS.equals(parts[1])) {
            connection.encrypted(parts[2], parts[3]);
            return;
        }
        if (!"0".equals(parts[0])) return;
        var feed = Feed.byId(parts[1]);
        if (feed == null) return;
        int count = Integer.parseInt(parts[2]);
        String[] fields = parts[3].split("\\^", -1);
        int width = feed.width(fields, count);
        for (int i = 0; i < count * width; i += width) {
            var receiver = lookup.apply(new Route(fields[i], feed.venue, feed.channel));
            if (receiver == null) continue;
            var row = new KisQuote(fields, i);
            if (feed.channel == Channel.TRADE) receiver.trade(row.trade());
            else receiver.book(row.book(feed.venue));
        }
    }
}
