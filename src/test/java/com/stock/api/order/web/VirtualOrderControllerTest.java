package com.stock.api.order.web;

import com.stock.api.common.exception.ApiExceptionHandler;
import com.stock.api.order.application.OrderDraft;
import com.stock.api.order.application.OrderJournal;
import com.stock.api.order.application.OrderJournal.Entry;
import com.stock.api.order.application.VirtualOrderService;
import com.stock.api.order.port.OrderGateway.*;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;
import static com.stock.api.market.stream.MarketFixture.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class VirtualOrderControllerTest {
    @ParameterizedTest
    @ValueSource(strings = {"mock-orders", "local,mock-orders", "demo", "prod,demo,mock-orders", "demo,mock-orders"})
    void virtualOrdersRequireTheRecordedDemo(String profiles) {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles(profiles.split(","));
            context.registerBean(VirtualOrderService.class, () -> mock(VirtualOrderService.class));
            context.register(VirtualOrderController.class);
            context.refresh();
            org.junit.jupiter.api.Assertions.assertEquals(profiles.equals("demo,mock-orders"),
                    !context.getBeansOfType(VirtualOrderController.class).isEmpty());
        }
    }

    @Test void voicePortExposesOnlyDraftCreationAndEventHistoryIsScoped() throws Exception {
        var service = mock(VirtualOrderService.class);
        var voice = new VirtualOrderConfiguration().virtualVoiceDrafts(service);
        var terms = new OrderDraft.Terms(UUID.randomUUID(), "005930", Side.BUY, 100, 2);
        var draft = OrderDraft.create(1, new VirtualAccount(UUID.randomUUID()), terms, DAY, OPEN);
        when(service.draft(terms)).thenReturn(new Entry(draft, State.DRAFT, null, false));
        org.junit.jupiter.api.Assertions.assertEquals(State.DRAFT, voice.draft(terms).state());
        verify(service).draft(terms);
        verifyNoMoreInteractions(service);
        var mvc = MockMvcBuilders.standaloneSetup(new VirtualOrderController(service)).build();
        var id = UUID.randomUUID();
        when(service.events(id)).thenReturn(List.of(new OrderJournal.StatusEvent(1, State.REJECTED,
                OPEN, Rejection.MARKET_CLOSED))).thenThrow(new SecurityException());
        var path = "/api/virtual-orders/" + id + "/events";
        mvc.perform(get(path)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].state").value("REJECTED"))
                .andExpect(jsonPath("$.data[0].rejection").value("MARKET_CLOSED"))
                .andExpect(jsonPath("$.data[0].sequence").value(1))
                .andExpect(jsonPath("$.data[0].account").doesNotExist());
        mvc.perform(get(path)).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"0001a0", "0001A", "0001A00", "0001#0", "0001 0"})
    void invalidReviewedTermsAreAuditedAfterOwnershipCheckWithoutDispatch(String symbol) throws Exception {
        var access = mock(VirtualOrderService.Access.class);
        var account = new VirtualAccount(UUID.randomUUID());
        when(access.requireOwner()).thenReturn(new VirtualOrderService.Owner(1, account));
        var journal = mock(OrderJournal.class);
        var terms = new OrderDraft.Terms(UUID.randomUUID(), "005930", Side.BUY, 100, 2);
        var draft = OrderDraft.create(1, account, terms, DAY, OPEN);
        when(journal.get(draft.id())).thenReturn(new Entry(draft, State.DRAFT, null, false));
        var clock = Clock.fixed(OPEN, KST);
        var gateway = mock(com.stock.api.order.port.OrderGateway.class);
        var service = new VirtualOrderService(access, clock, clock, journal, gateway,
                a -> { throw new AssertionError("unexpected balance read"); });
        var mvc = MockMvcBuilders.standaloneSetup(new VirtualOrderController(service)).build();
        var invalid = symbol == null ? null : new OrderDraft.Terms(terms.clientOrderId(), symbol, Side.BUY, 100, 2);
        var mapper = new ObjectMapper();
        if (invalid != null) {
            mvc.perform(post("/api/virtual-orders/drafts").contentType("application/json")
                    .content(mapper.writeValueAsString(invalid))).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/virtual-orders/" + draft.id() + "/submit").contentType("application/json")
                .content(mapper.writeValueAsString(new VirtualOrderController.Approval(invalid, true))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ORDER"));
        verify(journal).checkFailed(draft.id(), OrderJournal.CheckFailure.INVALID_TERMS);
        verify(journal, never()).claim(any(), any());
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest
    @ValueSource(strings = {"005930", "0001A0"})
    void routesOnlyReviewedTermsAndKeepsInternalIdsPrivate(String symbol) throws Exception {
        var service = mock(VirtualOrderService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new VirtualOrderController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        var terms = new OrderDraft.Terms(UUID.randomUUID(), symbol, Side.BUY, 100, 2);
        var draft = new OrderDraft(UUID.randomUUID(), 10, terms.forAccount(new VirtualAccount(UUID.randomUUID()), DAY),
                OPEN.plusSeconds(300), new BigDecimal("33.33"));
        var json = new ObjectMapper().writeValueAsString(terms);
        var entry = new Entry(draft, State.DRAFT, null, false);
        when(service.draft(terms)).thenReturn(entry);
        when(service.submit(draft.id(), terms, true)).thenReturn(new Entry(draft, State.UNKNOWN, null, false));
        var root = "/api/virtual-orders";
        var path = root + "/" + draft.id();
        mvc.perform(post(root + "/drafts").contentType("application/json").content(json))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("DRAFT"))
                .andExpect(jsonPath("$.data.expectedAmount").value(200))
                .andExpect(jsonPath("$.data.projectedWeightPercent").value(33.33))
                .andExpect(jsonPath("$.data.userId").doesNotExist()).andExpect(jsonPath("$.data.account").doesNotExist());
        mvc.perform(post(path + "/submit").contentType("application/json")
                .content("{\"terms\":" + json + ",\"confirmed\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.expectedAmount").value(200))
                .andExpect(jsonPath("$.data.projectedWeightPercent").value(33.33));
        when(service.find(draft.id())).thenThrow(new SecurityException());
        mvc.perform(get(path)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
        when(service.cancel(draft.id())).thenThrow(new IllegalStateException());
        mvc.perform(post(path + "/cancel")).andExpect(status().isConflict());
        mvc.perform(post(root + "/drafts").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
    }
}
