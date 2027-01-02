package com.stock.api.auth;

import com.stock.api.kis.MockKisConfig;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

import static org.junit.jupiter.api.Assertions.*;

@DirtiesContext
@ActiveProfiles({"prod", "google"})
@Import({MockKisConfig.class, ProductionForwardedHeadersTest.Probe.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "MARKET_EXECUTIONS_ENABLED=false", "orders.live.recovery-initial-delay=3600000"})
class ProductionForwardedHeadersTest {
    // Exercise the embedded Tomcat valve, which MockMvc bypasses.
    @TestConfiguration(proxyBeanMethods = false)
    @RestController
    static class Probe {
        @GetMapping("/test/proxy")
        String requestInfo(HttpServletRequest request) {
            return request.getScheme() + " " + request.isSecure() + " "
                    + request.getServerName() + " " + request.getServerPort();
        }
    }

    private static HttpResponse<String> get(int port, String path, boolean forwarded) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5));
        if (forwarded) {
            request.header("X-Forwarded-For", "192.0.2.1")
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-Port", "443")
                    .header("X-Forwarded-Host", "untrusted.example");
        }
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test void defaultAlbRangesIgnoreHeadersFromDirectClients(@LocalServerPort int port) throws Exception {
        assertEquals("http false 127.0.0.1 " + port, get(port, "/test/proxy", true).body());
    }

    @Nested
    @TestPropertySource(properties = "ALB_PROXY_CIDRS=127.0.0.1/32")
    class TrustedProxy {
        @Test void recognizesTlsTerminationOnlyWithForwardedHeaders(@LocalServerPort int port) throws Exception {
            assertEquals("https true 127.0.0.1 443", get(port, "/test/proxy", true).body());
            assertEquals("http false 127.0.0.1 " + port, get(port, "/test/proxy", false).body());
        }

        @Test void googleLoginKeepsFixedHttpsCallbackAndSecureSession(@LocalServerPort int port) throws Exception {
            var response = get(port, "/oauth2/authorization/google", true);
            assertEquals(302, response.statusCode());
            var location = URI.create(response.headers().firstValue("location").orElseThrow());
            assertEquals("https", location.getScheme());
            assertEquals("accounts.google.com", location.getHost());
            var query = UriComponentsBuilder.fromUri(location).build().getQueryParams();
            assertEquals("https://example.test/login/oauth2/code/google",
                    URLDecoder.decode(query.getFirst("redirect_uri"), StandardCharsets.UTF_8));
            var cookie = response.headers().firstValue("set-cookie").orElseThrow().toLowerCase(Locale.ROOT);
            assertTrue(cookie.contains("; secure"));
            assertTrue(cookie.contains("; httponly"));
        }
    }
}
