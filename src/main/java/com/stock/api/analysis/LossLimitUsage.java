package com.stock.api.analysis;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static java.math.BigDecimal.valueOf;

final class LossLimitUsage {
    enum Level { NORMAL, NEAR, REACHED }
    enum Coverage { NO_OBSERVATIONS, PARTIAL, OBSERVED }
    enum Basis { ORDER_GROSS_LOSS_V1 }

    @Schema(name = "LossLimitObservation")
    record Observation(Instant observedAt, long policyVersion, long limitKrw, BigDecimal usedLossKrw,
                       BigDecimal remainingKrw, BigDecimal usagePct, Level level, Basis basis) {
        static Observation of(Instant at, long version, long limit, BigDecimal used, Basis basis) {
            var threshold = valueOf(limit);
            var level = used.compareTo(threshold) >= 0 ? Level.REACHED
                    : used.movePointRight(2).compareTo(threshold.multiply(valueOf(80))) >= 0
                    ? Level.NEAR : Level.NORMAL;
            return new Observation(at, version, limit, used, threshold.subtract(used).max(BigDecimal.ZERO),
                    RealizedPerformance.percent(used, threshold), level, basis);
        }

        private boolean higherThan(Observation other) {
            return usedLossKrw.multiply(valueOf(other.limitKrw))
                    .compareTo(other.usedLossKrw.multiply(valueOf(limitKrw))) > 0;
        }
    }

    @Schema(name = "LossLimitDay")
    record Day(int observationCount, Observation latest, Observation peak) {
        // Called in ascending observation time. Keep the first occurrence of a tied peak.
        Day append(Observation next) {
            return new Day(observationCount + 1, next, next.higherThan(peak) ? next : peak);
        }
    }

    @Schema(name = "LossLimitSummary")
    record Summary(Coverage status, int observedDays, int missingDays,
                   @Schema(nullable = true, description = "일별 최대 사용률이 80% 이상 100% 미만인 관측일")
                   Integer nearDays, @Schema(nullable = true, description = "일별 최대 사용률이 100% 이상인 관측일")
                   Integer reachedDays, List<LocalDate> nearDates, List<LocalDate> reachedDates,
                   List<LocalDate> missingDates) {}

    static Summary summarize(List<LocalDate> dates, Map<LocalDate, Day> days) {
        var near = new ArrayList<LocalDate>();
        var reached = new ArrayList<LocalDate>();
        var missing = new ArrayList<LocalDate>();
        for (var date : dates) {
            var day = days.get(date);
            if (day == null) missing.add(date);
            else if (day.peak.level == Level.REACHED) reached.add(date);
            else if (day.peak.level == Level.NEAR) near.add(date);
        }
        int observed = dates.size() - missing.size();
        var status = observed == 0 ? Coverage.NO_OBSERVATIONS : missing.isEmpty() ? Coverage.OBSERVED : Coverage.PARTIAL;
        return new Summary(status, observed, missing.size(), observed == 0 ? null : near.size(),
                observed == 0 ? null : reached.size(), near, reached, missing);
    }
}
