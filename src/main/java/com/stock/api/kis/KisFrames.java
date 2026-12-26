package com.stock.api.kis;

import com.stock.api.market.recovery.MarketRecovery.Channel;
import com.stock.api.market.model.TradeTick;
import com.stock.api.market.model.OrderBook;
import java.util.Map;
import java.util.function.Function;
import tools.jackson.databind.ObjectMapper;

final class KisFrames {
    private static final ObjectMapper JSON = new ObjectMapper();

    interface Receiver {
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
        String tr = channel == Channel.TRADE ? "H0STCNT0" : "H0STASP0";
        return JSON.writeValueAsString(Map.of(
                "header", Map.of("approval_key", approval, "custtype", "P",
                        "tr_type", register ? "1" : "2", "content-type", "utf-8"),
                "body", Map.of("input", Map.of("tr_id", tr, "tr_key", symbol))));
    }

    static void read(String message, String symbol, Receiver receiver) {
        route(message, receiver, key -> symbol.equals(key) ? receiver : null);
    }

    /** Dispatch each record in a batch independently. Unkeyed errors belong to the connection. */
    static void route(String message, Receiver connection, Function<String, Receiver> lookup) {
        if (message.startsWith("{")) {
            var json = JSON.readTree(message);
            var header = json.path("header");
            String tr = header.path("tr_id").asString("");
            if (tr.equals("PINGPONG")) {
                connection.pong(message);
                return;
            }
            Channel channel = channel(tr);
            if (channel == null) return;
            var body = json.path("body");
            boolean success = "0".equals(body.path("rt_cd").asString(""))
                    && "OPSP0000".equals(body.path("msg_cd").asString(""));
            String key = header.path("tr_key").asString("");
            var receiver = key.isEmpty() && !success ? connection : lookup.apply(key);
            if (receiver == null) return;
            if ("0".equals(body.path("rt_cd").asString("")) && "OPSP0001".equals(body.path("msg_cd").asString("")))
                receiver.released(channel);
            else receiver.ack(channel, success);
            return;
        }
        String[] parts = message.split("\\|", 4);
        if (parts.length != 4 || !"0".equals(parts[0])) return;
        Channel channel = channel(parts[1]);
        if (channel == null) return;
        int count = Integer.parseInt(parts[2]);
        String[] fields = parts[3].split("\\^", -1);
        int width = channel == Channel.TRADE ? KisLayout.Trade.WIDTH : KisLayout.Book.WIDTH;
        if (count < 1 || count > 1000 || count * width != fields.length) {
            throw new IllegalArgumentException("Unexpected KIS record layout");
        }
        for (int i = 0; i < fields.length; i += width) {
            var receiver = lookup.apply(fields[i]);
            if (receiver == null) continue;
            var row = new KisQuote(fields, i);
            if (channel == Channel.TRADE) receiver.trade(row.trade());
            else receiver.book(row.book());
        }
    }

    private static Channel channel(String id) {
        return switch (id) {
            case "H0STCNT0" -> Channel.TRADE;
            case "H0STASP0" -> Channel.BOOK;
            default -> null;
        };
    }
}
