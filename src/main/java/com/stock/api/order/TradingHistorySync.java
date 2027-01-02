package com.stock.api.order;

import com.stock.api.auth.KisAccountResolver.Binding;
import com.stock.api.kis.KisAuthenticatedClient;
import com.stock.api.kis.KisReadRequest.*;
import java.time.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("local & !prod & !demo & !order-mock & !mock-orders")
public class TradingHistorySync {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final LocalTime CUTOFF = LocalTime.of(20, 10);
    private static final int BLOCK_DAYS = 30;
    private static final int RECHECK_DAYS = 7;
    private final int backfillDays;
    private final TradingHistoryStore store;
    private final KisAuthenticatedClient client;

    TradingHistorySync(TradingHistoryStore store, KisAuthenticatedClient client,
                       @Value("${trade.history.backfill-days:366}") int backfillDays) {
        if (backfillDays < 1) throw new IllegalArgumentException("수집 기간은 1일 이상이어야 합니다.");
        this.store = store;
        this.client = client;
        this.backfillDays = backfillDays;
    }

    /** One block per account and sweep. The latest completed calendar day takes priority over older gaps. */
    public void collectNext(Binding owner, Clock clock) {
        var now = clock.instant().atZone(SEOUL);
        var target = now.toLocalTime().isBefore(CUTOFF) ? now.toLocalDate().minusDays(1) : now.toLocalDate();
        var gap = store.newestGap(owner.accountId(), target.minusDays(backfillDays - 1L), target);
        if (gap.isEmpty()) return;
        var missing = gap.get();
        var end = missing.end();
        var start = end.minusDays(BLOCK_DAYS - 1);
        if (missing.previous() != null && !missing.previous().isBefore(start)) {
            start = missing.previous().plusDays(1);
        }
        if (end.equals(target) && start.isAfter(end.minusDays(RECHECK_DAYS - 1))) {
            start = end.minusDays(RECHECK_DAYS - 1);
        }
        if (start.isBefore(missing.firstDay())) start = missing.firstDay();

        var period = new TradingPeriod(start, end, null);
        var started = Instant.now();
        var orders = client.executeRead(owner.userId(), owner.accountId(), new PeriodOrders(period));
        var profits = client.executeRead(owner.userId(), owner.accountId(), new PeriodProfits(period));
        store.save(owner, start, end, started, Instant.now(), orders, profits.trades());
    }
}
