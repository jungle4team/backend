package com.stock.api.kis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.stock.api.market.model.MarketKey.Venue;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class KisSnapshotsTest {
    private static final String PRICE = """
            {"rt_cd":"0","output":{"stck_shrn_iscd":"005930","stck_prpr":"183300",
             "temp_stop_yn":"N","acml_vol":"6818855"}}
            """;
    private static final String BOOK = """
            {"rt_cd":"0","output1":{"aspr_acpt_hour":"134116","askp1":"183300","bidp1":"183200"},
             "output2":{"stck_shrn_iscd":"005930"}}
            """;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-23T23:59:59Z"), ZoneId.of("Asia/Seoul"));
    private final HttpClient http = mock(HttpClient.class);
    private final KisSnapshots snapshots = new KisSnapshots(http, new ObjectMapper(), clock,
            LocalDate.of(2026, 12, 24), "005930", "key", "secret",
            () -> CompletableFuture.completedFuture("token"));

    private void respond(String price, String book, int code) {
        respond(price, book, code, "J");
    }

    @SuppressWarnings("unchecked")
    private void respond(String price, String book, int code, String market) {
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            HttpRequest req = call.getArgument(0);
            assertEquals("GET", req.method());
            assertEquals("https", req.uri().getScheme());
            assertEquals("FID_COND_MRKT_DIV_CODE=" + market + "&FID_INPUT_ISCD=005930", req.uri().getQuery());
            assertEquals("Bearer token", req.headers().firstValue("authorization").orElseThrow());
            boolean isPrice = req.uri().getPath().endsWith("/inquire-price");
            if (!isPrice) assertTrue(req.uri().getPath().endsWith("/inquire-asking-price-exp-ccn"));
            assertEquals(isPrice ? "FHKST01010100" : "FHKST01010200", req.headers().firstValue("tr_id").orElseThrow());
            HttpResponse<String> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(code);
            when(response.body()).thenReturn(isPrice ? price : book);
            return CompletableFuture.completedFuture(response);
        });
    }

    @Test void matchesKrxResponsesAndReturnsOnlyVolume() {
        respond(PRICE, BOOK, 200);
        assertEquals(6818855L, snapshots.fetch().join());
        verify(http, times(2)).sendAsync(any(), any());
    }

    @Test void rejectsFailedOrMismatchedQuotes() {
        for (String invalid : new String[]{PRICE.replace("005930", "000660"), PRICE.replace("6818855", "-1"),
                PRICE.replace("\"N\"", "\"Y\""), PRICE.replace("\"0\"", "\"1\""),
                PRICE.replace("\"acml_vol\"", "\"stck_bsop_date\":\"20261223\",\"acml_vol\"")}) {
            respond(invalid, BOOK, 200);
            assertThrows(CompletionException.class, () -> snapshots.fetch().join());
        }
        for (String invalid : new String[]{BOOK.replace("005930", "000660"), BOOK.replace("134116", "250000"),
                BOOK.replace("183200", "183400"), "{}"}) {
            respond(PRICE, invalid, 200);
            assertThrows(CompletionException.class, () -> snapshots.fetch().join());
        }
        respond(PRICE, BOOK, 429);
        assertThrows(CompletionException.class, () -> snapshots.fetch().join());
    }

    @Test void bookValidationUsesOnlyRequestedVenue() {
        for (Venue venue : Venue.values()) {
            String market = switch (venue) {
                case KRX -> "J";
                case NXT -> "NX";
                case INTEGRATED -> "UN";
            };
            reset(http);
            respond(PRICE, BOOK, 200, market);
            snapshots.book(venue).join();
            verify(http).sendAsync(any(), any());
            reset(http);
            respond(PRICE, BOOK.replace("005930", "000660"), 200, market);
            assertThrows(CompletionException.class, () -> snapshots.book(venue).join());
        }
    }

    @Test void tradeBaselineRequestsOnlyTheSelectedMarketPrice() {
        for (Venue venue : Venue.values()) {
            reset(http);
            respond(PRICE, "{}", 200, switch (venue) {
                case KRX -> "J";
                case NXT -> "NX";
                case INTEGRATED -> "UN";
            });
            assertEquals(6818855L, snapshots.price(venue).join());
            verify(http).sendAsync(any(), any());
        }
    }
}
