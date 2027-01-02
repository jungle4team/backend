package com.stock.api.common.controller;

import com.stock.api.common.config.ServiceTraffic;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ReadinessControllerTest {
    private final ApplicationAvailability availability = mock(ApplicationAvailability.class);
    private final DataSource database = mock(DataSource.class);

    private ServiceTraffic traffic(String... profiles) {
        var env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        return new ServiceTraffic(availability, env);
    }

    @Test void databaseFailureOnlyAffectsReadinessAndCanRecover() throws Exception {
        var probe = new ReadinessController(traffic("prod", "google"), Optional.of(database));
        var mvc = MockMvcBuilders.standaloneSetup(new HealthController(), probe).build();
        var connection = mock(Connection.class);
        when(database.getConnection()).thenThrow(new SQLException("private")).thenReturn(connection);
        when(connection.isValid(2)).thenReturn(false, true);
        for (String path : new String[]{"/api/health", "/api/health/live"}) {
            mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ok"));
        }
        verifyNoInteractions(database);
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/health/ready")).andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(content().string("{\"data\":{\"status\":\"NOT_READY\"}}"));
        }
        mvc.perform(get("/api/health/ready")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("READY"));
        verify(connection, times(2)).close();
    }

    @Test void shutdownDuringDatabaseCheckCannotReturnReady() throws Exception {
        var traffic = traffic("prod", "google");
        var probe = new ReadinessController(traffic, Optional.of(database));
        when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);
        assertEquals(503, probe.ready().getStatusCode().value());
        verifyNoInteractions(database);
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        var connection = mock(Connection.class);
        when(database.getConnection()).thenReturn(connection);
        when(connection.isValid(2)).thenAnswer(call -> {
            traffic.stopAccepting();
            return true;
        });
        assertEquals(503, probe.ready().getStatusCode().value());
        assertEquals(503, probe.ready().getStatusCode().value());
        verify(database).getConnection();
        verify(connection).close();
    }

    @Test void poolWaitIsBoundedAndConnectionIsClosedEvenAfterTimeout() throws Exception {
        var probe = new ReadinessController(traffic("prod", "google"), Optional.of(database));
        var release = new CountDownLatch(1);
        var connection = mock(Connection.class);
        when(connection.isValid(2)).thenReturn(true);
        when(database.getConnection()).thenAnswer(call -> {
            release.await(8, TimeUnit.SECONDS);
            return connection;
        });
        try {
            assertEquals(503, probe.ready().getStatusCode().value());
        } finally {
            release.countDown();
        }
        verify(connection, timeout(2000)).close();
    }

    @Test void onlyQuoteDemoCanOmitDatabase() {
        assertEquals(200, new ReadinessController(traffic("demo"), Optional.empty()).ready().getStatusCode().value());
        assertEquals(503, new ReadinessController(traffic("demo", "mock-orders"), Optional.empty()).ready().getStatusCode().value());
        assertEquals(503, new ReadinessController(traffic("prod", "google"), Optional.empty()).ready().getStatusCode().value());
        assertFalse(traffic("prod").accepting());
        assertFalse(traffic("prod", "google", "local").accepting());
        assertFalse(traffic("prod", "demo").accepting());
        assertFalse(traffic("prod", "local").accepting());
    }
}
