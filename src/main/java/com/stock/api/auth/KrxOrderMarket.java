package com.stock.api.auth;

import com.stock.api.kis.LiveMarketHealth;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.quote.KisQuoteSource;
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
@Profile("local & !prod & !demo & !mock-orders")
record KrxOrderMarket(KisQuoteSource source, KrxSessions sessions, Optional<LiveMarketHealth> health) {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    Supplier<Market> prepare(long user, BrokerAccount account, MarketKey key, long limit,
                             LiveOrderController.Server server) {
        return prepare(user, account, key, limit, server, false, server.rules().manualLimits());
    }

    Supplier<Market> prepareChange(long user, BrokerAccount account, MarketKey key, long limit,
                                   LiveOrderController.Server server) {
        return prepare(user, account, key, limit, server, false, false);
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

    private void calendar(MarketKey key, QuoteClientProvider.Client client, boolean manual) {
        var calendar = read(manual, "KRX_CALENDAR", "거래일 조회에 실패했어요.",
                client::calendar);
        if (calendar == null || !key.tradingDay().equals(calendar.date()) || !Boolean.TRUE.equals(calendar.openDay())) {
            if (manual) throw new ManualBlocked("KRX_CALENDAR", "오늘 개장 여부를 확인할 수 없어요.");
            throw new IllegalStateException("Exchange closed or calendar unknown");
        }
    }

    // Validate the requested price against today's exchange bounds before showing a review.
    // The calendar caches the day only. No price or order approval survives the request.
    void validateManualDraft(MarketKey key, long limit, Clock clock) {
        if (key.venue() != MarketKey.Venue.KRX || !key.tradingDay().equals(LocalDate.now(clock.withZone(SEOUL))))
            throw new IllegalArgumentException();
        var client = source.bind(key.symbol(), key.venue(), clock);
        calendar(key, client, true);
        var price = read(true, "KRX_PRICE", "KRX 가격 범위를 조회하지 못했어요.",
                client::price);
        if (price == null || price.venue() != key.venue() || !key.symbol().equals(price.symbol())
                || price.tradingDay() != null && !key.tradingDay().equals(price.tradingDay())
                || price.lowerLimitPrice() == null || price.upperLimitPrice() == null
                || !Boolean.FALSE.equals(price.temporarilyHalted()))
            throw new ManualBlocked("KRX_PRICE", "KRX 가격 범위 또는 거래 상태를 확인할 수 없어요.");
        if (limit <= 1 || limit < price.lowerLimitPrice() || limit > price.upperLimitPrice() || limit % LiveTradingRules.tick(limit) != 0)
            throw new ManualBlocked("KRX_LIMIT", "지정가가 오늘의 가격 범위 또는 호가 단위에 맞지 않아요.");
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
        var day = key.tradingDay();
        if (key.venue() != MarketKey.Venue.KRX || (manual && limit <= 1) || !day.equals(LocalDate.now(clock.withZone(SEOUL))))
            throw new IllegalStateException("Invalid venue, order type or trading date");
        var client = source.bind(key.symbol(), key.venue(), clock);
        calendar(key, client, manual);
        var hours = sessions.sessions().get(day);
        if (hours == null) throw new IllegalStateException("Trading hours unconfirmed");
        var open = day.atTime(hours.open()).atZone(SEOUL).toInstant();
        var end = day.atTime(hours.close()).atZone(SEOUL).toInstant();
        var start = clock.instant();
        if (start.isBefore(open) || !start.isBefore(end)) throw new IllegalStateException("Outside configured trading hours");
        var price = read(manual, "KRX_PRICE", "KRX 현재가 조회에 실패했어요.", client::price);
        if (price == null || price.venue() != key.venue() || !key.symbol().equals(price.symbol()) || !Boolean.FALSE.equals(price.temporarilyHalted())
                || price.tradingDay() != null && !day.equals(price.tradingDay())
                || price.lowerLimitPrice() == null || price.upperLimitPrice() == null
                || price.price() < price.lowerLimitPrice() || price.price() > price.upperLimitPrice()) {
            if (manual) throw new ManualBlocked("KRX_PRICE", "KRX 가격 또는 거래 정지 상태를 확인할 수 없어요.");
            throw new IllegalStateException("Price or trading status unavailable");
        }
        if (manual && (limit <= 1 || limit < price.lowerLimitPrice() || limit > price.upperLimitPrice()))
            throw new ManualBlocked("KRX_LIMIT", "지정가가 오늘의 가격 범위를 벗어났어요.");
        if (marketPrice) {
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
            // An empty event history has no affirmative evidence of the current state.
            if (vi.triggeredAt() == null && vi.active() == null)
                throw new InterruptedMarket(ViBlock.NO_HISTORY);
            if (Boolean.TRUE.equals(vi.active())) throw new InterruptedMarket(ViBlock.ACTIVE);
            if (vi.active() == null || vi.triggeredAt() == null || vi.releasedAt() == null)
                throw new InterruptedMarket(ViBlock.UNCONFIRMED);
        }
        var status = read(manual, "KRX_SESSION", "KRX 장 상태 조회에 실패했어요.", client::session);
        if (status == null || (manual && status.venue() != key.venue()) || status.phase() != MarketPhase.REGULAR || status.fetchedAt() == null || (!manual && status.quoteTime() == null)
                || status.tradingDay() != null && !day.equals(status.tradingDay())) {
            if (manual) throw new ManualBlocked("KRX_SESSION", "접속매매 상태나 조회 시각이 확인되지 않아요.");
            throw new IllegalStateException("Continuous trading unconfirmed");
        }
        // A manual limit uses the fresh REST session and price, never a stale book as its price.
        // Other paths also require the exchange timestamp of the last quote.
        var fetched = status.fetchedAt().toInstant();
        if (manual && fetched.isBefore(start))
            throw new ManualBlocked("KRX_STALE", "장 상태를 다시 확인하세요.");
        var quote = manual ? start : status.quoteTime().atDate(day).toInstant();
        if (quote.isBefore(open) || quote.isAfter(fetched)) throw new IllegalStateException("Invalid quote time");
        var oldest = quote.isBefore(start) ? quote : start;
        return () -> {
            var limits = server.rules().limits(user, account, key, limit);
            boolean current;
            if (manual) {
                var readiness = health.map(h -> h.manualLimit(user, key))
                        .orElse(LiveMarketHealth.ManualStatus.DISCONNECTED);
                current = switch (readiness) {
                    case READY, BOOK_STALE, BOOK_EMPTY -> true;
                    default -> false;
                };
                if (!current) {
                    String reason = switch (readiness) {
                        case DISCONNECTED -> "KRX 시세 구독이 연결되지 않았어요.";
                        case WRONG_VIEW -> "현재 계좌의 종목과 거래소 선택을 확인하세요.";
                        case TRADE_UNSAFE -> "체결 채널 복구 중이거나 거래 상태를 확인할 수 없어요.";
                        case READY, BOOK_STALE, BOOK_EMPTY -> throw new IllegalStateException();
                    };
                    throw new ManualBlocked("KRX_" + readiness.name(), reason);
                }
            } else {
                current = health.isPresent() && health.get().eligible(user, key);
            }
            var now = clock.instant();
            if (manual) {
                if (!now.isBefore(end) || now.isBefore(status.fetchedAt().toInstant()))
                    throw new ManualBlocked("KRX_TIME", "거래 시간과 서버 시각을 확인하세요.");
                if (Duration.between(oldest, now).compareTo(server.maxAge()) >= 0)
                    throw new ManualBlocked("KRX_STALE", "KRX REST 시세의 유효 시간이 지났어요.");
            }
            if (!current || now.isBefore(status.fetchedAt().toInstant()) || !now.isBefore(end)
                    || Duration.between(oldest, now).compareTo(server.maxAge()) >= 0)
                throw new IllegalStateException("Stale or interrupted market");
            return new Market(key, true, status.phase(), end, current, oldest, price.price(), limits.allowed(),
                    price.lowerLimitPrice(), price.upperLimitPrice(), limits.tickSize(), limits.maxQuantity());
        };
    }
}
