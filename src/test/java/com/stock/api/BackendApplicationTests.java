package com.stock.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** PostgreSQL이 떠 있어야 한다 */
@SpringBootTest
@AutoConfigureMockMvc
class BackendApplicationTests {

    @Autowired
    MockMvc mvc;

    @Test
    void 빈_입력값을_거부한다(@Autowired Validator validator) {
        record Input(@NotBlank String value) {}
        assertEquals(1, validator.validate(new Input(" ")).size());
    }

    @Test
    void 서버가_뜨고_상태_확인이_된다() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk());
        mvc.perform(get("/api/health/live")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ok"));
        mvc.perform(get("/api/health/ready")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("READY"));
    }
}
