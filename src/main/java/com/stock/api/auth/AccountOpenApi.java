package com.stock.api.auth;

import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import io.swagger.v3.oas.models.parameters.PathParameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("local & !prod & !demo")
class AccountOpenApi {
    @Bean
    OpenApiCustomizer accountResponses() {
        return api -> {
            api.getPaths().forEach((name, path) -> {
                if (!name.startsWith("/api/accounts/{accountId}/purchases")
                        && !name.startsWith("/api/accounts/{accountId}/buy-reasons")) return;
                for (var op : path.readOperations()) {
                    protectedOperation(op);
                    if (op.getParameters() == null || op.getParameters().stream()
                            .noneMatch(p -> "accountId".equals(p.getName()))) {
                        op.addParametersItem(new PathParameter().name("accountId").required(true)
                                .schema(new IntegerSchema().format("int64")));
                    }
                    error(op, "400", "입력값, 조회 범위, 버전 또는 식별자 형식 오류");
                    error(op, "404", "본인 활성 계좌, 대상 매수 또는 매수 이유를 찾을 수 없음");
                    if (!name.endsWith("/purchases")) {
                        error(op, "409", "체결 미확정, 중복 작성 또는 최신 버전과 불일치");
                    }
                    if (op != path.getGet()) {
                        op.addParametersItem(new HeaderParameter().name("X-CSRF-TOKEN").required(true)
                                .schema(new StringSchema()));
                        error(op, "403", "CONSENT_REQUIRED 또는 CSRF_INVALID");
                    }
                }
            });
            for (String route : new String[]{"/api/auth/privacy", "/api/auth/consents/{kind}",
                    "/api/accounts/{accountId}/history-consent", "/api/accounts/{accountId}",
                    "/api/accounts/{accountId}/credentials", "/api/auth/me"}) {
                var path = api.getPaths().get(route);
                if (path == null) continue;
                if (route.equals("/api/auth/privacy")) protectedOperation(path.getGet());
                for (Operation operation : new Operation[]{path.getPut(), path.getDelete()}) {
                    if (operation == null) continue;
                    protectedOperation(operation);
                    error(operation, "400", "항목·계좌 형식 오류 또는 삭제 확인 값 누락·불일치");
                    error(operation, "403", "CONSENT_REQUIRED 또는 CSRF_INVALID");
                    if (route.startsWith("/api/accounts/")) error(operation, "404", "본인의 활성 실전계좌를 찾을 수 없음");
                    if (route.endsWith("me") || route.endsWith("{accountId}") || route.endsWith("credentials")) {
                        error(operation, "409", "주문 전송 중입니다. 접수 상태를 확인한 뒤 다시 요청하세요.");
                    }
                }
            }
            var watchlists = api.getPaths().get("/api/watchlists");
            if (watchlists != null && watchlists.getGet() != null) protectedOperation(watchlists.getGet());
            var item = api.getPaths().get("/api/watchlists/{stockId}");
            if (item != null) {
                for (var operation : item.readOperations()) {
                    protectedOperation(operation);
                    error(operation, "400", "종목 ID는 양의 정수여야 함");
                    error(operation, "403", "CONSENT_REQUIRED 또는 CSRF_INVALID");
                }
                if (item.getPut() != null) error(item.getPut(), "404", "활성 종목을 찾을 수 없음");
            }
            for (String suffix : new String[]{"asset-changes", "performance-reports"}) {
                var stored = api.getPaths().get("/api/accounts/{accountId}/" + suffix);
                if (stored == null || stored.getGet() == null) continue;
                protectedOperation(stored.getGet());
                error(stored.getGet(), "403", "CONSENT_REQUIRED 또는 HISTORY_CONSENT_REQUIRED");
                error(stored.getGet(), "400", "잘못된 계좌 ID 형식 또는 날짜 누락·형식 오류·미래·역순·366일 초과");
                error(stored.getGet(), "404", "본인의 활성 실전계좌를 찾을 수 없음");
            }
            for (String suffix : new String[]{"loss-limit", "loss-limit/history"}) {
                var limit = api.getPaths().get("/api/accounts/{accountId}/" + suffix);
                if (limit == null) continue;
                for (var op : limit.readOperations()) {
                    protectedOperation(op);
                    error(op, "400", "잘못된 계좌 ID, 한도 금액 또는 버전");
                    error(op, "404", "본인의 활성 실전계좌를 찾을 수 없음");
                }
                if (limit.getPut() != null) {
                    error(limit.getPut(), "403", "CONSENT_REQUIRED 또는 CSRF_INVALID");
                    error(limit.getPut(), "409", "최종 요청 버전이 달라짐. 다시 조회한 후 변경");
                }
            }
            var trading = api.getPaths().get("/api/trading/status");
            if (trading != null && trading.getGet() != null) {
                protectedOperation(trading.getGet());
                error(trading.getGet(), "400", "종목 코드와 거래소는 올바른 형식으로 함께 지정해야 함");
            }
            var reference = api.getPaths().get("/api/accounts/{accountId}/limit-reference");
            if (reference != null && reference.getGet() != null) {
                protectedOperation(reference.getGet());
                error(reference.getGet(), "400", "계좌, 종목, 매매 방향, 거래소 선택 또는 수량 오류");
                error(reference.getGet(), "404", "본인의 단일 활성 계좌와 일치하지 않음");
            }
            var screen = api.getPaths().get("/api/accounts/{accountId}/holdings/screen");
            if (screen != null && screen.getGet() != null) {
                upstream(screen.getGet());
                error(screen.getGet(), "400", "잘못된 계좌 ID, 조건 누락, 항목·연산자·값·범위 또는 다음 조회 기준 오류");
                error(screen.getGet(), "404", "본인의 활성 실전계좌를 찾을 수 없음");
            }
            var portfolio = api.getPaths().get("/api/accounts/{accountId}/portfolio");
            if (portfolio != null && portfolio.getGet() != null) {
                upstream(portfolio.getGet());
                error(portfolio.getGet(), "400", "잘못된 계좌 ID 또는 업종 상한");
                error(portfolio.getGet(), "404", "본인의 활성 실전계좌를 찾을 수 없음");
            }
            var simulation = api.getPaths().get("/api/accounts/{accountId}/portfolio/simulations");
            if (simulation != null && simulation.getPost() != null) {
                var post = simulation.getPost();
                upstream(post);
                error(post, "400", "잘못된 계좌 ID, 업종 상한, 가정 목록, 종목 코드 또는 추가 주수");
                error(post, "403", "CONSENT_REQUIRED, CSRF_INVALID 또는 KIS_AUTH_FAILED");
                error(post, "404", "본인의 활성 실전계좌를 찾을 수 없음");
                error(post, "415", "지원하지 않는 요청 형식");
            }
            var accounts = api.getPaths().get("/api/accounts");
            var target = api.getPaths().get("/api/accounts/{accountId}/target-average");
            if (target != null && target.getGet() != null) {
                upstream(target.getGet());
                error(target.getGet(), "400", "잘못된 계좌 ID, 종목 코드, 목표 평단 또는 가정 매수가");
                error(target.getGet(), "404", "본인의 활성 실전계좌 또는 보유 종목을 찾을 수 없음");
            }
            if (accounts != null && accounts.getGet() != null) {
                protectedOperation(accounts.getGet());
            }
            if (accounts != null && accounts.getPost() != null) {
                Operation connect = accounts.getPost();
                upstream(connect);
                var ok = connect.getResponses().get("200");
                ok.setDescription("기존 계좌 ID를 유지하고 검증된 인증 정보로 갱신");
                connect.getResponses().addApiResponse("201",
                        new ApiResponse().description("신규 연결").content(ok.getContent()));
                error(connect, "400", "입력 형식 또는 필수 값 오류 (environment는 REAL만 허용)");
                error(connect, "403", "CONSENT_REQUIRED, CSRF_INVALID 또는 KIS_AUTH_FAILED");
            }
            for (String suffix : new String[]{"balance", "orders/today", "orders", "trade-profits", "order-capacity"}) {
                var path = api.getPaths().get("/api/accounts/{accountId}/" + suffix);
                if (path == null || path.getGet() == null) continue;
                Operation get = path.getGet();
                upstream(get);
                if (suffix.equals("orders") || suffix.equals("trade-profits")) {
                    error(get, "403", "CONSENT_REQUIRED, HISTORY_CONSENT_REQUIRED 또는 KIS_AUTH_FAILED");
                }
                error(get, "400", switch (suffix) {
                    case "order-capacity" -> "잘못된 계좌 ID, 종목 코드 또는 지정가";
                    case "orders" -> "잘못된 계좌 ID, 조회 기간, 종목 코드, 매매 방향 또는 주문 상태";
                    case "trade-profits" -> "잘못된 계좌 ID, 조회 기간 또는 종목 코드";
                    default -> "잘못된 계좌 ID 형식";
                });
                error(get, "404", "본인의 활성 실전계좌를 찾을 수 없음");
            }
            for (String suffix : new String[]{"asset-snapshots", "asset-snapshots/{tradingDate}"}) {
                var path = api.getPaths().get("/api/accounts/{accountId}/" + suffix);
                if (path == null || path.getGet() == null) continue;
                Operation get = path.getGet();
                protectedOperation(get);
                boolean list = suffix.equals("asset-snapshots");
                error(get, "400", list ? "잘못된 계좌 ID 형식, 날짜 누락·형식 오류, 미래·역순·366일 초과 기간"
                        : "잘못된 계좌 ID·날짜 형식 또는 미래 거래일");
                error(get, "404", list ? "본인의 활성 실전계좌를 찾을 수 없음"
                        : "본인의 활성 실전계좌 또는 해당 거래일 기록을 찾을 수 없음");
            }
        };
    }

    private void protectedOperation(Operation operation) {
        error(operation, "401", "세션이 없거나 가입 상태가 달라져 재로그인 필요");
        error(operation, "403", "필수 동의 누락(CONSENT_REQUIRED)");
    }

    private void upstream(Operation operation) {
        protectedOperation(operation);
        error(operation, "403", "CONSENT_REQUIRED 또는 KIS_AUTH_FAILED");
        error(operation, "502", "한투 조회 실패 또는 응답 불완전");
        error(operation, "503", "한투 호출 제한 또는 일시 중단");
        error(operation, "504", "한투 응답 시간 초과");
    }

    private void error(Operation operation, String status, String description) {
        var schema = new Schema<>().$ref("#/components/schemas/ApiError");
        var content = new Content().addMediaType("application/json", new MediaType().schema(schema));
        operation.getResponses().addApiResponse(status, new ApiResponse().description(description).content(content));
    }
}
