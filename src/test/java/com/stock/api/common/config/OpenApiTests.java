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
    @Test
    void localDocumentation(@Autowired MockMvc mvc) throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/health'].get.summary").value("서버 상태 확인"))
                .andExpect(jsonPath("$.paths['/api/health'].get.responses['500'].content['application/json'].schema['$ref']")
                        .value("#/components/schemas/ApiError"))
                .andExpect(jsonPath("$.components.schemas.ApiError.properties.code.type").value("string"))
                .andExpect(jsonPath("$.components.schemas.ApiResponseHealthResponse.properties.data['$ref']").value("#/components/schemas/HealthResponse"))
                .andExpect(jsonPath("$.components.schemas.HealthResponse.properties.status.type").value("string"));
        mvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
    }
}
