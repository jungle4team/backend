package com.stock.api.market.candle;

import com.stock.api.market.model.MarketKey;
import java.time.LocalTime;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static com.stock.api.market.candle.MinuteCandle.State.*;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class JdbcCandleStoreTest {
    @Autowired DataSource source;

    @Test void isolatesMarketsProtectsConfirmedRowsAndReadsHistoryInTimeOrder() {
        var db = new JdbcTemplate(source);
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
            status.setRollbackOnly();
            String schema = "candle_test_" + UUID.randomUUID().toString().replace("-", "");
            db.execute("CREATE SCHEMA " + schema);
            db.execute("SET LOCAL search_path TO " + schema);
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V4__minute_candles.sql")).execute(source);
            var store = new JdbcCandleStore(source);
            var time = LocalTime.of(9, 0);
            var nxt = new MarketKey("005930", MarketKey.Venue.NXT, DAY);
            var first = new MinuteCandle(SAMSUNG, time, 90, 102, 89, 100, 100, CONFIRMED);
            var partial = new MinuteCandle(SAMSUNG, time, 95, 100, 90, 97, 4, PROVISIONAL);
            var other = new MinuteCandle(nxt, time, 95, 101, 90, 99, 20, CONFIRMED);
            var last = new MinuteCandle(SAMSUNG, time.plusMinutes(2), 100, 110, 90, 101, 11, CONFIRMED);
            store.save(partial);
            store.save(other);
            store.save(last);
            var late = new MinuteCandle(SAMSUNG, time, 95, 95, 95, 95, 1, CONFIRMED);
            store.backfill(List.of(late), () -> true);
            assertEquals(List.of(partial, last), store.before(SAMSUNG, Optional.empty(), 10));
            store.backfill(List.of(first), () -> true);
            store.backfill(List.of(late), () -> true);
            assertEquals(List.of(first, last), store.before(SAMSUNG, Optional.empty(), 10));
            store.replace(SAMSUNG, time, time.plusMinutes(1), List.of(first));
            store.save(partial);
            var history = new JdbcCandleStore(source);
            assertEquals(List.of(first, last), history.before(SAMSUNG, Optional.empty(), 10));
            assertEquals(List.of(last), history.before(SAMSUNG, Optional.empty(), 1));
            assertEquals(List.of(first), history.before(SAMSUNG, Optional.of(last.start()), 1));
            assertEquals(List.of(other), history.before(nxt, Optional.empty(), 1));
            assertThrows(IllegalArgumentException.class, () -> store.replace(SAMSUNG, time, time, List.of(other)));
            assertEquals(List.of(first, last), history.before(SAMSUNG, Optional.empty(), 10));
        });
    }
}
