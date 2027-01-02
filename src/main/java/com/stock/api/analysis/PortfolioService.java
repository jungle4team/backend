package com.stock.api.analysis;

import com.stock.api.account.BalanceService;
import com.stock.api.analysis.PortfolioCalculator.PortfolioResponse;
import com.stock.api.kis.KisProfiles;
import com.stock.api.market.StockCatalog;
import com.stock.api.market.model.StockSymbol;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile(KisProfiles.ACCOUNT)
class PortfolioService {
    record PurchaseChange(@Schema(example = "005930") String symbol,
                          @Schema(implementation = Long.class, minimum = "0", example = "20",
                                  description = "추가 매수 주수. 0은 변경 없음") BigDecimal delta) {}
    record PurchaseScenario(List<PurchaseChange> changes) {}
    record PortfolioRequest(
            @Schema(description = "단일 가정의 종목별 추가 수량. scenarios와 둘 중 하나만 지정")
            List<PurchaseChange> changes,
            @Schema(description = "동일 원본에서 각각 비교할 가정 목록. 최대 10개")
            List<PurchaseScenario> scenarios,
            @Schema(description = "요청에만 적용할 한 업종 상한(%). 생략 시 판정하지 않음", example = "45")
            BigDecimal sectorLimitPct) {}

    private final BalanceService balances;
    private final StockCatalog catalog;

    PortfolioService(BalanceService balances, StockCatalog catalog) {
        this.balances = balances;
        this.catalog = catalog;
    }

    PortfolioResponse current(long userId, long accountId, BigDecimal limit) {
        return read(userId, accountId, limit, List.of());
    }

    PortfolioResponse simulate(long userId, long accountId, PortfolioRequest request) {
        if ((request.changes() == null) == (request.scenarios() == null)) throw invalid();
        var scenarios = request.changes() == null ? request.scenarios() : List.of(new PurchaseScenario(request.changes()));
        if (scenarios.isEmpty() || scenarios.size() > 10) throw invalid();
        for (var scenario : scenarios) {
            if (scenario == null || scenario.changes() == null || scenario.changes().isEmpty()
                    || scenario.changes().size() > 100) throw invalid();
            var seen = new HashSet<String>();
            for (var change : scenario.changes()) {
                if (change == null || !StockSymbol.valid(change.symbol()) || !seen.add(change.symbol())) throw invalid();
                // JSON 소수 수량을 long으로 자동 절삭하지 않는다.
                var n = change.delta();
                if (n == null || n.scale() != 0 || n.signum() < 0 || n.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0)
                    throw invalid();
            }
        }
        return read(userId, accountId, request.sectorLimitPct(), scenarios);
    }

    private PortfolioResponse read(long userId, long accountId, BigDecimal limit, List<PurchaseScenario> scenarios) {
        if (accountId <= 0 || limit != null && (limit.scale() < 0 || limit.scale() > 2
                || limit.signum() < 0 || limit.compareTo(BigDecimal.valueOf(100)) > 0)) throw invalid();
        var snapshot = AccountSnapshot.from(balances.get(userId, accountId));
        var sectors = catalog.findHoldingSectors(snapshot.positions().keySet());
        return new PortfolioCalculator(snapshot, sectors, limit).calculate(scenarios);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
