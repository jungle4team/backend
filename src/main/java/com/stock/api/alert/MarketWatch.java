package com.stock.api.alert;

import com.stock.api.market.model.MarketKey.Venue;
import com.stock.api.market.model.StockSymbol;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

public record MarketWatch(UUID id, Scope scope, String symbol, Venue venue, Condition condition,
                          Long targetPrice, Long referencePrice, BigDecimal dropPercent,
                          BigDecimal volumeMultiple, Long minTradeAmountKrw, int cooldownSeconds,
                          State status) {
    public enum Scope { SYMBOL, WATCHLIST }
    public enum Condition { AT_OR_ABOVE, AT_OR_BELOW, DROP_PERCENT, VOLUME_SPIKE }
    public enum State { ACTIVE, PAUSED }
    public record Request(Scope scope, String symbol, Venue venue, Condition condition, Long targetPrice,
                          Long referencePrice, BigDecimal dropPercent, BigDecimal volumeMultiple,
                          Long minTradeAmountKrw, Integer cooldownSeconds, Object reservation) {
        MarketWatch validate() {
            int seconds = cooldownSeconds == null ? 300 : cooldownSeconds;
            Scope target = scope == null ? Scope.SYMBOL : scope;
            if ((target == Scope.SYMBOL ? !StockSymbol.valid(symbol) : symbol != null) || venue != Venue.KRX || condition == null || reservation != null
                    || seconds < 1 || seconds > 86400 || minTradeAmountKrw != null && minTradeAmountKrw < 0
                    || volumeMultiple == null && minTradeAmountKrw != null
                    || volumeMultiple != null && (volumeMultiple.signum() <= 0 || volumeMultiple.scale() > 4
                            || volumeMultiple.compareTo(BigDecimal.valueOf(1000000)) > 0)
                    || condition == Condition.VOLUME_SPIKE && (volumeMultiple == null || targetPrice != null
                            || referencePrice != null || dropPercent != null)) throw new ResponseStatusException(BAD_REQUEST);
            var watch = new MarketWatch(UUID.randomUUID(),target,symbol,venue,condition,targetPrice,referencePrice,
                    dropPercent,volumeMultiple,volumeMultiple == null ? null : Objects.requireNonNullElse(minTradeAmountKrw,0L),
                    seconds,State.ACTIVE);
            if (condition != Condition.VOLUME_SPIKE) watch.priceRule().validatePrice();
            return watch;
        }
    }

    private AlertRoom.Rule priceRule() {
        return new AlertRoom.Rule(symbol,venue,AlertRoom.Condition.valueOf(condition.name()),
                targetPrice,referencePrice,dropPercent,null);
    }

    boolean matches(long price, VolumeWindow.Bar bar) {
        if (volumeMultiple != null && (bar == null || !bar.matches(volumeMultiple,minTradeAmountKrw))) return false;
        return condition == Condition.VOLUME_SPIKE || priceRule().matches(price);
    }

    public record Notice(long id, List<UUID> alertIds, String symbol, Venue venue, long price,
                         Instant minute, Long volume, BigDecimal volumeRatio, Long tradeAmountKrw,
                         Instant createdAt, Instant readAt) {}
}
