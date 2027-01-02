package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;
import com.stock.api.kis.KisOrderQuotes;
import com.stock.api.market.model.NxtAfterMarket;
import com.stock.api.market.stream.LiveMarketHealth;
import com.stock.api.market.stream.StreamingOrderSource;
import org.springframework.beans.factory.annotation.Autowired;
import static com.stock.api.order.guard.OrderBlock.Reason.*;
import com.stock.api.kis.KisLiveOrders.CancelWindow;
import com.stock.api.order.guard.OrderBlock;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.quote.MarketQuoteSource;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.order.guard.LiveOrderGuard.Market;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import java.time.*;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Remote observations precede the order reservation. The returned supplier performs local checks only. */
@Component
@Profile(KisProfiles.TRADING)
record KrxOrderMarket(MarketQuoteSource source, KrxSessions sessions, Optional<LiveMarketHealth> health,
                      AccountSession login, StreamingOrderSource charts) {
    @Autowired
    KrxOrderMarket(MarketQuoteSource display, KrxSessions sessions, Optional<LiveMarketHealth> health,
                   Optional<KisOrderQuotes> orderQuotes) {
        this(display instanceof StreamingOrderSource ? orderQuotes.map(KisOrderQuotes::source).orElse(null) : display,
                sessions,health,null,display instanceof StreamingOrderSource stream ? stream : null);
    }

    KrxOrderMarket(MarketQuoteSource display, KrxSessions sessions, Optional<LiveMarketHealth> health) {
        this(display,sessions,health,Optional.empty());
    }

    KrxOrderMarket forSession(AccountSession login) {
        return new KrxOrderMarket(source,sessions,health,login,charts);
    }

    private Runnable selected(MarketKey key) {
        if (source == null) throw new OrderBlock(MARKET_UNAVAILABLE);
        if (charts == null) return () -> {};
        var guard = charts.selectionGuard(login,key);
        guard.run();
        return guard;
    }

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    Supplier<Market> prepare(long user, BrokerAccount account, MarketKey key, long limit,
                             LiveOrderController.Server server) {
        return prepare(user, account, key, limit, server, false, server.rules().manualLimits());
    }

    Supplier<Market> prepareChange(long user, BrokerAccount account, MarketKey key, long limit,
                                   LiveOrderController.Server server) {
        return prepare(user, account, key, limit, server, false, false);
    }

    // A resting order can be canceled from history, even if a different chart is selected.
    // Use the time of the fresh session request, not the time of the last book update.
    Supplier<CancelWindow> prepareCancellation(MarketKey key, Clock clock) {
        var day = key.tradingDay();
        if (key.venue() == MarketKey.Venue.INTEGRATED || !day.equals(LocalDate.now(clock.withZone(SEOUL))))
            throw new OrderBlock(CANCEL_SESSION_UNAVAILABLE);
        if (source == null || (charts != null && key.venue()!=MarketKey.Venue.KRX))
            throw new OrderBlock(CANCEL_SESSION_UNAVAILABLE);
        try {
            var client = source.bind(key.symbol(), key.venue(), clock);
            calendar(key, calendarClient(key, clock, client), false);
            var hours = sessions.sessions().get(day);
            if (hours == null) throw new OrderBlock(CANCEL_SESSION_UNAVAILABLE);
            var start = clock.instant();
            boolean after = key.venue() == MarketKey.Venue.NXT && NxtAfterMarket.active(start);
            var end = day.atTime(after ? NxtAfterMarket.CLOSE : hours.close()).atZone(SEOUL).toInstant();
            if (after && hours.close().isAfter(NxtAfterMarket.OPEN)
                    || start.isBefore(day.atTime(hours.open()).atZone(SEOUL).toInstant()) || !start.isBefore(end))
                throw new OrderBlock(CANCEL_SESSION_UNAVAILABLE);
            var status = client.session();
            if (status == null || !key.symbol().equals(status.symbol()) || status.venue() != key.venue()
                    || status.phase() != MarketPhase.REGULAR
                    || (charts != null || status.tradingDay() != null) && !day.equals(status.tradingDay())
                    || status.fetchedAt() == null || status.fetchedAt().toInstant().isBefore(start)
                    || status.fetchedAt().toInstant().isAfter(clock.instant())
                    || status.quoteTime() != null && status.quoteTime().atDate(day).isAfter(status.fetchedAt()))
                throw new OrderBlock(CANCEL_SESSION_UNAVAILABLE);
            var window = new CancelWindow(key, start, end);
            return () -> window;
        } catch (IllegalArgumentException | IllegalStateException failure) {
            throw new OrderBlock(CANCEL_SESSION_UNAVAILABLE);
        }
    }

    enum ViBlock { ACTIVE, NO_HISTORY, UNCONFIRMED }

    // These failures are emitted only by pre-dispatch validation, never by broker submission.
    static final class ManualBlocked extends IllegalStateException {
        final String code;
        ManualBlocked(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static <T> T read(boolean manual, String code, String message, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (IllegalArgumentException | IllegalStateException failure) {
            if (!manual) throw failure;
            throw new ManualBlocked(code, message);
        }
    }

    private QuoteClientProvider.Client calendarClient(MarketKey key, Clock clock, QuoteClientProvider.Client client) {
        return key.venue() == MarketKey.Venue.NXT ? source.bind(key.symbol(), MarketKey.Venue.KRX, clock) : client;
    }

    private void calendar(MarketKey key, QuoteClientProvider.Client client, boolean manual) {
        var calendar = read(manual, key.venue() + "_CALENDAR", "거래일 조회에 실패했어요.",
                client::calendar);
        if (calendar == null || !key.tradingDay().equals(calendar.date()) || !Boolean.TRUE.equals(calendar.openDay())) {
            if (manual) throw new ManualBlocked(key.venue() + "_CALENDAR", "오늘 개장 여부를 확인할 수 없어요.");
            throw new IllegalStateException("Exchange closed or calendar unknown");
        }
    }

    // Validate the requested price against today's exchange bounds before showing a review.
    // The calendar caches the day only. No price or order approval survives the request.
    void validateManualDraft(MarketKey key, long limit, Clock clock) {
        validateManualDraft(key,limit,clock,Duration.ofSeconds(3));
    }

    void validateManualDraft(MarketKey key, long limit, Clock clock, Duration age) {
        var guard = selected(key);
        var start = clock.instant();
        if (charts != null) {
            var hours = sessions.sessions().get(key.tradingDay());
            var time = start.atZone(SEOUL).toLocalTime();
            if (hours == null || time.isBefore(hours.open()) || !time.isBefore(hours.close()))
                throw new OrderBlock(MARKET_UNAVAILABLE);
        }
        if (key.venue() == MarketKey.Venue.INTEGRATED || !key.tradingDay().equals(LocalDate.now(clock.withZone(SEOUL))))
            throw new IllegalArgumentException();
        var client = source.bind(key.symbol(), key.venue(), clock);
        if (key.venue() == MarketKey.Venue.NXT && !NxtAfterMarket.active(clock.instant()))
            throw new ManualBlocked("NXT_TIME", "NXT 애프터마켓 거래 시간을 확인하세요.");
        calendar(key, calendarClient(key, clock, client), true);
        var price = read(true, key.venue() + "_PRICE", key.venue() + " 가격 범위를 조회하지 못했어요.",
                client::price);
        if (price == null || price.venue() != key.venue() || !key.symbol().equals(price.symbol())
                || price.tradingDay() != null && !key.tradingDay().equals(price.tradingDay())
                || price.lowerLimitPrice() == null || price.upperLimitPrice() == null
                || !Boolean.FALSE.equals(price.temporarilyHalted()))
            throw new ManualBlocked(key.venue() + "_PRICE", key.venue() + " 가격 범위 또는 거래 상태를 확인할 수 없어요.");
        guard.run();
        if (charts != null && (!key.tradingDay().equals(price.tradingDay()) || price.fetchedAt()==null
                || price.fetchedAt().toInstant().isBefore(start) || price.fetchedAt().toInstant().isAfter(clock.instant())
                || !clock.instant().isBefore(start.plus(age)))) throw new OrderBlock(MARKET_UNAVAILABLE);
        if (limit <= 1 || limit < price.lowerLimitPrice() || limit > price.upperLimitPrice() || limit % LiveTradingRules.tick(limit) != 0)
            throw new ManualBlocked(key.venue() + "_LIMIT", "지정가가 오늘의 가격 범위 또는 호가 단위에 맞지 않아요.");
    }

    static final class InterruptedMarket extends IllegalStateException {
        final ViBlock reason;
        InterruptedMarket(ViBlock reason) { this.reason = reason; }
    }

    Supplier<Market> prepareMarketPrice(long user, BrokerAccount account, MarketKey key,
                                        LiveOrderController.Server server) {
        return prepare(user, account, key, 0, server, true, false);
    }

    private Supplier<Market> prepare(long user, BrokerAccount account, MarketKey key, long limit,
                                     LiveOrderController.Server server, boolean marketPrice, boolean manual) {
        var clock = server.clock();
        if (charts!=null && (login==null || login.userId()!=user)) throw new SecurityException();
        var guard = selected(key);
        var day = key.tradingDay();
        boolean nxt = key.venue() == MarketKey.Venue.NXT;
        boolean supported = key.venue() == MarketKey.Venue.KRX || (nxt && manual && !marketPrice);
        if (!supported || (manual && limit <= 1) || !day.equals(LocalDate.now(clock.withZone(SEOUL))))
            throw new IllegalStateException("Invalid venue, order type or trading date");
        var client = source.bind(key.symbol(), key.venue(), clock);
        calendar(key, calendarClient(key, clock, client), manual);
        var hours = sessions.sessions().get(day);
        if (hours == null) throw new IllegalStateException("Trading hours unconfirmed");
        var open = day.atTime(nxt ? NxtAfterMarket.OPEN : hours.open()).atZone(SEOUL).toInstant();
        var end = day.atTime(nxt ? NxtAfterMarket.CLOSE : hours.close()).atZone(SEOUL).toInstant();
        var start = clock.instant();
        if (nxt && (!NxtAfterMarket.active(start) || hours.close().isAfter(NxtAfterMarket.OPEN)))
            throw new ManualBlocked("NXT_TIME", "NXT 애프터마켓 거래 시간을 확인하세요.");
        if (start.isBefore(open) || !start.isBefore(end)) throw new IllegalStateException("Outside configured trading hours");
        var price = read(manual, key.venue() + "_PRICE", key.venue() + " 현재가 조회에 실패했어요.", client::price);
        if (price == null || price.venue() != key.venue() || !key.symbol().equals(price.symbol()) || !Boolean.FALSE.equals(price.temporarilyHalted())
                || price.tradingDay() != null && !day.equals(price.tradingDay())
                || price.lowerLimitPrice() == null || price.upperLimitPrice() == null
                || price.price() < price.lowerLimitPrice() || price.price() > price.upperLimitPrice()) {
            if (manual) throw new ManualBlocked(key.venue() + "_PRICE", key.venue() + " 가격 또는 거래 정지 상태를 확인할 수 없어요.");
            throw new IllegalStateException("Price or trading status unavailable");
        }
        if (charts!=null && (!day.equals(price.tradingDay()) || price.fetchedAt()==null
                || price.fetchedAt().toInstant().isBefore(start) || price.fetchedAt().toInstant().isAfter(clock.instant())))
            throw new OrderBlock(MARKET_UNAVAILABLE);
        if (charts!=null && !marketPrice && (limit<=1 || limit<price.lowerLimitPrice() || limit>price.upperLimitPrice()))
            throw new OrderBlock(PRICE_RANGE);
        if (charts!=null && !marketPrice && limit % LiveTradingRules.tick(limit)!=0) throw new OrderBlock(INVALID_TICK);
        if (manual && (limit <= 1 || limit < price.lowerLimitPrice() || limit > price.upperLimitPrice()))
            throw new ManualBlocked(key.venue() + "_LIMIT", "지정가가 오늘의 가격 범위를 벗어났어요.");
        if (key.venue() == MarketKey.Venue.KRX) {
            // Check before the local dispatch permit. Its age is bounded by the earlier start instant.
            com.stock.api.market.quote.QuoteController.ViStatus vi;
            try {
                vi = client.viStatus();
            } catch (SecurityException denied) {
                throw denied;
            } catch (RuntimeException unavailable) {
                throw new InterruptedMarket(ViBlock.UNCONFIRMED);
            }
            if (vi == null || !key.symbol().equals(vi.symbol()) || vi.venue() != key.venue()
                    || !day.equals(vi.tradingDay()) || vi.fetchedAt() == null
                    || vi.fetchedAt().toInstant().isBefore(start) || vi.fetchedAt().toInstant().isAfter(clock.instant()))
                throw new InterruptedMarket(ViBlock.UNCONFIRMED);
            // Only a successful, complete KIS output=[] produces this empty snapshot.
            boolean empty = vi.triggeredAt() == null && vi.releasedAt() == null && vi.active() == null;
            if (empty) {
                if (marketPrice) throw new InterruptedMarket(ViBlock.NO_HISTORY);
            } else {
                if (Boolean.TRUE.equals(vi.active())) throw new InterruptedMarket(ViBlock.ACTIVE);
                if (vi.active() == null || vi.triggeredAt() == null || vi.releasedAt() == null)
                    throw new InterruptedMarket(ViBlock.UNCONFIRMED);
            }
        }
        var status = read(manual, key.venue() + "_SESSION", key.venue() + " 장 상태 조회에 실패했어요.", client::session);
        // NX REST code 20 denotes continuous matching. The venue-specific WS print confirms the session.
        if (status == null || !key.symbol().equals(status.symbol()) || status.venue() != key.venue() || status.phase() != MarketPhase.REGULAR
                || status.fetchedAt() == null || (!manual && status.quoteTime() == null)
                || (charts != null || status.tradingDay() != null) && !day.equals(status.tradingDay())) {
            if (manual) throw new ManualBlocked(key.venue() + "_SESSION", "접속매매 상태나 조회 시각이 확인되지 않아요.");
            throw new IllegalStateException("Continuous trading unconfirmed");
        }
        // A manual limit uses the fresh REST session and price, never a stale book as its price.
        // Other paths also require the exchange timestamp of the last quote.
        var fetched = status.fetchedAt().toInstant();
        if (charts!=null && fetched.isBefore(start)) throw new OrderBlock(MARKET_UNAVAILABLE);
        if (manual && fetched.isBefore(start))
            throw new ManualBlocked(key.venue() + "_STALE", "장 상태를 다시 확인하세요.");
        var quote = manual ? start : status.quoteTime().atDate(day).toInstant();
        if (quote.isBefore(open) || quote.isAfter(fetched)) throw new IllegalStateException("Invalid quote time");
        var oldest = quote.isBefore(start) ? quote : start;
        return () -> {
            var limits = server.rules().limits(user, account, key, limit);
            boolean current;
            if (charts != null) {
                // Verify the original tab and generation again without doing network I/O under the permit.
                guard.run();
                current = true;
            } else if (manual) {
                var readiness = health.map(h -> h.manualLimit(user, key))
                        .orElse(LiveMarketHealth.ManualStatus.DISCONNECTED);
                current = switch (readiness) {
                    case READY, BOOK_STALE, BOOK_EMPTY -> true;
                    default -> false;
                };
                if (!current) {
                    String reason = switch (readiness) {
                        case DISCONNECTED -> key.venue() + " 시세 구독이 연결되지 않았어요.";
                        case WRONG_VIEW -> "현재 계좌의 종목과 거래소 선택을 확인하세요.";
                        case TRADE_UNSAFE -> "체결 채널 복구 중이거나 거래 상태를 확인할 수 없어요.";
                        case READY, BOOK_STALE, BOOK_EMPTY -> throw new IllegalStateException();
                    };
                    throw new ManualBlocked(key.venue() + "_" + readiness.name(), reason);
                }
            } else {
                current = health.isPresent() && health.get().eligible(user, key);
            }
            var now = clock.instant();
            if (manual) {
                if (!now.isBefore(end) || now.isBefore(status.fetchedAt().toInstant()))
                    throw new ManualBlocked(key.venue() + "_TIME", "거래 시간과 서버 시각을 확인하세요.");
                if (Duration.between(oldest, now).compareTo(server.maxAge()) >= 0)
                    throw new ManualBlocked(key.venue() + "_STALE", key.venue() + " REST 시세의 유효 시간이 지났어요.");
            }
            if (!current || now.isBefore(status.fetchedAt().toInstant()) || !now.isBefore(end)
                    || Duration.between(oldest, now).compareTo(server.maxAge()) >= 0)
                throw new IllegalStateException("Stale or interrupted market");
            return new Market(key, true, nxt ? MarketPhase.AFTER_HOURS : status.phase(), end, current, oldest, price.price(), limits.allowed(),
                    price.lowerLimitPrice(), price.upperLimitPrice(), limits.tickSize(), limits.maxQuantity());
        };
    }
}
