package com.stock.api.common.response;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stock.api.common.controller.HealthController;
import com.stock.api.common.exception.ApiExceptionHandler;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class ApiResponseTests {
    @RestController
    static class Examples {
        @GetMapping("/items")
        ApiResponse<List<String>> items() {
            return new ApiResponse<>(List.of());
        }

        @GetMapping("/empty")
        ResponseEntity<Void> empty() {
            return ResponseEntity.noContent().build();
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new HealthController(), new Examples())
            .setControllerAdvice(new ApiExceptionHandler()).build();

    @Test
    void responseShapes() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ok"))
                .andExpect(jsonPath("$.status").doesNotExist());
        mvc.perform(get("/items")).andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(get("/empty")).andExpect(status().isNoContent())
                .andExpect(content().string(""));
        assertThrows(NullPointerException.class, () -> new ApiResponse<>(null));
    }
}
