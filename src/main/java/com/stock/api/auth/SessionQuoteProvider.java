package com.stock.api.auth;

import com.stock.api.kis.KisProfiles;
import com.stock.api.common.exception.AccessDenied;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.quote.MarketQuoteSource;
import com.stock.api.market.quote.QuoteClientProvider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@Profile(KisProfiles.ACCOUNT)
record SessionQuoteProvider(HttpServletRequest request, HttpServletResponse response,
                            MarketQuoteSource source) implements QuoteClientProvider {
    @Override public Optional<Client> forCurrentUser(String symbol, Venue venue) {
        response.setHeader("Cache-Control", "no-store");
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(AccountSession.ATTRIBUTE) instanceof AccountSession login))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (!login.consented()) throw new AccessDenied(AccessDenied.Reason.CONSENT_REQUIRED);
        return Optional.of(source.bind(symbol, venue, Clock.systemUTC()));
    }
}
