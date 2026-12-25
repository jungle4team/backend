package com.stock.api.common.exception;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

class ApiExceptionHandlerTests {
    @RestController
    static class SampleController {
        @GetMapping("/item")
        void item(@RequestParam("id") long id) {
            if (id == 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "private-detail");
            throw new IllegalStateException("private-detail");
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SampleController())
            .setControllerAdvice(new ApiExceptionHandler()).build();

    @Test
    void invalidInput() throws Exception {
        mvc.perform(get("/item?id=private-detail"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(content().string(not(containsString("private-detail"))));
    }

    @Test
    void retainsMethodHeader() throws Exception {
        mvc.perform(post("/item")).andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", containsString("GET")))
                .andExpect(jsonPath("$.status").value(405));
    }

    @Test
    void hidesDetails() throws Exception {
        mvc.perform(get("/item?id=1")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(content().string(not(containsString("private-detail"))));
        mvc.perform(get("/item?id=2")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(content().string(not(containsString("private-detail"))));
    }
}
