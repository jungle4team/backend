package com.stock.api.order.execution;

import com.stock.api.market.model.StockSymbol;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.Side;
import com.stock.api.order.port.OrderGateway.State;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Domestic stock messages after transport decoding. No customer fields leave the parser. */
public final class KisExecutions {
    private KisExecutions() {}

    public record Scope(BrokerAccount account, LocalDate day) {
        public Scope {
            Objects.requireNonNull(account);
            Objects.requireNonNull(day);
        }
    }

    public record Id(Scope scope, String branch, String number) {
        public Id {
            Objects.requireNonNull(scope);
            branch = digits(branch);
            number = digits(number);
            require(!number.matches("0+"));
        }

        @Override public String toString() { return "Id[redacted]"; }
    }

    public record Order(Id id, Optional<String> original, String symbol, Side side, long quantity) {
        public Order {
            Objects.requireNonNull(id);
            Objects.requireNonNull(side);
            original = original.map(KisExecutions::digits).filter(n -> !n.matches("0+"));
            require(!original.orElse("").equals(id.number()) && StockSymbol.valid(symbol) && quantity > 0);
        }

        @Override public String toString() { return "Order[redacted]"; }
    }

    public enum Action { NEW, REVISE, CANCEL, UNKNOWN }
    public enum Event { RECEIVED, CONFIRMED, REJECTED, FILL, UNKNOWN }

    public record Notice(Order order, String receiptCode, Event event, LocalTime time, long quantity, long price) {
        public Notice {
            Objects.requireNonNull(order);
            require(receiptCode.matches("[0-9]{0,2}"));
            Objects.requireNonNull(event);
            Objects.requireNonNull(time);
            require(event == Event.FILL ? quantity > 0 && quantity <= order.quantity() && price > 0
                    : quantity == 0 && price == 0);
        }

        // RCTF_CLS has no verified mapping to the REST request codes.
        public Action action() { return Action.UNKNOWN; }
    }

    public record Snapshot(Order order, long filled, long remaining, long canceled, long rejected, String exchange,
                           Long filledAmountKrw) {
        public Snapshot(Order order, long filled, long remaining, long canceled, long rejected, String exchange) {
            this(order, filled, remaining, canceled, rejected, exchange, null);
        }

        public Snapshot(Order order, long filled, long remaining, long canceled, long rejected) {
            this(order, filled, remaining, canceled, rejected, "KRX");
        }

        public Snapshot {
            Objects.requireNonNull(exchange);
            require(filledAmountKrw == null || filled > 0 && filledAmountKrw >= filled);
            long total = order.quantity();
            require(filled >= 0 && filled <= total && remaining >= 0 && remaining <= total - filled
                    && canceled >= 0 && canceled <= total - filled - remaining
                    && rejected >= 0 && rejected == total - filled - remaining - canceled);
            require(rejected == 0 || rejected == total);
        }

        public State state() {
            if (rejected == order.quantity()) return State.REJECTED;
            if (filled == order.quantity()) return State.FILLED;
            if (remaining == 0) return State.CANCELED;
            return filled == 0 ? State.OPEN : State.PARTIALLY_FILLED;
        }
    }

    /** Exactly one decrypted H0STCNI0/H0STCNI9 record. Day and account binding come from the session. */
    public static Notice notice(Scope scope, String expectedAccount, String plaintext) {
        try {
            String[] f = plaintext.split("\\^", -1);
            require(f.length == 26 && expectedAccount.matches("[0-9]{10}") && expectedAccount.equals(f[1].strip()));
            var order = order(scope, f[15], f[2], f[3], f[8], f[4], f[16]);
            require(f[12].equals("0") || f[12].equals("1"));
            Event event = switch (f[13]) {
                case "2" -> {
                    require(f[12].equals("0"));
                    yield Event.FILL;
                }
                case "1" -> f[12].equals("1") ? Event.REJECTED : switch (f[14]) {
                    case "1" -> Event.RECEIVED;
                    case "2" -> Event.CONFIRMED;
                    default -> Event.UNKNOWN;
                };
                default -> throw invalid();
            };
            var time = LocalTime.parse(f[11], DateTimeFormatter.ofPattern("HHmmss")
                    .withResolverStyle(java.time.format.ResolverStyle.STRICT));
            return new Notice(order, f[5].strip(), event, time, event == Event.FILL ? amount(f[9]) : 0,
                    event == Event.FILL ? amount(f[10]) : 0);
        } catch (RuntimeException ignored) {
            throw invalid();
        }
    }

    /** Single-day inquire-daily-ccld page. output2 contains cross-order totals. */
    public static List<Snapshot> daily(ObjectMapper mapper, Scope scope, String json) {
        return daily(scope, dailyRoot(mapper, json).path("output1"), VerifiedCancellations.NONE);
    }

    static JsonNode dailyRoot(ObjectMapper mapper, String json) {
        try {
            JsonNode root = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(json);
            require("0".equals(field(root, "rt_cd")) && root.path("output1").isArray());
            return root;
        } catch (RuntimeException ignored) {
            throw invalid();
        }
    }

    static List<Snapshot> daily(Scope scope, Iterable<JsonNode> rows, VerifiedCancellations cancellations) {
        try {
            var result = new LinkedHashMap<Id, Snapshot>();
            for (var row : rows) {
                require(scope.day().format(DateTimeFormatter.BASIC_ISO_DATE).equals(field(row, "ord_dt")));
                var order = order(scope, field(row, "ord_gno_brno"), field(row, "odno"),
                        field(row, "orgn_odno"), field(row, "pdno"), field(row, "sll_buy_dvsn_cd"),
                        field(row, "ord_qty"));
                long filled = amount(field(row, "tot_ccld_qty"));
                long remaining = amount(field(row, "rmn_qty"));
                long rejected = amount(field(row, "rjct_qty"));
                var cancellation = cancellations.forRow(row);
                long canceled = cancellation.quantity();
                require(cancellation.flagged() == (canceled > 0));
                // Historical KRX fixtures omit this field. An NXT order always requires explicit NXT proof.
                String exchange = row.has("excg_id_dvsn_cd") ? field(row, "excg_id_dvsn_cd") : "KRX";
                var snapshot = new Snapshot(order, filled, remaining, canceled, rejected, exchange,
                        filledAmount(row, filled));
                var previous = result.putIfAbsent(order.id(), snapshot);
                require(previous == null || previous.equals(snapshot));
            }
            return List.copyOf(result.values());
        } catch (RuntimeException ignored) {
            // JSON/date/number exceptions can include the original response.
            throw invalid();
        }
    }

    // Missing or malformed optional price information must not block quantity reconciliation.
    private static Long filledAmount(JsonNode row, long filled) {
        if (filled == 0) return null;
        var total = row.path("tot_ccld_amt");
        if (!total.isString() && !total.isIntegralNumber()) return null;
        var raw = total.asString("").strip();
        if (!raw.matches("[0-9]{1,19}([.]0{1,8})?")) return null;
        try {
            long amount = new java.math.BigDecimal(raw).longValueExact();
            return amount >= filled ? amount : null;
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    public record Cancellation(long quantity, boolean flagged) {}

    /** TTTC0081R has two spellings. A blank flag is only safe with an explicit zero count. */
    public static Cancellation cancellation(JsonNode row) {
        String current = "cncl_cfrm_qty", legacy = "cnc_cfrm_qty";
        long count = amount(field(row, row.has(current) ? current : legacy));
        if (row.has(current) && row.has(legacy)) require(count == amount(field(row, legacy)));
        String flag = field(row, "cncl_yn");
        return switch (flag) {
            case "Y" -> new Cancellation(count, true);
            case "", "N" -> {
                require(count == 0);
                yield new Cancellation(0, false);
            }
            default -> throw invalid();
        };
    }

    private static Order order(Scope scope, String branch, String number, String original,
                               String symbol, String side, String quantity) {
        return new Order(new Id(scope, branch, number), Optional.of(original.strip()).filter(s -> !s.isEmpty()),
                symbol.strip(), switch (side.strip()) {
                    case "01" -> Side.SELL;
                    case "02" -> Side.BUY;
                    default -> throw invalid();
                }, amount(quantity));
    }

    private static String field(JsonNode row, String name) {
        var value = row.path(name);
        require(value.isString() || value.isIntegralNumber());
        return value.asString().strip();
    }

    private static long amount(String value) { return Long.parseLong(digits(value)); }

    private static String digits(String value) {
        require(value.strip().matches("[0-9]+"));
        return value.strip();
    }

    private static void require(boolean valid) {
        if (!valid) throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid domestic order data");
    }
}
