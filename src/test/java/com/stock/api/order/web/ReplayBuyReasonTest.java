package com.stock.api.order.web;

import com.stock.api.analysis.BuyReasonService;
import com.stock.api.analysis.ReplayBuyReasonController;
import com.stock.api.common.exception.ApiExceptionHandler;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.port.OrderGateway.VirtualAccount;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("local")
@Transactional
class ReplayBuyReasonTest {
    private final String schema = "reason_replay_" + UUID.randomUUID().toString().replace("-", "");
    @Autowired JdbcTemplate db;
    @Autowired BuyReasonService reasons;
    @Autowired ObjectMapper json;

    @BeforeTransaction void migrate() {
        var config = Flyway.configure().dataSource(db.getDataSource()).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/replay");
        config.target("2").load().migrate();
        var upgrade = config.target("3").load();
        assertEquals(1, upgrade.migrate().migrationsExecuted);
        upgrade.validate();
        assertEquals(0, upgrade.migrate().migrationsExecuted);
    }

    @AfterTransaction void cleanup() {
        db.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test void isolatedReplayRequiresCurrentRoomAndDemoHeaderForAllWrites() throws Exception {
        db.execute("SET LOCAL search_path TO " + schema);
        var account = new VirtualAccount(UUID.randomUUID());
        var room = mock(VirtualOrderService.Access.class);
        when(room.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, account));
        var mvc = MockMvcBuilders.standaloneSetup(new ReplayBuyReasonController(reasons, room))
                .setControllerAdvice(new ApiExceptionHandler())
                .addInterceptors(new ReplayConfiguration.ReplayGuard()).build();
        var order = db.queryForObject("""
                INSERT INTO virtual_orders(id,user_id,account_id,client_order_id,symbol,trading_day,side,
                    limit_price,quantity,expires_at,state,received_at)
                VALUES (gen_random_uuid(),1,?,gen_random_uuid(),'005930','2026-12-28','BUY',
                    70000,5,now(),'CANCELED','2026-12-28T00:00:00Z') RETURNING id
                """, UUID.class, account.id());
        db.update("""
                INSERT INTO virtual_executions(order_id,execution_id,sequence_no,price,quantity,traded_at)
                VALUES (?,'fill-1',0,70000,1,'2026-12-28T00:15:00Z'),
                       (?,'fill-2',1,70000,2,'2026-12-28T00:16:00Z')
                """, order, order);
        String base = "/api/virtual-orders";
        String path = base + "/buy-reasons";
        String body = """
                {"orderId":"%s","tags":["배당"]}
                """.formatted(order);
        mvc.perform(post(path).contentType("application/json").content(body))
                .andExpect(status().isForbidden()).andExpect(content().string(""));
        var response = mvc.perform(post(path).header("X-Demo-Request","1").contentType("application/json")
                .content(body)).andExpect(status().isCreated()).andReturn().getResponse();
        var id = json.readTree(response.getContentAsByteArray()).at("/data/reasonId").asString();
        String url = path + "/" + id;
        mvc.perform(get(base + "/purchases").param("symbol","005930")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].reasonId").value(id));
        mvc.perform(get(base + "/purchases/" + order)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.boughtAt").value("2026-12-28T00:15:00Z"));
        mvc.perform(put(url)).andExpect(status().isForbidden());
        mvc.perform(delete(url).param("expectedVersion","1")).andExpect(status().isForbidden());
        mvc.perform(put(url).header("X-Demo-Request","1").contentType("application/json")
                .content("{\"expectedVersion\":1,\"text\":\"변경\"}")).andExpect(status().isOk());
        mvc.perform(get(url + "/versions")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(2));
        when(room.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, new VirtualAccount(UUID.randomUUID())));
        mvc.perform(get(url + "/versions")).andExpect(status().isNotFound());
        mvc.perform(get(base + "/purchases/" + order)).andExpect(status().isNotFound());
        when(room.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, account));
        mvc.perform(delete(url).param("expectedVersion","2").header("X-Demo-Request","1"))
                .andExpect(status().isNoContent());
        assertEquals(0, db.queryForObject("SELECT count(*) FROM trade_reason_versions", Integer.class));
        assertEquals(2, db.queryForObject("SELECT count(*) FROM virtual_executions", Integer.class));
    }
}
