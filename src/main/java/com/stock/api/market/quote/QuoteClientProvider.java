package com.stock.api.market.quote;

import com.stock.api.market.model.MarketKey.Venue;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.web.server.ResponseStatusException;

import static com.stock.api.market.quote.QuoteController.*;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

/** Resolve the verified session, consent and owned account on each request.
 * Reject missing login (401) or consent (403). Empty means no available account.
 */
@FunctionalInterface
public interface QuoteClientProvider {
    Optional<Client> forCurrentUser(String symbol, Venue venue);

    /** Bound to one authorized account. A price-only adapter must not invent missing data. */
    @FunctionalInterface
    interface Client {
        Price price();

        default Session session() {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }

        default InvestorFlow investorFlow() {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }

        default ViStatus viStatus() {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }

        default MarketCalendar calendar() {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }

        default History history(Period period, Basis basis, LocalDate from, LocalDate to) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        }
    }
}
