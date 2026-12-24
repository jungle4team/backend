package com.stock.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.*;

import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.crypto.password.PasswordEncoder;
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
    void 비밀번호를_해시하고_검증한다(@Autowired PasswordEncoder encoder) {
        String hash = encoder.encode("sample-password");
        assertNotEquals("sample-password", hash);
        assertTrue(encoder.matches("sample-password", hash));
        assertFalse(encoder.matches("wrong-password", hash));
    }

    @Test
    void 빈_입력값을_거부한다(@Autowired Validator validator) {
        record Input(@NotBlank String value) {}
        assertEquals(1, validator.validate(new Input(" ")).size());
    }

    @Test
    void 서버가_뜨고_상태_확인이_된다() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk());
    }
}
