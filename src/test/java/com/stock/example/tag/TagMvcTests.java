package com.stock.example.tag;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.stock.api.common.exception.ApiExceptionHandler;
import com.stock.example.tag.controller.TagController;
import com.stock.example.tag.service.TagService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(classes = TagMvcTests.ExampleConfig.class, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none"
})
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@Sql(statements = """
        CREATE TEMP TABLE mvc_example_tags (
            id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
            name VARCHAR(30) NOT NULL
        ) ON COMMIT DROP;
        """)
class TagMvcTests {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({TagController.class, TagService.class, ApiExceptionHandler.class})
    static class ExampleConfig {}

    @Autowired MockMvc mvc;
    @Autowired EntityManager entityManager;

    @Test
    void createAndRead() throws Exception {
        mvc.perform(post("/api/tags").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\" 반도체 \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(1))
                .andExpect(jsonPath("$.data.name").value("반도체"));

        entityManager.flush();
        entityManager.clear();
        mvc.perform(get("/api/tags/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("반도체"));
    }

    @Test
    void blankName() throws Exception {
        mvc.perform(post("/api/tags").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void missingTag() throws Exception {
        mvc.perform(get("/api/tags/999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }
}
