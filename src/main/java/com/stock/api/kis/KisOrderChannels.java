package com.stock.api.kis;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.kis.ratelimit.KisRestTransport;
import com.stock.api.order.guard.LiveOrderSender;
import com.stock.api.order.kis.KisOrder;
import com.stock.api.order.kis.KisOrderTransport.Reference;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import com.stock.api.order.kis.KisOrderAdapter;
import com.stock.api.order.port.OrderGateway.BrokerAccount;
import com.stock.api.order.port.OrderGateway.OutcomeUnknown;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.ObjectMapper;

/** Explicit server composition only. No Spring registration, public order API or demo fallback. */
public final class KisOrderChannels implements AutoCloseable {
    private record Owner(long userId, BrokerAccount account) {}
    private final KisAccountResolver accounts;
    private final KisVault vault;
    private final KisTokenProvider tokens;
    private final Clock clock;
    private final ObjectMapper json;
    private final Set<String> refusals;
    private final KisRestTransport rest;
    private final int testPort;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(6)).version(HttpClient.Version.HTTP_1_1).build();
    private final ConcurrentHashMap<Owner, KisOrderAdapter> adapters = new ConcurrentHashMap<>();
    private final ThreadLocal<KisOrderHttp.Grant> active = new ThreadLocal<>();

    public KisOrderChannels(KisAccountResolver accounts, KisVault vault, KisTokenProvider tokens,
                            ObjectMapper json, Clock clock, Set<String> refusalCodes) {
        this(accounts, vault, tokens, json, clock, refusalCodes, KisRestTransport.shared(), 0);
    }

    KisOrderChannels(KisAccountResolver accounts, KisVault vault, KisTokenProvider tokens,
                     ObjectMapper json, Clock clock, Set<String> refusalCodes, KisRestTransport rest, int testPort) {
        this.accounts = accounts;
        this.vault = vault;
        this.tokens = tokens;
        this.clock = clock;
        this.json = json;
        this.refusals = Set.copyOf(refusalCodes);
        this.rest = rest;
        this.testPort = testPort;
    }

    /** Budget for an already full window, without new contention, retries or network latency.
     * KRX limit buy: two capacity reads, price, VI, session and POST. A market revision can also need
     * cash, price, VI, session, changeable quantity and POST. Freshness is strictly less than maxAge.
     */
    public void requireLiveBudget(Duration maxAge) {
        var policy = rest.policy();
        int windows = Math.ceilDiv(6, policy.calls());
        if (policy.window().multipliedBy(windows).compareTo(maxAge) >= 0) {
            throw new IllegalStateException("Live orders disabled: KIS REST budget of " + policy.calls()
                    + " per " + policy.window() + " is insufficient for maxAge=" + maxAge
                    + ". Check the permitted KIS_REST_CALLS_PER_SECOND or disable orders.live.enabled.");
        }
    }

    public Optional<Reference> acceptedCashReceipt(long userId, KisOrder command) {
        var account = (BrokerAccount) command.key().account();
        accounts.requireOwnedAccount(userId, account.id());
        var existing = adapters.get(new Owner(userId, account));
        return existing == null ? Optional.empty() : existing.acceptedCashReceipt(command);
    }

    private KisOrderAdapter adapter(long userId, BrokerAccount account) {
        return adapters.computeIfAbsent(new Owner(userId, account), owner ->
                new KisOrderAdapter(account, clock,
                        new KisOrderHttp(account, clock, http, json, rest, active::get, testPort), refusals));
    }

    /** Called only after a durable per-key claim. Serialize with limit orders on the same account. */
    KisOrderAdapter.Result dispatchClaimed(long userId, KisOrder command, Reference parent, long remaining,
                                            Supplier<LongConsumer> sampleCapacity) {
        var account = (BrokerAccount) command.key().account();
        var adapter = adapter(userId, account);
        if (Thread.holdsLock(adapter) || active.get() != null)
            throw new IllegalStateException("Reentrant order");
        synchronized (adapter) {
            var owned = accounts.requireOwnedAccount(userId, account.id());
            var input = vault.open(owned.owner(), owned.sealed());
            var validate = sampleCapacity.get();
            var token = tokens.get(userId, account.id(), input);
            active.set(KisOrderHttp.Grant.change(input, token));
            try {
                return adapter.dispatchClaimed(command, parent, remaining, possible -> {
                    var permit = rest.reserveOrder(Duration.ofSeconds(3), Duration.ofSeconds(5));
                    active.set(new KisOrderHttp.Grant(input, token, permit));
                    var latest = accounts.requireOwnedAccount(userId, account.id());
                    if (!owned.owner().equals(latest.owner()) || !input.equals(vault.open(latest.owner(), latest.sealed()))
                            || !clock.instant().isBefore(token.expiresAt()))
                        throw new IllegalStateException("Broker connection changed");
                    validate.accept(possible);
                });
            } finally {
                var grant = active.get();
                active.remove();
                if (grant.permit() != null) grant.permit().close();
            }
        }
    }

    /** Share one instance across guards. Bind the authenticated principal, never an HTTP account number. */
    public LiveOrderSender forUser(long userId) {
        if (userId <= 0) throw new IllegalArgumentException("Invalid principal");
        return account -> {
            var owned = accounts.requireOwnedAccount(userId, account.id());
            var credentials = vault.open(owned.owner(), owned.sealed());
            var adapter = adapter(userId, account);
            // Capacity reads need the same REST budget. Do not hold the only slot while reading.
            class Reservation {
                KisOrderHttp.Grant grant;
                void prepare() {
                    if (!Thread.holdsLock(adapter) || grant != null)
                        throw new IllegalStateException("Invalid order preparation");
                    var token = tokens.get(userId, account.id(), credentials);
                    var permit = rest.reserveOrder(Duration.ofSeconds(3), Duration.ofSeconds(5));
                    try {
                        var latest = accounts.requireOwnedAccount(userId, account.id());
                        if (!owned.owner().equals(latest.owner())
                                || !credentials.equals(vault.open(latest.owner(), latest.sealed()))
                                || !clock.instant().isBefore(token.expiresAt()))
                            throw new IllegalStateException("Broker connection changed");
                        grant = new KisOrderHttp.Grant(credentials, token, permit);
                    } catch (RuntimeException failure) {
                        permit.close();
                        throw failure;
                    }
                }
                void close() {
                    if (grant != null) grant.permit().close();
                    grant = null;
                }
            }
            var reservation = new Reservation();
            return new LiveOrderSender.Channel(account, adapter, order -> {
                if (!Thread.holdsLock(adapter) || active.get() != null || !account.equals(order.key().account()))
                    throw new IllegalStateException("Order guard required");
                if (reservation.grant == null) throw new IllegalStateException("Missing order permit");
                active.set(reservation.grant);
                try {
                    var result = adapter.submit(new KisOrder.Cash(order));
                    if (result instanceof KisOrderAdapter.Accepted(var ref))
                        return new LiveOrderSender.Accepted(order, ref.branch(), ref.orderNumber());
                    if (result instanceof KisOrderAdapter.Rejected(var code))
                        return new LiveOrderSender.Rejected(order, code);
                    throw new OutcomeUnknown(null);
                } finally {
                    active.remove();
                }
            }, reservation::prepare, reservation::close);
        };
    }

    @Override public void close() { http.close(); }
}
