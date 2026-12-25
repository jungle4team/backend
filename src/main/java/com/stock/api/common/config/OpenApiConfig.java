package com.stock.api.common.config;

import com.stock.api.common.response.ApiError;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import org.springdoc.core.customizers.OpenApiCustomizer;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("local & !prod")
class OpenApiConfig {
    @Bean
    OpenAPI stockApi() {
        return new OpenAPI().info(new Info()
                .title("주식 투자 보조 플랫폼 API")
                .version("v1")
                .description("성공 본문은 data에 담고, 204는 본문이 없습니다. 오류는 ApiError를 참고하세요. 조회 요청만 실행할 수 있습니다."));
    }

    @Bean
    OpenApiCustomizer commonServerError() {
        return api -> {
            ModelConverters.getInstance().read(ApiError.class).forEach(api.getComponents()::addSchemas);
            api.getPaths().values().forEach(path -> path.readOperations().forEach(operation -> {
                var schema = new Schema<>().$ref("#/components/schemas/ApiError");
                var content = new Content().addMediaType("application/json", new MediaType().schema(schema));
                operation.getResponses().putIfAbsent("500", new io.swagger.v3.oas.models.responses.ApiResponse()
                        .description("서버 오류").content(content));
            }));
        };
    }
}
