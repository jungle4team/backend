package com.stock.api.order.web;

import com.stock.api.common.ApiExceptionHandler;
import com.stock.api.order.application.OrderDraft;
import com.stock.api.order.application.OrderJournal.Entry;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.port.OrderGateway.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class VirtualOrderControllerTest {
    @Test void routesOnlyReviewedTermsAndKeepsInternalIdsPrivate() throws Exception {
        var service = mock(VirtualOrderService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new VirtualOrderController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        var terms = new OrderDraft.Terms(UUID.randomUUID(), "005930", Side.BUY, 100, 2);
        var draft = OrderDraft.create(10, new VirtualAccount(UUID.randomUUID()), terms, DAY, OPEN);
        var json = new ObjectMapper().writeValueAsString(terms);
        var entry = new Entry(draft, State.DRAFT, null, false);
        when(service.draft(terms)).thenReturn(entry);
        when(service.submit(draft.id(), terms, true)).thenReturn(new Entry(draft, State.UNKNOWN, null, false));
        var root = "/api/virtual-orders";
        var path = root + "/" + draft.id();
        mvc.perform(post(root + "/drafts").contentType("application/json").content(json))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("DRAFT"))
                .andExpect(jsonPath("$.data.userId").doesNotExist()).andExpect(jsonPath("$.data.account").doesNotExist());
        mvc.perform(post(path + "/submit").contentType("application/json")
                .content("{\"terms\":" + json + ",\"confirmed\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("UNKNOWN"));
        when(service.find(draft.id())).thenThrow(new SecurityException());
        mvc.perform(get(path)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
        when(service.cancel(draft.id())).thenThrow(new IllegalStateException());
        mvc.perform(post(path + "/cancel")).andExpect(status().isConflict());
        mvc.perform(post(root + "/drafts").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
    }
}
