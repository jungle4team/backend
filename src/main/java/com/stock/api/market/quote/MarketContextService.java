package com.stock.api.market.quote;

import com.stock.api.kis.KisProfiles;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.market.quote.QuoteController.*;
import static com.stock.api.market.stream.MarketDataProvider.KST;
import static org.springframework.http.HttpStatus.*;

/** Member-scoped, read-only input to the agent. Never use a displayed price as an order instruction. */
@Service
@Profile(KisProfiles.ACCOUNT)
public class MarketContextService {
    public enum Status { AVAILABLE, NO_DATA, UNAVAILABLE, STALE, UNDATED, PROVISIONAL, INVALID, INACTIVE }
    public enum Kind { CURRENT, CLOSE }
    public record Context(String symbol, Venue venue, Kind kind, Basis basis, String currency,
                          LocalDate tradingDay, OffsetDateTime asOf, OffsetDateTime fetchedAt,
                          Status status, Long price, BigDecimal changePercent, Long volume) {}

    private final QuoteClientProvider provider;
    private final Clock clock;

    @Autowired
    public MarketContextService(QuoteClientProvider provider) {
        this(provider, Clock.systemUTC());
    }

    MarketContextService(QuoteClientProvider provider, Clock clock) {
        this.provider = provider;
        this.clock = clock.withZone(KST);
    }

    /** No date means current. A date requests that exact past session, never its nearest neighbour. */
    public Context read(String symbol, Venue venue, LocalDate date, Basis basis) {
        if (!StockSymbol.valid(symbol) || venue == null || basis == null
                || (date == null ? basis != Basis.ORIGINAL : date.getYear() < 1900 || !date.isBefore(LocalDate.now(clock))))
            throw new ResponseStatusException(BAD_REQUEST);
        var request = new Query(symbol, venue, date, basis);
        try {
            var client = provider.forCurrentUser(symbol, venue);
            if (client.isEmpty()) return request.missing(Status.UNAVAILABLE);
            if (date == null) return request.current(client.get().price(), OffsetDateTime.now(clock));
            return request.historical(client.get().history(Period.DAILY, basis, date, date), OffsetDateTime.now(clock));
        } catch (ResponseStatusException failure) {
            return switch (failure.getStatusCode().value()) {
                case 404 -> request.missing(Status.NO_DATA);
                case 429, 502, 503, 504 -> request.missing(Status.UNAVAILABLE);
                default -> throw failure;
            };
        } catch (IllegalArgumentException | IllegalStateException upstream) {
            return request.missing(Status.UNAVAILABLE);
        }
    }

    private final class Query {
        private final String symbol;
        private final Venue venue;
        private final LocalDate date;
        private final Basis basis;

        Query(String symbol, Venue venue, LocalDate date, Basis basis) {
            this.symbol = symbol;
            this.venue = venue;
            this.date = date;
            this.basis = basis;
        }

        Context missing(Status status) {
            return result(status, date, OffsetDateTime.now(clock), null, null, null, null);
        }

        Context result(Status status, LocalDate day, OffsetDateTime now, OffsetDateTime at,
                       Long price, BigDecimal change, Long volume) {
            boolean usable = status == Status.AVAILABLE;
            return new Context(symbol, venue, date == null ? Kind.CURRENT : Kind.CLOSE, basis, "KRW",
                    day, now, at, status, usable ? price : null, usable ? change : null, usable ? volume : null);
        }

        Context current(Price p, OffsetDateTime now) {
            if (p == null) return missing(Status.NO_DATA);
            if (!symbol.equals(p.symbol()) || venue != p.venue() || p.basis() != basis || p.price() <= 0
                    || (p.volume() != null && p.volume() < 0) || p.fetchedAt() == null || p.fetchedAt().isAfter(now)
                    || (p.tradingDay() != null && p.tradingDay().isAfter(now.toLocalDate())))
                return missing(Status.INVALID);
            Status status = Status.AVAILABLE;
            if (p.tradingDay() == null) status = Status.UNDATED;
            else if (!p.tradingDay().equals(now.toLocalDate()) || !p.fetchedAt().isAfter(now.minusSeconds(10)))
                status = Status.STALE;
            return result(status, p.tradingDay(), now, p.fetchedAt(), p.price(), p.changePercent(), p.volume());
        }

        Context historical(History h, OffsetDateTime now) {
            if (h == null) return missing(Status.NO_DATA);
            if (!symbol.equals(h.symbol()) || venue != h.venue() || basis != h.basis() || h.period() != Period.DAILY
                    || !date.equals(h.from()) || !date.equals(h.to()) || h.fetchedAt() == null || h.fetchedAt().isAfter(now)
                    || h.candles() == null || h.provisionalDays() == null || h.candles().size() > 1)
                return missing(Status.INVALID);
            if (h.candles().isEmpty()) return result(Status.NO_DATA, date, now, h.fetchedAt(), null, null, null);
            var bar = h.candles().getFirst();
            if (bar == null || !date.equals(bar.tradingDay()) || bar.close() <= 0 || bar.volume() < 0
                    || !date.isBefore(h.fetchedAt().atZoneSameInstant(KST).toLocalDate())) return missing(Status.INVALID);
            Status status = h.provisionalDays().contains(date) ? Status.PROVISIONAL : Status.AVAILABLE;
            return result(status, date, now, h.fetchedAt(), bar.close(), null, bar.volume());
        }
    }
}
