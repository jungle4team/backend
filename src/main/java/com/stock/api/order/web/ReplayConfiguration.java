package com.stock.api.order.web;

import com.stock.api.alert.AlertAccess;
import com.stock.api.alert.AlertRooms;
import com.stock.api.kis.ReplayMarketProvider;
import com.stock.api.order.mock.MockOrderClient;
import jakarta.servlet.http.*;
import java.io.IOException;
import javax.sql.DataSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.*;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

@Configuration(proxyBeanMethods = false)
@Profile(ReplayConfiguration.PROFILE)
class ReplayConfiguration implements WebMvcConfigurer {
    static final String PROFILE = "demo & mock-orders & !prod";

    @Bean
    @DependsOnDatabaseInitialization // The constructor restores alerts from the replay schema.
    ReplayRoom replayRoom(@Value("${demo.tape}") String tape,
                          @Value("${demo.warmup-seconds:900}") long seconds, AlertRooms alerts, DataSource database) throws IOException {
        return new ReplayRoom(Path.of(tape), Duration.ofSeconds(seconds), alerts, database);
    }

    @Bean(destroyMethod = "")
    ReplayMarketProvider demoFeed(ReplayRoom room) { return room.feed; }

    @Bean(destroyMethod = "")
    MockOrderClient demoClient(ReplayRoom room) { return room.client; }

    @Bean
    AlertAccess replayAccess(ReplayRoom room) { return () -> room.requireOwner().userId(); }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new ReplayGuard()).addPathPatterns(
                "/api/virtual-orders/**", "/api/demo/**", "/api/price-alerts/**", "/api/notifications/**");
    }

    static final class ReplayGuard implements HandlerInterceptor {
        private static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS");

        @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object target) {
            response.setHeader("Cache-Control", "no-store");
            if (!"127.0.0.1".equals(request.getRemoteAddr()) ||
                    !("127.0.0.1".equals(request.getServerName()) || "localhost".equals(request.getServerName()))
                    || (!SAFE.contains(request.getMethod()) && !"1".equals(request.getHeader("X-Demo-Request")))) {
                response.setStatus(403);
                return false;
            }
            return true;
        }
    }
}
