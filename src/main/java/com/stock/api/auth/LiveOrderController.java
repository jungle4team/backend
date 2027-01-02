package com.stock.api.auth;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.order.guard.OrderBlock;
import com.stock.api.order.guard.OrderBlock.Reason;
import com.stock.api.common.response.ApiError;
import com.stock.api.common.response.ApiResponse;
import com.stock.api.kis.*;
import com.stock.api.market.model.MarketKey;
import com.stock.api.order.guard.JdbcLiveActions;
import com.stock.api.order.guard.JdbcLiveOrderJournal;
import com.stock.api.order.guard.LiveOrderGuard.InstrumentLimits;
import com.stock.api.order.guard.LiveOrderGuard.Market;
import com.stock.api.order.guard.LiveOrderGuard.Mode;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.port.OrderGateway.*;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.annotation.PostConstruct;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** An explicit server binding is required even when the feature flag is on. */
@RestController
@Profile(KisProfiles.TRADING)
@ConditionalOnProperty(name = "orders.live.enabled", havingValue = "true")
@RequestMapping("/api/accounts/{accountId}/live-orders")
public final class LiveOrderController {
    public interface Rules {
        default boolean manualLimits() { return false; }
        default Mode mode() { return Mode.DISABLED; }
        boolean locked(long userId, BrokerAccount account);
        Limits limits(long userId, BrokerAccount account, MarketKey key, long limitOrZero);
    }

    public record Limits(boolean allowed, long tickSize, long maxQuantity) implements InstrumentLimits {}
    public record Server(Rules rules, Clock clock, Duration maxAge, KisOrderChannels channels,
                         BooleanSupplier accepting) {
        public Server(Rules rules, Clock clock, Duration maxAge, KisOrderChannels channels) {
            this(rules, clock, maxAge, channels, () -> true);
        }

        boolean dispatchEnabled() { return channels != null && rules.mode() == Mode.LIVE && accepting.getAsBoolean(); }
    }
    public enum Kind { LIMIT, MARKET, REVISE_LIMIT, REVISE_MARKET, CANCEL }
    // SOR identifies an existing broker order. It must never become a market-data subscription.
    public enum Route { KRX, NXT, SOR, INTEGRATED }
    public record Terms(@NotNull UUID clientOrderId, @NotNull LocalDate tradingDay, @NotNull Kind kind,
                        @NotNull @Pattern(regexp="[0-9A-Z]{6}") String symbol, @NotNull Side side,
                        @Positive long quantity, @Positive Long limitPrice, UUID originalClientOrderId,
                        Route venue,
                        @Schema(description = "취소 시 선택한 당일 내역의 orderNo 원문. 앞자리 0 유지")
                        String originalOrderNo) {
        public Terms(UUID clientOrderId, LocalDate tradingDay, Kind kind, String symbol, Side side,
                     long quantity, Long limitPrice, UUID originalClientOrderId, Venue venue) {
            this(clientOrderId, tradingDay, kind, symbol, side, quantity, limitPrice, originalClientOrderId, venue, null);
        }

        public Terms(UUID clientOrderId, LocalDate tradingDay, Kind kind, String symbol, Side side,
                     long quantity, Long limitPrice, UUID originalClientOrderId, Venue venue, String originalOrderNo) {
            this(clientOrderId, tradingDay, kind, symbol, side, quantity, limitPrice, originalClientOrderId,
                    venue == null ? Route.KRX : Route.valueOf(venue.name()), originalOrderNo);
        }
        public Terms {
            if (venue == null) venue = Route.KRX;
        }

        public Terms(UUID clientOrderId, LocalDate tradingDay, Kind kind, String symbol, Side side,
                     long quantity, Long limitPrice, UUID originalClientOrderId) {
            this(clientOrderId, tradingDay, kind, symbol, side, quantity, limitPrice, originalClientOrderId, Venue.KRX);
        }
    }
    public record Review(UUID id, long accountId, Terms terms, long riskPrice, Instant expiresAt,
                         Long estimatedPrice, Long expectedAmount, BigDecimal projectedWeightPercent) {
        public Review {
            // JSON clients may round-trip e.g. 21.00 as 21.
            if (projectedWeightPercent != null) projectedWeightPercent = projectedWeightPercent.stripTrailingZeros();
        }
    }
    public record Confirmation(@NotNull Review review, boolean confirmed) {}
    public record Status(Review review, State state) {}

    private final Server server;
    private final KrxOrderMarket marketData;
    private final KisAccountResolver accounts;
    private final JdbcLiveOrderJournal limits;
    private final JdbcLiveActions actions;
    private final KisAuthenticatedClient reads;
    private final KisReceiptCancels receipts;
    private final SellAll sellAll;

    LiveOrderController(Server server, KrxOrderMarket marketData, KisAccountResolver accounts, JdbcLiveOrderJournal limits,
                        DataSource database, KisAuthenticatedClient reads) {
        this.server = server;
        this.marketData = marketData;
        this.accounts = accounts;
        this.limits = limits;
        this.actions = new JdbcLiveActions(database);
        this.reads = reads;
        this.receipts = new KisReceiptCancels(database, reads, server);
        this.sellAll = new SellAll(database, reads, server.clock());
    }

    @PostConstruct
    void validateLiveBudget() {
        server.channels().requireLiveBudget(server.maxAge());
    }

    private final class Request implements KisLiveOrders.Policy {
        private boolean exactSell;
        public boolean requireExactSell() { return exactSell; }
        final HttpServletRequest http;
        final AccountSession login;
        final BrokerAccount account;
        final KisLiveActions changes;
        final KisLiveOrders orders;

        Request(HttpServletRequest http, long accountId) {
            this.http = http;
            login = (AccountSession) http.getAttribute(AccountSession.ATTRIBUTE);
            account = new BrokerAccount(accountId);
            if (mode() != Mode.LIVE) throw new SecurityException();
            // Admit once. A drain must not interrupt a broker handoff or its durable receipt commit.
            if ("POST".equals(http.getMethod()) && !server.dispatchEnabled()) throw new Draining();
            accounts.requireOwnedAccount(currentUserId(), accountId);
            if ("POST".equals(http.getMethod()) && !login.beginOrderInteraction()) throw new OrderIdle();
            changes = new KisLiveActions(this, accounts, actions, server.clock(), server.maxAge(), reads, server.channels());
            orders = new KisLiveOrders(this, accounts, limits, server.clock(), server.maxAge(), reads, server.channels()::forUser);
        }

        public long currentUserId() {
            var session = http.getSession(false);
            if (session == null || login == null || !login.consented()
                    || session.getAttribute(AccountSession.ATTRIBUTE) != login) throw new SecurityException();
            return login.userId();
        }
        public boolean manualLimits() { return server.rules().manualLimits(); }
        public Mode mode() { return server.rules().mode(); }
        public boolean tradingLocked(long userId, BrokerAccount target) {
            return login.ordersLocked() || !account.equals(target) || server.rules().locked(userId, target);
        }
        public Limits draftLimits(long userId, BrokerAccount target, MarketKey key, long price) {
            if (!account.equals(target) || userId != currentUserId()) throw new SecurityException();
            return server.rules().limits(userId, target, key, price);
        }
        public Market market(long userId, BrokerAccount target, MarketKey key, long price) {
            return prepareMarket(userId, target, key, price).get();
        }
        public Supplier<Market> prepareMarket(long userId, BrokerAccount target, MarketKey key, long price) {
            if (!account.equals(target) || userId != currentUserId()) throw new SecurityException();
            return marketData.forSession(login).prepareChange(userId, target, key, price, server);
        }
        public Supplier<KisLiveOrders.CancelWindow> prepareCancellation(long user, BrokerAccount target, MarketKey key) {
            if (!account.equals(target) || user != currentUserId()) throw new SecurityException();
            return marketData.forSession(login).prepareCancellation(key, server.clock());
        }

        public Supplier<Market> prepareNewLimit(long userId, BrokerAccount target, MarketKey key, long price) {
            if (!account.equals(target) || userId != currentUserId()) throw new SecurityException();
            return marketData.forSession(login).prepare(userId, target, key, price, server);
        }

        public Supplier<Market> prepareMarketPrice(long user, BrokerAccount target, MarketKey key) {
            if (!account.equals(target) || user != currentUserId()) throw new SecurityException();
            return marketData.forSession(login).prepareMarketPrice(user, target, key, server);
        }

        KisLiveActions.View load(UUID id) {
            var view = changes.find(id);
            if (!account.equals(view.review().command().key().account())) throw new SecurityException();
            return view;
        }
    }

    private static final String ORDER_ACCESS = "주문 활동이 30분 이상 없으면 ORDER_LOCKED. 다시 인증해 주세요. "
            + "주문 권한이 없으면 FORBIDDEN, CSRF 검증에 실패하면 CSRF_INVALID입니다.";
    private static final String LIMIT_CONFLICT = "venue 생략 시 KRX. NXT는 애프터마켓 신규 수동 지정가만 지원하며 동일한 사유에 NXT_ 접두어를 사용합니다. 지정가 전송 전 차단 사유는 KRX_LIMIT, KRX_CALENDAR, KRX_TIME, "
            + "KRX_PRICE, KRX_SESSION, KRX_STALE, KRX_DISCONNECTED, KRX_WRONG_VIEW, "
            + "KRX_TRADE_UNSAFE입니다. 한투 시세의 수동 지정가에는 호가 지연·한쪽 잔량 부재를 경고만 표시합니다. "
            + "키움 시세는 양방향 호가가 필요합니다. 위험 정보 미확인 RISK_UNCONFIRMED, 만료 RISK_STALE, "
            + "정지 TRADING_HALTED, VI 발동 VI_ACTIVE를 ORDER_UNAVAILABLE의 reason으로 구분합니다. 재전송 허가는 아닙니다. ";
    private static final String VI_CONFLICT = "KRX 신규·정정은 VI 발동 중이면 VI_ACTIVE, 조회 실패나 잘못된 응답은 VI_UNCONFIRMED. "
            + "정상 조회에서 당일 이력이 없는 빈 배열(output=[])이면 지정가는 다음 검사를 진행하고 "
            + "시장가는 VI_UNCONFIRMED로 차단합니다.";

    private void requireRoute(HttpServletRequest http, Terms terms) {
        var headers = http.getHeaders("X-Order-Venue");
        if ((headers.hasMoreElements() && (!terms.venue().name().equals(headers.nextElement()) || headers.hasMoreElements()))
                || terms.venue() == Route.INTEGRATED
                || terms.venue() == Route.SOR && terms.kind() != Kind.CANCEL
                || terms.venue() != Route.KRX && (!server.rules().manualLimits()
                    || terms.kind() != Kind.LIMIT && terms.kind() != Kind.CANCEL
                    || terms.kind() == Kind.CANCEL && terms.originalOrderNo() == null))
            throw new OrderBlock(Reason.ROUTE_UNAVAILABLE);
    }

    @GetMapping("/sell-all")
    ApiResponse<SellAll.Plan> sellAllPlan(HttpServletRequest http, @PathVariable long accountId,
                                          @RequestParam String symbol) {
        var request = new Request(http, accountId);
        var plan = sellAll.read(request.currentUserId(), accountId, symbol);
        if (request.tradingLocked(request.currentUserId(), request.account))
            plan = new SellAll.Plan(accountId, plan.tradingDay(), symbol, plan.heldQuantity(),
                    plan.sellableQuantity(), plan.pendingSells(), SellAll.Step.LOCKED);
        return new ApiResponse<>(plan);
    }

    @PostMapping("/sell-all/drafts")
    ApiResponse<Status> sellAllDraft(HttpServletRequest http, @PathVariable long accountId,
                                     @Valid @RequestBody SellAll.Intent input) {
        var request = new Request(http, accountId);
        long user = request.currentUserId();
        if (request.tradingLocked(user, request.account)) throw new SecurityException();
        var terms = sellAll.next(sellAll.read(user, accountId, input.symbol()), input);
        var result = draft(http, accountId, terms, request);
        if (terms.kind() != Kind.CANCEL) sellAll.mark(user, accountId, result.data().review().id());
        return result;
    }

    @PostMapping("/drafts")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = ORDER_ACCESS,
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = LIMIT_CONFLICT + VI_CONFLICT + " 주문 조건 충돌 시 ORDER_UNAVAILABLE.",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    ApiResponse<Status> draft(HttpServletRequest http, @PathVariable long accountId, @Valid @RequestBody Terms terms) {
        return draft(http, accountId, terms, new Request(http, accountId));
    }

    private ApiResponse<Status> draft(HttpServletRequest http, long accountId, Terms terms, Request request) {
        requireRoute(http, terms);
        var key = new Key(request.account, terms.clientOrderId());
        var day = terms.tradingDay();
        long qty = terms.quantity();
        boolean limit = terms.kind() == Kind.LIMIT || terms.kind() == Kind.REVISE_LIMIT;
        boolean change = terms.kind() != Kind.LIMIT && terms.kind() != Kind.MARKET;
        boolean receiptCancel = terms.kind() == Kind.CANCEL
                && (terms.venue() != Route.KRX || terms.originalClientOrderId() == null);
        if (limit != (terms.limitPrice() != null) || !receiptCancel && change != (terms.originalClientOrderId() != null))
            throw new IllegalArgumentException();
        if ((terms.kind() == Kind.CANCEL) != (terms.originalOrderNo() != null))
            throw new OrderBlock(Reason.REVIEW_MISMATCH);
        long user = request.currentUserId();
        if (request.tradingLocked(user, request.account)) throw new SecurityException();
        if (limit && terms.limitPrice() <= 1)
            throw new KrxOrderMarket.ManualBlocked(terms.venue() + "_LIMIT", "지정가를 다시 입력하세요.");
        var existing = actions.find(user, key);
        if (existing.isPresent()) {
            var result = response(request.load(existing.get().id()));
            if (!terms.equals(result.data().review().terms())) throw new OrderBlock(Reason.REVIEW_MISMATCH);
            return result;
        }
        var prior = receipts.byClient(user, accountId, terms.clientOrderId());
        if (prior.isPresent()) {
            if (!prior.get().review().terms().equals(terms)) throw new OrderBlock(Reason.REVIEW_MISMATCH);
            return new ApiResponse<>(prior.get());
        }
        if (receiptCancel) return new ApiResponse<>(receipts.draft(request, accountId, terms));
        var venue = Venue.valueOf(terms.venue().name());
        if (terms.kind() == Kind.LIMIT) {
            var order = new LimitOrder(key, terms.symbol(), day, terms.side(), terms.limitPrice(), qty, venue);
            if (request.manualLimits()) {
                var market = new MarketKey(terms.symbol(), venue, day);
                request.draftLimits(user, request.account, market, order.limitPrice()).requireLimit(order);
                marketData.forSession(request.login).validateManualDraft(market, order.limitPrice(), server.clock(), server.maxAge());
            }
            return response(request.load(request.orders.draftForReview(order).id()));
        }
        if (!change) return response(request.changes.draftForReview(new KisOrder.Cash(key, day, terms.symbol(),
                terms.side(), KisOrder.Market.INSTANCE, qty)));
        var original = new Key(request.account, terms.originalClientOrderId());
        var parent = actions.find(request.currentUserId(), original).orElseThrow(SecurityException::new);
        if (parent.command().venue() != venue) throw new OrderBlock(Reason.ROUTE_UNAVAILABLE);
        // The selected KIS row must independently identify the same target as the local client ID.
        if (terms.kind() == Kind.CANCEL && (parent.reference() == null
                || !terms.originalOrderNo().equals(parent.reference().orderNumber())))
            throw new OrderBlock(Reason.REVIEW_MISMATCH);
        if (!terms.symbol().equals(parent.symbol()) || terms.side() != parent.side()) throw new IllegalArgumentException();
        return response(request.changes.draftForReview(terms.kind() == Kind.CANCEL
                ? new KisOrder.Cancel(key, day, original, qty)
                : new KisOrder.Revise(key, day, original,
                    limit ? new KisOrder.Limit(terms.limitPrice()) : KisOrder.Market.INSTANCE, qty)));
    }

    @PostMapping("/{id}/submit")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = ORDER_ACCESS,
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = LIMIT_CONFLICT + VI_CONFLICT + " 확인값이나 주문 상태 불일치 시 ORDER_UNAVAILABLE. 접수 여부가 불명확한 OUTCOME_UNKNOWN은 재전송하지 마세요.",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    ApiResponse<Status> submit(HttpServletRequest http, @PathVariable long accountId,
                               @PathVariable UUID id, @Valid @RequestBody Confirmation input) {
        var request = new Request(http, accountId);
        var receipt = receipts.find(request.currentUserId(), accountId, id, false);
        if (receipt.isPresent()) {
            requireRoute(http, receipt.get().review().terms());
            return new ApiResponse<>(receipts.submit(request, accountId, id, input));
        }
        var saved = request.load(id);
        var reviewed = response(saved).data().review();
        if (saved.state() != State.DRAFT) throw new OrderBlock(Reason.ORDER_STATE_CHANGED);
        requireRoute(http, reviewed.terms());
        if (!input.confirmed() || !reviewed.equals(input.review())
                || (reviewed.terms().kind() != Kind.CANCEL && reviewed.estimatedPrice() == null))
            throw new OrderBlock(Reason.REVIEW_MISMATCH);
        request.exactSell = sellAll.recheck(request.currentUserId(), accountId, id, reviewed.terms());
        if (saved.review().command() instanceof KisOrder.Cash cash && cash.price() instanceof KisOrder.Limit price) {
            request.orders.submit(id, new LimitOrder(cash.key(), cash.symbol(), cash.tradingDay(), cash.side(),
                    price.won(), cash.quantity(), cash.venue()), true);
            return response(request.load(id));
        }
        return response(request.changes.submit(saved.review(), true));
    }

    static ApiResponse<Status> response(KisLiveActions.View view) {
        var review = view.review();
        var command = review.command();
        var price = command instanceof KisOrder.Cash cash ? cash.price() :
                command instanceof KisOrder.Revise revise ? revise.price() : null;
        Long limit = price instanceof KisOrder.Limit l ? l.won() : null;
        Kind kind = command instanceof KisOrder.Cancel ? Kind.CANCEL :
                command instanceof KisOrder.Revise ? (limit == null ? Kind.REVISE_MARKET : Kind.REVISE_LIMIT) :
                limit == null ? Kind.MARKET : Kind.LIMIT;
        var terms = new Terms(command.key().clientOrderId(), command.tradingDay(), kind, review.symbol(),
                review.side(), command.quantity(), limit,
                command instanceof KisOrder.Change change ? change.original().clientOrderId() : null, command.venue(),
                kind == Kind.CANCEL ? view.originalOrderNo() : null);
        long account = ((BrokerAccount) command.key().account()).id();
        Long estimatedPrice = view.preview().estimatedPrice();
        Long expectedAmount = estimatedPrice == null ? null : Math.multiplyExact(estimatedPrice, terms.quantity());
        return new ApiResponse<>(new Status(new Review(review.id(), account, terms, review.riskPrice(), review.expiresAt(),
                estimatedPrice, expectedAmount, view.preview().projectedWeightPercent()), view.state()));
    }

    @ExceptionHandler(OutcomeUnknown.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ApiError unknown() { return new ApiError(409, "OUTCOME_UNKNOWN", "접수 여부를 확인 중입니다. 다시 전송하지 마세요."); }

    private static final class Draining extends RuntimeException {}

    @ExceptionHandler(Draining.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    ApiError draining() {
        return new ApiError(503, "ORDER_DRAINING", "서버 준비 또는 종료 중이라 새 주문을 받지 않습니다.");
    }

    private static final class OrderIdle extends SecurityException {}

    @ExceptionHandler(OrderIdle.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    ApiError idle() { return new ApiError(403, "ORDER_LOCKED", "30분 동안 주문 활동이 없어 잠겼습니다. 다시 인증해 주세요."); }

    @ExceptionHandler(SecurityException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    ApiError denied() { return new ApiError(403, "FORBIDDEN", "주문 권한을 확인해 주세요."); }

    @ExceptionHandler(KrxOrderMarket.ManualBlocked.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ApiError manualBlocked(KrxOrderMarket.ManualBlocked failure) {
        return new ApiError(409, failure.code, failure.getMessage() + " 주문을 전송하지 않았어요.");
    }

    @ExceptionHandler(KrxOrderMarket.InterruptedMarket.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ApiError interrupted(KrxOrderMarket.InterruptedMarket violation) {
        return switch (violation.reason) {
            case ACTIVE -> new ApiError(409, "VI_ACTIVE", "VI가 발동해 주문을 중단했습니다. 해제 후 다시 확인해 주세요.");
            case NO_HISTORY -> new ApiError(409, "VI_UNCONFIRMED",
                    "오늘 조회된 VI 이력이 없어 시장가 주문을 중단했습니다. 지정가 주문을 검토해 주세요.");
            case UNCONFIRMED -> new ApiError(409, "VI_UNCONFIRMED", "VI 상태를 확인할 수 없어 주문을 중단했습니다.");
        };
    }

    @ExceptionHandler(OrderBlock.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ApiError blocked(OrderBlock failure) {
        var reason = failure.reason();
        org.slf4j.LoggerFactory.getLogger(LiveOrderController.class).warn("Live order blocked reason={}", reason);
        return new ApiError(409, "ORDER_UNAVAILABLE", reason.message(), reason.name());
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ApiError conflict() { return new ApiError(409, "ORDER_UNAVAILABLE", "주문 상태와 조건을 확인해 주세요."); }

    @ExceptionHandler({IllegalArgumentException.class, ArithmeticException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ApiError invalid() { return new ApiError(400, "INVALID_TERMS", "주문 조건을 확인해 주세요."); }
}
