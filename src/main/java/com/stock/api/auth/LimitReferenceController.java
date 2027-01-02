package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.market.model.MarketKey;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import com.stock.api.market.model.NxtAfterMarket;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.market.recovery.MarketRecovery;
import com.stock.api.market.stream.MarketDataProvider;
import com.stock.api.market.stream.MarketEvent;
import com.stock.api.order.guard.LiveOrderGuard;
import com.stock.api.order.port.OrderGateway.Side;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.time.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.market.stream.MarketDataProvider.KST;

/** A read-only suggestion for a human-reviewed limit. No broker requests, order reservation or idle reset. */
@RestController
@Profile(KisProfiles.TRADING)
@ConditionalOnProperty(name = "orders.live.enabled", havingValue = "true")
record LimitReferenceController(TradingStatusController.Live live, KrxOrderMarket market) {
    enum Selection { KRX, NXT, SESSION }
    enum Reason { READY, OUTSIDE_SESSION, NOT_PERMITTED, QUANTITY_LIMIT, QUOTE_UNAVAILABLE }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record LimitReference(long accountId, String symbol, Side side, long quantity, LocalDate tradingDay,
                          Selection selection, Venue venue, Reason reason, Long limitPriceKrw,
                          Instant quotedAt, Instant expiresAt) {}

    // SESSION resolves only the windows supported by our order guard. It never compares exchanges.
    record Window(Venue venue, Instant start, Instant end) {
        static Window resolve(KrxSessions.Hours hours, Instant now, Selection selection) {
            if (hours == null) return null;
            var local = now.atZone(KST);
            var time = local.toLocalTime();
            var day = local.toLocalDate();
            if (selection != Selection.NXT && !time.isBefore(hours.open()) && time.isBefore(hours.close()))
                return new Window(Venue.KRX, day.atTime(hours.open()).atZone(KST).toInstant(),
                        day.atTime(hours.close()).atZone(KST).toInstant());
            if (selection != Selection.KRX && !hours.close().isAfter(NxtAfterMarket.OPEN) && NxtAfterMarket.active(time))
                return new Window(Venue.NXT, day.atTime(NxtAfterMarket.OPEN).atZone(KST).toInstant(),
                        day.atTime(NxtAfterMarket.CLOSE).atZone(KST).toInstant());
            return null;
        }
    }

    @GetMapping("/api/accounts/{accountId}/limit-reference")
    @Operation(summary = "현재 차트의 신규 지정가 후보 조회",
            description = "SESSION은 서버 주문 시간표로만 거래소를 선택합니다. SOR 및 주문 제출 기능은 없습니다.")
    ApiResponse<LimitReference> reference(@PathVariable long accountId, @RequestParam String symbol,
            @RequestParam String side, @RequestParam String venue, @RequestParam String quantity,
            @Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession member) {
        if (!StockSymbol.valid(symbol) || accountId <= 0 || !quantity.matches("[1-9][0-9]*"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        final Selection selection;
        final Side direction;
        final long count;
        try {
            selection = Selection.valueOf(venue);
            direction = Side.valueOf(side);
            count = Long.parseLong(quantity);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var server = live.server();
        var now = server.clock().instant();
        var day = now.atZone(KST).toLocalDate();
        var window = Window.resolve(market.sessions().sessions().get(day), now, selection);
        var status = live.read(member, window == null ? null :
                new TradingStatusController.InstrumentPermission(symbol, window.venue(), false, 0));
        if (status.accountId() == null || status.accountId() != accountId)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        Reason blocked;
        if (!status.orderEnabled() || server.rules().mode() != LiveOrderGuard.Mode.LIVE || !server.rules().manualLimits())
            blocked = Reason.NOT_PERMITTED;
        else if (window == null) blocked = Reason.OUTSIDE_SESSION;
        else if (!status.instrument().permitted()) blocked = Reason.NOT_PERMITTED;
        else if (count > status.instrument().maxQuantity()) blocked = Reason.QUANTITY_LIMIT;
        else {
            var key = new MarketKey(symbol, window.venue(), day);
            var event = market.health().flatMap(feed -> feed.selectedBook(member, key));
            if (event.isPresent()) {
                var quote = quote(event.get(), key, direction, window, server.clock().instant(), server.maxAge());
                if (quote != null)
                    return new ApiResponse<>(new LimitReference(accountId, symbol, direction, count, day, selection,
                            window.venue(), Reason.READY, quote.price(), quote.at(), quote.expires()));
            }
            blocked = Reason.QUOTE_UNAVAILABLE;
        }
        return new ApiResponse<>(new LimitReference(accountId, symbol, direction, count, day, selection,
                window == null ? null : window.venue(), blocked, null, null, null));
    }

    record Quote(long price, Instant at, Instant expires) {}

    static Quote quote(MarketEvent.Book event, MarketKey key, Side side, Window window, Instant now, Duration maxAge) {
        var book = event.book();
        var expected = window.venue() == Venue.KRX ? MarketPhase.REGULAR : MarketPhase.AFTER_HOURS;
        if (event.source() != MarketDataProvider.Source.LIVE || !key.equals(event.key().market())
                || event.status().phase() != expected || event.status().connection() != MarketRecovery.Connection.CONNECTED
                || event.status().freshness() != MarketRecovery.Freshness.FRESH || !book.hasExecutableTop()) return null;
        var at = key.tradingDay().atTime(book.time()).atZone(KST).toInstant();
        var expires = at.plus(maxAge.compareTo(Duration.ofSeconds(3)) < 0 ? maxAge : Duration.ofSeconds(3));
        if (expires.isAfter(window.end())) expires = window.end();
        if (at.isBefore(window.start()) || at.isAfter(event.receivedAt()) || event.receivedAt().isAfter(now)
                || !now.isBefore(expires)) return null;
        var price = (side == Side.BUY ? book.asks() : book.bids()).getFirst().price();
        return price > 1 && price % LiveTradingRules.tick(price) == 0 ? new Quote(price, at, expires) : null;
    }
}
