package com.stock.api.auth;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.util.UriComponentsBuilder;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "GOOGLE_CLIENT_ID=test-client", "GOOGLE_CLIENT_SECRET=test-secret",
        "GOOGLE_REDIRECT_URI=http://localhost:5173/login/oauth2/code/google"})
@ActiveProfiles("google")
class GoogleRedirectTests {
    @Test void browserStartsWithLocalCookieAndFixedFrontendCallback(@Value("${local.server.port}") int port)
            throws Exception {
        try (var http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/oauth2/authorization/google"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.discarding());
            assertEquals(302, response.statusCode());
            var target = URI.create(response.headers().firstValue("location").orElseThrow());
            assertEquals("https", target.getScheme());
            assertEquals("accounts.google.com", target.getHost());
            var params = UriComponentsBuilder.fromUri(target).build().getQueryParams();
            assertEquals("http://localhost:5173/login/oauth2/code/google",
                    URLDecoder.decode(params.getFirst("redirect_uri"), StandardCharsets.UTF_8));
            assertEquals("test-client", params.getFirst("client_id"));
            assertFalse(target.toString().contains("test-secret"));
            var cookie = response.headers().firstValue("set-cookie").orElseThrow().toLowerCase(Locale.ROOT);
            assertTrue(cookie.startsWith("jsessionid="));
            assertTrue(cookie.contains("httponly"));
            assertTrue(cookie.contains("samesite=lax"));
        }
    }
}
