package com.stock.api.screener;

import com.stock.api.kis.KisProfiles;
import static org.springframework.http.HttpStatus.*;

import com.stock.api.account.BalanceService;
import com.stock.api.analysis.AccountSnapshot;
import com.stock.api.analysis.AccountSnapshot.Quote;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.quote.QuoteClientProvider;
import com.stock.api.market.quote.QuoteController.Basis;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile(KisProfiles.ACCOUNT)
class HoldingScreenService {
    private static final int QUOTE_PAGE_SIZE = 10;

    enum QuoteSource { BALANCE, KRX }

    record ScreenedHolding(String symbol, String name, long quantity, BigDecimal currentPriceKrw,
                           BigDecimal marketCapKrw, BigDecimal dayChangePct, BigDecimal tradingValueKrw,
                           @Schema(description = "원천의 시세 시각. 미제공 시 null") Instant quoteAsOf,
                           @Schema(description = "해당 시세의 서버 조회 완료 시각") Instant quoteFetchedAt) {}

    record UnavailableHolding(String symbol, String name, List<String> missingFields,
                              Instant quoteAsOf, Instant quoteFetchedAt) {}

    record HoldingScreenResponse(Long accountId, String environment, Instant balanceFetchedAt,
                                 QuoteSource quoteSource, Instant lastQuoteFetchedAt,
                                 int totalHoldings, int scannedCount,
                                 @Schema(description = "다음 요청의 afterSymbol. 마지막 페이지는 null") String nextAfterSymbol,
                                 List<ScreenedHolding> matches, List<UnavailableHolding> unavailable) {}

    private final BalanceService balances;
    private final QuoteClientProvider quotes;

    HoldingScreenService(BalanceService balances, QuoteClientProvider quotes) {
        this.balances = balances;
        this.quotes = quotes;
    }

    HoldingScreenResponse screen(long userId, long accountId, HoldingFilters filters) {
        if (accountId <= 0) throw new ResponseStatusException(BAD_REQUEST);
        var snapshot = AccountSnapshot.from(balances.get(userId, accountId));
        return evaluate(snapshot, filters, this::krxQuote);
    }

    static HoldingScreenResponse evaluate(AccountSnapshot snapshot, HoldingFilters filters,
                                          Function<String, Quote> marketQuote) {
        boolean useMarket = filters.needsMarketQuotes();
        var positions = snapshot.positions();
        var symbols = positions.keySet().stream()
                .filter(s -> filters.afterSymbol() == null || s.compareTo(filters.afterSymbol()) > 0)
                .sorted().toList();
        int count = useMarket ? Math.min(symbols.size(), QUOTE_PAGE_SIZE) : symbols.size();
        var matches = new ArrayList<ScreenedHolding>();
        var unavailable = new ArrayList<UnavailableHolding>();
        Instant lastFetched = null;
        for (String symbol : symbols.subList(0, count)) {
            if (!StockSymbol.valid(symbol)) throw new ResponseStatusException(BAD_GATEWAY);
            var position = positions.get(symbol);
            var quote = useMarket ? marketQuote.apply(symbol) : position.quote();
            if (quote != null && quote.fetchedAt() != null) lastFetched = quote.fetchedAt();
            var missing = new ArrayList<String>();
            boolean excluded = false;
            for (var filter : filters.filters()) {
                var value = quote == null ? null : filter.read().apply(quote);
                if (value == null) missing.add(filter.field());
                else if (!filter.matches(value)) excluded = true;
            }
            // AND 조건 중 하나가 명확히 거짓이면 나머지 값이 없어도 결과가 확정된다.
            if (excluded) continue;
            if (!missing.isEmpty()) {
                unavailable.add(new UnavailableHolding(symbol, position.name(), List.copyOf(missing),
                        quote == null ? null : quote.asOf(), quote == null ? null : quote.fetchedAt()));
                continue;
            }
            matches.add(new ScreenedHolding(symbol, position.name(), position.quantity(), quote.currentPriceKrw(),
                    quote.marketCapKrw(), quote.dayChangePct(), quote.tradingValueKrw(), quote.asOf(), quote.fetchedAt()));
        }
        // 일치 건수가 아니라 확인한 보유 종목 수만큼 이동한다.
        String next = count < symbols.size() ? symbols.get(count - 1) : null;
        return new HoldingScreenResponse(snapshot.accountId(), snapshot.environment(), snapshot.fetchedAt(),
                useMarket ? QuoteSource.KRX : QuoteSource.BALANCE, lastFetched,
                positions.size(), count, next, List.copyOf(matches), List.copyOf(unavailable));
    }

    private Quote krxQuote(String symbol) {
        var client = quotes.forCurrentUser(symbol, Venue.KRX)
                .orElseThrow(() -> new ResponseStatusException(SERVICE_UNAVAILABLE));
        try {
            var result = client.screeningQuote();
            if (result == null) return null;
            var price = result.price();
            if (!symbol.equals(price.symbol()) || price.venue() != Venue.KRX || price.basis() != Basis.ORIGINAL)
                throw new ResponseStatusException(BAD_GATEWAY);
            return new Quote(BigDecimal.valueOf(price.price()), price.changePercent(), krw(price.marketCapKrw()),
                    krw(result.tradingValueKrw()), result.asOf(), price.fetchedAt().toInstant());
        } catch (ResponseStatusException failure) {
            throw failure;
        } catch (RuntimeException malformed) {
            throw new ResponseStatusException(BAD_GATEWAY);
        }
    }

    private static BigDecimal krw(Long amount) {
        return amount == null ? null : BigDecimal.valueOf(amount);
    }
}
