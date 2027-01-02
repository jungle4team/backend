package com.stock.api.analysis;

import com.stock.api.auth.KisAccountResolver;
import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.KisAuthenticatedClient;
import com.stock.api.kis.KisOrderHistory.Entry;
import com.stock.api.kis.KisOrderHistory.Side;
import com.stock.api.kis.KisPeriodProfit.Trade;
import com.stock.api.kis.KisProfiles;
import com.stock.api.kis.KisReadRequest.*;
import com.stock.api.market.quote.KrxSessions;
import com.stock.api.order.TradingHistoryStore.OrderFills;
import com.stock.api.order.TradingHistoryStore.ReportDay;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

import static com.stock.api.analysis.LossLimitService.SEOUL;
import static java.math.BigDecimal.ZERO;
import static java.math.BigDecimal.valueOf;

@Component
@Profile(KisProfiles.TRADING)
@ConditionalOnProperty(name = "loss.limit.observation.enabled", havingValue = "true")
class LossLimitJob {
    private static final Logger log = LoggerFactory.getLogger(LossLimitJob.class);
    private final KrxSessions sessions;
    private final KisAccountResolver accounts;
    private final KisAuthenticatedClient client;
    private final LossLimitService limits;

    LossLimitJob(KrxSessions sessions, KisAccountResolver accounts, KisAuthenticatedClient client,
                 LossLimitService limits) {
        this.sessions = sessions;
        this.accounts = accounts;
        this.client = client;
        this.limits = limits;
    }

    @Bean(defaultCandidate = false)
    static ThreadPoolTaskScheduler lossLimitScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("loss-limit-");
        return scheduler;
    }

    @Scheduled(cron = "0 */5 * * * *", zone = "Asia/Seoul", scheduler = "lossLimitScheduler")
    void run() {
        try {
            collect(Clock.systemUTC());
        } catch (RuntimeException e) {
            log.warn("손실 한도 관측 대상 조회 실패 ({})", e.getClass().getSimpleName());
        }
    }

    void collect(Clock clock) {
        var now = clock.instant().atZone(SEOUL);
        var day = now.toLocalDate();
        var hours = sessions.sessions().get(day);
        if (hours == null || now.toLocalTime().isBefore(hours.open())) return;
        var end = day.atTime(hours.close()).atZone(SEOUL).plusMinutes(5).plusSeconds(59).toInstant();
        if (now.toInstant().isAfter(end)) return;
        for (var owner : accounts.activeBindings()) {
            var start = clock.instant();
            if (start.isAfter(end)) break;
            try {
                sample(owner, day, start, clock);
            } catch (RuntimeException e) {
                log.warn("손실 한도 관측 실패. 다음 주기에 재시도 ({})", e.getClass().getSimpleName());
            }
        }
    }

    private void sample(Binding owner, LocalDate day, Instant start, Clock clock) {
        var policy = limits.forCollection(owner, start);
        if (policy == null) return;
        var period = new TradingPeriod(day, day, null);
        var orders = client.executeRead(owner.userId(), owner.accountId(), new PeriodOrders(period));
        var profits = client.executeRead(owner.userId(), owner.accountId(), new PeriodProfits(period));
        var at = clock.instant();
        if (!at.atZone(SEOUL).toLocalDate().equals(day) || at.isBefore(start)) return;
        var used = grossLoss(at, orders, profits.trades());
        if (used == null) {
            log.warn("주문·매매손익 대조 불가. 손실 한도 관측 생략");
            return;
        }
        limits.observe(owner, policy.version(), at, used);
    }

    /** Cumulative per receipt. A winning sale never cancels another receipt's loss. */
    static BigDecimal grossLoss(Instant at, List<Entry> orders, List<Trade> trades) {
        var day = at.atZone(SEOUL).toLocalDate();
        record Receipt(String branch, String orderNo) {}
        var receipts = new HashSet<Receipt>();
        var fills = new HashMap<String, OrderFills>();
        for (var order : orders) {
            if (!order.orderedAt().atZoneSameInstant(SEOUL).toLocalDate().equals(day)
                    || !receipts.add(new Receipt(Objects.toString(order.branch(), ""), order.orderNo()))) return null;
            long qty = order.filledQuantity();
            var amount = order.filledAmountKrw();
            if (qty < 0 || amount == null || amount.signum() != Long.signum(qty)) return null;
            if (qty == 0) continue;
            var side = order.side() == Side.SELL ? new OrderFills(0, ZERO, qty, amount)
                    : new OrderFills(qty, amount, 0, ZERO);
            fills.merge(order.symbol(), side, OrderFills::plus);
        }
        for (var trade : trades) {
            if (!day.equals(trade.tradingDay()) || !fills.containsKey(trade.symbol())) return null;
        }
        var audit = RealizedPerformance.day(new ReportDay(at, trades, fills));
        if (audit.totals().netProfitKrw() == null) return null;

        // Without ordered lot costs we cannot split multiple bases or same-day buy/sell rows across receipts.
        var bases = new HashMap<String, BigDecimal>();
        for (var sale : audit.rows()) {
            if (fills.get(sale.symbol()).buyQuantity() != 0
                    || bases.put(sale.symbol(), sale.purchasePriceKrw()) != null) return null;
        }
        var used = ZERO;
        for (var order : orders) {
            if (order.side() != Side.SELL || order.filledQuantity() == 0) continue;
            var cost = bases.get(order.symbol()).multiply(valueOf(order.filledQuantity()));
            used = used.add(cost.subtract(order.filledAmountKrw()).max(ZERO));
        }
        return used;
    }
}
