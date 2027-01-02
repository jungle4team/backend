package com.stock.api.common.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("local")
class OpenApiTests {
    @Test void assetSnapshotsDocumentLocalReads(@Autowired MockMvc mvc) throws Exception {
        String route = "/api/accounts/{accountId}/asset-snapshots";
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk());
        for (String path : java.util.List.of(route, route + "/{tradingDate}")) {
            var responses = "$.paths['" + path + "'].get.responses";
            for (String status : java.util.List.of("200", "400", "401", "403", "404"))
                result.andExpect(jsonPath(responses + "['" + status + "']").exists());
            result.andExpect(jsonPath(responses + "['502']").doesNotExist());
        }
        result.andExpect(jsonPath("$.components.schemas.AssetSnapshotList.properties.snapshots.type").value("array"))
                .andExpect(jsonPath("$.components.schemas.AssetSnapshotDetail.properties.positions.type").value("array"));
    }

    @Test
    void watchlistsUseStockIdsAndRequireCsrfForWrites(@Autowired MockMvc mvc) throws Exception {
        String item = "$.paths['/api/watchlists/{stockId}']";
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/watchlists'].get.responses['401']").exists())
                .andExpect(jsonPath("$.components.schemas.WatchlistItem.properties.stockId").exists())
                .andExpect(jsonPath(item + ".put.responses['204']").exists())
                .andExpect(jsonPath(item + ".put.responses['404']").exists())
                .andExpect(jsonPath(item + ".delete.responses['204']").exists())
                .andExpect(jsonPath(item + ".put.parameters[?(@.name == 'X-CSRF-TOKEN' && @.required)]").isNotEmpty())
                .andExpect(jsonPath(item + ".delete.parameters[?(@.name == 'X-CSRF-TOKEN' && @.required)]").isNotEmpty());
    }

    @Test
    void buyReasonDocumentation(@Autowired MockMvc mvc) throws Exception {
        String base = "$.paths['/api/accounts/{accountId}/";
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(base + "purchases'].get.responses['401']").exists())
                .andExpect(jsonPath(base + "purchases/{orderId}'].get.responses['404']").exists())
                .andExpect(jsonPath(base + "buy-reasons'].post.responses['201'].content").exists())
                .andExpect(jsonPath(base + "buy-reasons'].post.parameters[*].name")
                        .value(org.hamcrest.Matchers.containsInAnyOrder("accountId", "X-CSRF-TOKEN")))
                .andExpect(jsonPath(base + "buy-reasons/{reasonId}'].put.responses['409'].content").exists())
                .andExpect(jsonPath(base + "buy-reasons/{reasonId}'].delete.responses['204']").exists())
                .andExpect(jsonPath(base + "buy-reasons/{reasonId}/versions'].get.parameters[*].name")
                        .value(org.hamcrest.Matchers.containsInAnyOrder("accountId", "reasonId", "beforeVersion")))
                .andExpect(jsonPath("$.components.schemas.VersionPage.properties.nextBeforeVersion").exists());
    }

    @Test
    void accountDocumentation(@Autowired MockMvc mvc) throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/stocks'].get.responses['200'].content").exists())
                .andExpect(jsonPath("$.paths['/api/stocks'].get.responses['400']").exists())
                .andExpect(jsonPath("$.paths['/api/stocks'].get.responses['503']").exists())
                .andExpect(jsonPath("$.components.schemas.Stock.properties.stockType").exists())
                .andExpect(jsonPath("$.components.schemas.Stock.properties.sector").exists())
                .andExpect(jsonPath("$.components.schemas.Stock.properties.etf").exists())
                .andExpect(jsonPath("$.components.schemas.EtfProfile.properties.multiplier.type").value("number"))
                .andExpect(jsonPath("$.components.schemas.EtfProfile.properties.needsReview.type").value("boolean"))
                .andExpect(jsonPath("$.components.schemas.Sector.properties.needsReview").exists())
                .andExpect(jsonPath("$.paths['/api/trading/status'].get.responses['400']").exists())
                .andExpect(jsonPath("$.components.schemas.TradingStatus.properties.instrument").exists())
                .andExpect(jsonPath("$.components.schemas.InstrumentPermission.properties.permitted.type").value("boolean"))
                .andExpect(jsonPath("$.components.schemas.Entry.properties.venue.enum[1]").value("NXT"))
                .andExpect(jsonPath("$.components.schemas.Entry.properties.unfilledAmountKrw.type").value("number"))
                .andExpect(jsonPath("$.components.schemas.Entry.properties.orderRole.enum[1]").value("AMEND_OR_CANCEL"))
                .andExpect(jsonPath("$.components.schemas.OrderCapacityResponse.properties.limitReference").exists())
                .andExpect(jsonPath("$.components.schemas.LimitReference.properties.buyableQuantity.type").value("integer"))
                .andExpect(jsonPath("$.paths['/api/accounts'].post.responses['403'].description")
                        .value(org.hamcrest.Matchers.containsString("KIS_AUTH_FAILED")))
                .andExpect(jsonPath("$.components.schemas.KisCredentials.properties.environment.enum[0]").value("REAL"))
                .andExpect(jsonPath("$.paths['/api/accounts'].post.summary").value("한투 실전계좌 연결"))
                .andExpect(jsonPath("$.paths['/api/accounts'].post.responses['201'].content").exists())
                .andExpect(jsonPath("$.paths['/api/accounts'].post.responses['200'].content").exists())
                .andExpect(jsonPath("$.paths['/api/accounts'].post.responses['403'].content['application/json'].schema['$ref']")
                        .value("#/components/schemas/ApiError"))
                .andExpect(jsonPath("$.paths['/api/accounts'].get.responses['401']").exists())
                .andExpect(jsonPath("$.components.schemas.BalanceResponse.properties.totalAssetsKrw.type").value("number"))
                .andExpect(jsonPath("$.components.schemas.BalanceResponse.properties.netAssetsKrw.type")
                        .value(org.hamcrest.Matchers.containsInAnyOrder("number", "null")))
                .andExpect(jsonPath("$.components.schemas.BalanceResponse.properties.totalPurchaseAmountKrw.type").value("number"))
                .andExpect(jsonPath("$.components.schemas.Holding.properties.purchaseAmountKrw.type").value("number"))
                .andExpect(jsonPath("$.components.schemas.Holding.properties.weightPct.type").value("number"))
                .andExpect(jsonPath("$.components.schemas.BalanceResponse.properties.d2EstimatedDepositKrw.type")
                        .value("number"))
                .andExpect(jsonPath("$.components.schemas.BalanceResponse.properties.d2EstimatedDepositKrw.description")
                        .value(org.hamcrest.Matchers.containsString("D+2 추정 예수금")))
                .andExpect(jsonPath("$.paths['/api/accounts/{accountId}/balance'].get.responses['404']").exists())
                .andExpect(jsonPath("$.paths['/api/accounts/{accountId}/balance'].get.responses['502']").exists())
                .andExpect(jsonPath("$.paths['/api/accounts/{accountId}/balance'].get.responses['503']").exists())
                .andExpect(jsonPath("$.paths['/api/accounts/{accountId}/balance'].get.responses['504']").exists());
    }

    @Test void accountLossLimitDocumentsConflictsAndCoverage(@Autowired MockMvc mvc) throws Exception {
        String path = "$.paths['/api/accounts/{accountId}/loss-limit']";
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(path + ".put.responses['409']").exists())
                .andExpect(jsonPath(path + ".post").doesNotExist())
                .andExpect(jsonPath("$.paths['/api/accounts/{accountId}/loss-limit/history'].get").exists())
                .andExpect(jsonPath("$.components.schemas.LossLimitSettings.properties.scheduled").exists())
                .andExpect(jsonPath("$.components.schemas.LossLimitSummary.properties.missingDates").exists())
                .andExpect(jsonPath("$.components.schemas.PerformanceReport.properties.lossLimits").exists());
        for (String method : java.util.List.of("get", "put"))
            for (String code : java.util.List.of("200", "400", "401", "403", "404"))
                result.andExpect(jsonPath(path + "." + method + ".responses['" + code + "']").exists());
    }

    @Test void performanceReportIsReadOnlyAndStored(@Autowired MockMvc mvc) throws Exception {
        String path = "$.paths['/api/accounts/{accountId}/performance-reports']";
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(path + ".get.responses['403'].description")
                        .value(org.hamcrest.Matchers.containsString("HISTORY_CONSENT_REQUIRED")))
                .andExpect(jsonPath(path + ".post").doesNotExist())
                .andExpect(jsonPath(path + ".get.responses['502']").doesNotExist())
                .andExpect(jsonPath("$.components.schemas.PerformanceReport.properties.bySymbol").exists())
                .andExpect(jsonPath("$.components.schemas.PerformanceReport.properties.accountPerformance").exists())
                .andExpect(jsonPath("$.components.schemas.SymbolContribution.properties.contributionPp").exists());
        for (String status : java.util.List.of("200", "400", "401", "403", "404", "500"))
            result.andExpect(jsonPath(path + ".get.responses['" + status + "']").exists());
    }

    @Test void dailyAssetChangesAreReadOnlyAndStored(@Autowired MockMvc mvc) throws Exception {
        String path = "$.paths['/api/accounts/{accountId}/asset-changes']";
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(path + ".get.responses['403'].description")
                        .value(org.hamcrest.Matchers.containsString("HISTORY_CONSENT_REQUIRED")))
                .andExpect(jsonPath(path + ".post").doesNotExist())
                .andExpect(jsonPath(path + ".get.responses['502']").doesNotExist())
                .andExpect(jsonPath("$.components.schemas.DailyAssetChange.properties.cashFlow").exists());
        for (String status : java.util.List.of("200", "400", "401", "403", "404"))
            result.andExpect(jsonPath(path + ".get.responses['" + status + "']").exists());
    }

    @Test
    void priceAlertSchemaMustNotResolveToVirtualOrder(@Autowired MockMvc mvc) throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.components.schemas.ApiResponseListAlertView.properties.data.items['$ref']")
                        .value("#/components/schemas/AlertView"))
                .andExpect(jsonPath("$.components.schemas.AlertView.properties.rule['$ref']")
                        .value("#/components/schemas/Rule"))
                .andExpect(jsonPath("$.components.schemas.AlertView.properties.terms").doesNotExist());
    }

    @Test
    void readOnlyAccountPaths(@Autowired MockMvc mvc) throws Exception {
        for (String suffix : new String[]{"orders/today", "orders", "trade-profits", "order-capacity"}) {
            String path = "$.paths['/api/accounts/{accountId}/" + suffix + "']";
            var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                    .andExpect(jsonPath(path + ".post").doesNotExist());
            for (int code : new int[]{200, 400, 401, 403, 404, 500, 502, 503, 504}) {
                result.andExpect(jsonPath(path + ".get.responses['" + code + "']").exists());
            }
        }
    }

    @Test
    void holdingScreenDocumentation(@Autowired MockMvc mvc) throws Exception {
        String path = "$.paths['/api/accounts/{accountId}/holdings/screen']";
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(path + ".post").doesNotExist())
                .andExpect(jsonPath(path + ".get.parameters.length()").value(5))
                .andExpect(jsonPath("$.components.schemas.HoldingScreenResponse.properties.nextAfterSymbol").exists())
                .andExpect(jsonPath("$.components.schemas.ScreenedHolding.properties.quoteAsOf").exists())
                .andExpect(jsonPath("$.components.schemas.ScreenedHolding.properties.quoteFetchedAt").exists())
                .andExpect(jsonPath("$.components.schemas.UnavailableHolding.properties.missingFields").exists());
        for (String name : new String[]{"accountId", "marketCapKrw", "dayChangePct", "tradingValueKrw", "afterSymbol"}) {
            result.andExpect(jsonPath(path + ".get.parameters[?(@.name == '" + name + "')]").isNotEmpty());
        }
        for (int code : new int[]{200, 400, 401, 403, 404, 500, 502, 503, 504}) {
            result.andExpect(jsonPath(path + ".get.responses['" + code + "']").exists());
        }
    }

    @Test
    void portfolioDocumentation(@Autowired MockMvc mvc) throws Exception {
        String current = "$.paths['/api/accounts/{accountId}/portfolio'].get";
        String simulation = "$.paths['/api/accounts/{accountId}/portfolio/simulations'].post";
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(simulation + ".parameters[?(@.name == 'X-CSRF-TOKEN' && @.required == true)]").isNotEmpty())
                .andExpect(jsonPath(simulation + ".responses['415']").exists())
                .andExpect(jsonPath("$.components.schemas.PortfolioRequest.properties.scenarios").exists())
                .andExpect(jsonPath("$.components.schemas.PurchaseChange.properties.delta.type").value("integer"))
                .andExpect(jsonPath("$.components.schemas.PortfolioWeights.properties.cashWeightPct").exists())
                .andExpect(jsonPath("$.components.schemas.SectorWeight.properties.exceedsLimit").exists())
                .andExpect(jsonPath("$.components.schemas.PurchaseResult.properties.after").exists());
        for (String path : new String[]{current, simulation}) {
            for (int code : new int[]{200, 400, 401, 403, 404, 500, 502, 503, 504})
                result.andExpect(jsonPath(path + ".responses['" + code + "'].content").exists());
        }
    }

    @Test
    void targetAverageDocumentation(@Autowired MockMvc mvc) throws Exception {
        String path = "$.paths['/api/accounts/{accountId}/target-average']";
        String fields = "$.components.schemas.TargetAverageResponse.properties";
        var result = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath(path + ".post").doesNotExist())
                .andExpect(jsonPath(path + ".get.parameters[?(@.name == 'targetAveragePriceKrw' && @.required == true)]").isNotEmpty())
                .andExpect(jsonPath(path + ".get.parameters[?(@.name == 'assumedPriceKrw' && @.required == false)]").isNotEmpty())
                .andExpect(jsonPath(fields + ".costsIncluded.type").value("boolean"))
                .andExpect(jsonPath(fields + ".requiredQuantity").exists())
                .andExpect(jsonPath(fields + ".requiredAmountKrw").exists())
                .andExpect(jsonPath(fields + ".projectedAveragePriceKrw").exists());
        for (int code : new int[]{200, 400, 401, 403, 404, 500, 502, 503, 504}) {
            result.andExpect(jsonPath(path + ".get.responses['" + code + "'].content").exists());
        }
    }

    @Test
    void localDocumentation(@Autowired MockMvc mvc) throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/health/live'].get.responses['200']").exists())
                .andExpect(jsonPath("$.paths['/api/health/ready'].get.responses['200']").exists())
                .andExpect(jsonPath("$.paths['/api/health/ready'].get.responses['503']").exists())
                .andExpect(jsonPath("$.paths['/api/health'].get.summary").value("서버 상태 확인"))
                .andExpect(jsonPath("$.paths['/api/health'].get.responses['500'].content['application/json'].schema['$ref']")
                        .value("#/components/schemas/ApiError"))
                .andExpect(jsonPath("$.components.schemas.ApiError.properties.code.type").value("string"))
                .andExpect(jsonPath("$.components.schemas.ApiResponseHealthResponse.properties.data['$ref']").value("#/components/schemas/HealthResponse"))
                .andExpect(jsonPath("$.components.schemas.HealthResponse.properties.status.type").value("string"));
        mvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
    }
}
