package com.stock.api.market.quote;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.stock.api.market.model.StockSymbol;
import com.stock.api.market.model.TradeTick;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.MarketPhase;
import io.swagger.v3.oas.annotations.Operation;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/stocks/{symbol}")
public class QuoteController {
    private final Optional<QuoteClientProvider> provider;

    public QuoteController(Optional<QuoteClientProvider> provider) {
        this.provider = provider;
    }

    public enum Period { DAILY, WEEKLY, MONTHLY }
    public enum Basis { ORIGINAL, ADJUSTED }

    public enum MarketWarning { NONE, CAUTION, WARNING, RISK, UNKNOWN }

    public record Price(String symbol, Venue venue, Basis basis, LocalDate tradingDay,
            long price, Long open, Long high, Long low, Long volume, OffsetDateTime fetchedAt,
            Long week52High, LocalDate week52HighDate, BigDecimal changeFrom52WeekHighPct,
            Long week52Low, LocalDate week52LowDate, BigDecimal changeFrom52WeekLowPct,
            BigDecimal changePercent, Long marketCapKrw, Long upperLimitPrice, Long lowerLimitPrice,
            Boolean temporarilyHalted, Boolean managed, MarketWarning marketWarning, String industryName) {
        public Price(String symbol, Venue venue, Basis basis, LocalDate tradingDay,
                long price, Long open, Long high, Long low, Long volume, OffsetDateTime fetchedAt) {
            this(symbol, venue, basis, tradingDay, price, open, high, low, volume, fetchedAt,
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }

        public static Price fromTick(TradeTick tick, Venue venue, OffsetDateTime receivedAt) {
            return fromTick(tick, venue, receivedAt, null);
        }

        public static Price fromTick(TradeTick tick, Venue venue, OffsetDateTime receivedAt, Long marketCapKrw) {
            return new Price(tick.symbol(), venue, Basis.ORIGINAL, tick.date(), tick.price(), null, null, null,
                    tick.cumulativeVolume(), receivedAt, null, null, null, null, null, null, tick.changePercent(),
                    marketCapKrw, null, null, null, null, null, null);
        }

        public static Price currentOnly(String symbol, Venue venue, BigDecimal currentPriceKrw) {
            long value = currentPriceKrw.longValueExact();
            if (value < 0) throw new IllegalArgumentException("Invalid price");
            if (value == 0) return null;
            return new Price(symbol, venue, Basis.ORIGINAL, null, value, null, null, null, null, now());
        }
    }

    public record Session(String symbol, Venue venue, LocalDate tradingDay, MarketPhase phase,
            String operatingCode, OffsetTime quoteTime, OffsetDateTime fetchedAt) {}
    public record IndustryQuote(String symbol, BigDecimal changePercent, OffsetDateTime fetchedAt) {}
    public record IndustryComparison(Venue venue, String industryName, LocalDate tradingDay,
            List<IndustryQuote> members) {}
    public record NetShares(long individual, long foreign, long institutional) {}
    public record InvestorFlow(String symbol, Venue venue, LocalDate asOf, OffsetDateTime fetchedAt,
            NetShares oneDay, NetShares fiveDays, NetShares twentyDays) {}
    public record ViStatus(String symbol, Venue venue, LocalDate tradingDay, OffsetDateTime fetchedAt,
            Boolean active, OffsetTime triggeredAt, OffsetTime releasedAt,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            RiskSnapshot risk) {
        public ViStatus(String symbol, Venue venue, LocalDate day, OffsetDateTime fetchedAt,
                        Boolean active, OffsetTime triggeredAt, OffsetTime releasedAt) {
            this(symbol,venue,day,fetchedAt,active,triggeredAt,releasedAt,null);
        }
    }
    public record RiskSnapshot(OffsetDateTime observedAt, Boolean halted, String reason) {}
    public record MarketCalendar(Venue venue, LocalDate date, Boolean openDay, LocalDate nextTradingDay,
            OffsetDateTime nextRegularOpenAt, OffsetDateTime fetchedAt) {}
    public record Candle(LocalDate tradingDay, long open, long high, long low, long close, long volume) {}
    public record History(String symbol, Venue venue, Period period, Basis basis,
            LocalDate from, LocalDate to, List<Candle> candles, OffsetDateTime fetchedAt,
            @JsonInclude(JsonInclude.Include.NON_EMPTY)
            List<LocalDate> provisionalDays) {
        public History(String symbol, Venue venue, Period period, Basis basis, LocalDate from, LocalDate to,
                       List<Candle> candles, OffsetDateTime fetchedAt) {
            this(symbol,venue,period,basis,from,to,candles,fetchedAt,List.of());
        }
    }

    static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneId.of("Asia/Seoul"));
    }

    @GetMapping("/quotes")
    @Operation(summary = "국내 주식 현재가 조회", tags = "시세")
    public ApiResponse<Price> price(@PathVariable("symbol") String symbol,
            @RequestParam("venue") Venue venue) {
        return read(symbol, venue, QuoteClientProvider.Client::price);
    }

    @GetMapping("/market-status")
    @Operation(summary = "국내 주식 장 상태 조회", tags = "시세")
    public ApiResponse<Session> session(@PathVariable("symbol") String symbol,
            @RequestParam("venue") Venue venue) {
        return read(symbol, venue, QuoteClientProvider.Client::session);
    }

    @GetMapping("/industry-comparison")
    @Operation(summary = "지정한 비교 후보에서 같은 업종 종목의 등락률 조회", tags = "시세")
    public ApiResponse<IndustryComparison> compare(@PathVariable("symbol") String symbol,
            @RequestParam("venue") Venue venue, @RequestParam("peers") List<String> peers) {
        // Bound provider calls and authorize each stock separately.
        if (peers.isEmpty() || peers.size() > 4 || peers.contains(symbol)
                || peers.size() != new HashSet<>(peers).size()
                || peers.stream().anyMatch(peer -> !StockSymbol.valid(peer)))
            throw new ResponseStatusException(BAD_REQUEST);
        var base = read(symbol, venue, QuoteClientProvider.Client::price).data();
        if (base.industryName() == null || base.industryName().isBlank())
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        var members = new ArrayList<IndustryQuote>();
        members.add(new IndustryQuote(symbol, base.changePercent(), base.fetchedAt()));
        for (String peer : peers) {
            var next = read(peer, venue, QuoteClientProvider.Client::price).data();
            if (base.industryName().equals(next.industryName())
                    && Objects.equals(base.tradingDay(), next.tradingDay())
                    && base.fetchedAt().toLocalDate().equals(next.fetchedAt().toLocalDate()))
                members.add(new IndustryQuote(peer, next.changePercent(), next.fetchedAt()));
        }
        return new ApiResponse<>(new IndustryComparison(venue, base.industryName(), base.tradingDay(),
                List.copyOf(members)));
    }

    @GetMapping("/investor-flow")
    @Operation(summary = "KRX·NXT 종목별 장 마감 순매수 수량 조회", tags = "시세")
    public ApiResponse<InvestorFlow> investorFlow(@PathVariable("symbol") String symbol,
            @RequestParam("venue") Venue venue) {
        if (venue == Venue.INTEGRATED) throw new ResponseStatusException(BAD_REQUEST);
        return read(symbol, venue, QuoteClientProvider.Client::investorFlow);
    }

    @GetMapping("/vi-status")
    @Operation(summary = "KRX 종목별 당일 VI 발동 및 해제 조회", tags = "시세")
    public ApiResponse<ViStatus> viStatus(@PathVariable("symbol") String symbol,
            @RequestParam("venue") Venue venue) {
        if (venue != Venue.KRX) throw new ResponseStatusException(BAD_REQUEST);
        return read(symbol, venue, QuoteClientProvider.Client::viStatus);
    }

    @GetMapping("/market-calendar")
    @Operation(summary = "KRX 오늘 개장일 여부와 다음 거래일 조회", tags = "시세")
    public ApiResponse<MarketCalendar> calendar(@PathVariable("symbol") String symbol,
            @RequestParam("venue") Venue venue) {
        if (venue != Venue.KRX) throw new ResponseStatusException(BAD_REQUEST);
        return read(symbol, venue, QuoteClientProvider.Client::calendar);
    }

    @GetMapping("/candles")
    @Operation(summary = "국내 주식 일봉·주봉·월봉 조회", tags = "시세")
    public ApiResponse<History> candles(@PathVariable("symbol") String symbol,
            @RequestParam("venue") Venue venue, @RequestParam("period") Period period,
            @RequestParam("basis") Basis basis,
            @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        if (from.getYear() < 1900 || to.isBefore(from) || to.isAfter(now().toLocalDate())
                || to.isAfter(from.plusYears(period == Period.DAILY ? 5 : 10))) {
            throw new ResponseStatusException(BAD_REQUEST);
        }
        return read(symbol, venue, client -> client.history(period, basis, from, to));
    }

    private <T> ApiResponse<T> read(String symbol, Venue venue,
            Function<QuoteClientProvider.Client, T> request) {
        if (!StockSymbol.valid(symbol)) throw new ResponseStatusException(BAD_REQUEST);
        var client = provider.flatMap(p -> p.forCurrentUser(symbol, venue))
                .orElseThrow(() -> new ResponseStatusException(SERVICE_UNAVAILABLE));
        Optional<T> result;
        try {
            result = Optional.ofNullable(request.apply(client));
        } catch (ResponseStatusException failure) {
            if (failure.getStatusCode().isSameCodeAs(UNAUTHORIZED)
                    || failure.getStatusCode().isSameCodeAs(FORBIDDEN)
                    || failure.getStatusCode().isSameCodeAs(NOT_FOUND)
                    || failure.getStatusCode().isSameCodeAs(SERVICE_UNAVAILABLE)) {
                throw new ResponseStatusException(failure.getStatusCode());
            }
            throw new ResponseStatusException(BAD_GATEWAY);
        } catch (RuntimeException failure) {
            throw new ResponseStatusException(BAD_GATEWAY);
        }
        return new ApiResponse<>(result.orElseThrow(() -> new ResponseStatusException(NOT_FOUND)));
    }
}
