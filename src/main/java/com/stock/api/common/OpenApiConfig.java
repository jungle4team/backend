package com.stock.api.common;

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
                .description("Spring MVC REST API · Swagger UI에서는 조회 요청만 실행할 수 있습니다."));
    }
}
