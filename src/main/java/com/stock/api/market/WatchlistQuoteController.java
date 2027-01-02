package com.stock.api.market;

import com.stock.api.auth.AccountSession;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.KisProfiles;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.quote.MarketContextService;
import com.stock.api.market.quote.MarketContextService.Status;
import com.stock.api.market.quote.QuoteController.Basis;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@RestController
@Profile(KisProfiles.ACCOUNT)
class WatchlistQuoteController {
    record Item(long stockId, String symbol, String name, Status status, LocalDate tradingDay,
                OffsetDateTime fetchedAt, Long price, BigDecimal changePercent, Long volume) {}
    record Page(Venue venue, int offset, boolean hasMore, List<Item> items) {}

    private final WatchlistStore store;
    private final MarketContextService quotes;
    private final int maxSize;

    WatchlistQuoteController(WatchlistStore store, MarketContextService quotes,
                             @Value("${market.provider:kis}") String provider) {
        this.store = store;
        this.quotes = quotes;
        // Kiwoom uses in-memory ticks. Bound the number of remote reads on the KIS adapter.
        maxSize = "kiwoom".equalsIgnoreCase(provider) ? 50 : 5;
    }

    @GetMapping("/api/watchlists/quotes")
    @Operation(summary = "내 관심종목의 현재가·등락률·누적 거래량 조회", tags = "관심종목")
    ApiResponse<Page> page(@Parameter(hidden = true) @RequestAttribute(AccountSession.ATTRIBUTE) AccountSession session,
                           @RequestParam(defaultValue = "KRX") Venue venue,
                           @RequestParam(defaultValue = "0") int offset, @RequestParam(required = false) Integer limit) {
        int size = limit == null ? Math.min(20, maxSize) : limit;
        if (size < 1 || size > maxSize || offset < 0) throw new ResponseStatusException(BAD_REQUEST);
        var rows = store.list(session.userId(), offset, size + 1);
        var items = rows.stream().limit(size).map(row -> {
            if (!row.active()) return new Item(row.stockId(), row.symbol(), row.name(), Status.INACTIVE,
                    null, null, null, null, null);
            var q = quotes.read(row.symbol(), venue, null, Basis.ORIGINAL);
            return new Item(row.stockId(), row.symbol(), row.name(), q.status(), q.tradingDay(), q.fetchedAt(),
                    q.price(), q.changePercent(), q.volume());
        }).toList();
        return new ApiResponse<>(new Page(venue, offset, rows.size() > size, items));
    }
}
