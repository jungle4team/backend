package com.stock.api.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;

@Configuration(proxyBeanMethods = false)
class LoginSecurity {
    private static final Logger log = LoggerFactory.getLogger(LoginSecurity.class);

    // 기존 MVC 경로는 각 도메인의 세션 검사와 공통 오류 응답을 유지한다.
    @Bean
    @Profile("!google | demo")
    SecurityFilterChain withoutGoogle(HttpSecurity http) throws Exception {
        return http.securityMatcher(request -> false).build();
    }

    @Bean
    @Profile("google & !demo")
    ClientRegistrationRepository googleClients(@Value("${GOOGLE_CLIENT_ID}") String clientId,
            @Value("${GOOGLE_CLIENT_SECRET}") String secret,
            @Value("${GOOGLE_REDIRECT_URI:http://localhost:5173/login/oauth2/code/google}") URI callback,
            Environment environment) {
        boolean local = !environment.matchesProfiles("prod") && "http".equals(callback.getScheme())
                && ("localhost".equals(callback.getHost()) || "127.0.0.1".equals(callback.getHost()));
        if ((!local && !"https".equals(callback.getScheme())) || callback.getHost() == null
                || callback.getUserInfo() != null || callback.getQuery() != null || callback.getFragment() != null
                || !"/login/oauth2/code/google".equals(callback.getRawPath())
                || clientId.isBlank() || secret.isBlank()) {
            throw new IllegalArgumentException("Invalid Google login configuration");
        }
        var google = CommonOAuth2Provider.GOOGLE.getBuilder("google")
                .clientId(clientId).clientSecret(secret).scope("openid").redirectUri(callback.toString())
                .clientSettings(ClientRegistration.ClientSettings.builder().requireProofKey(true).build())
                .build();
        return new InMemoryClientRegistrationRepository(google);
    }

    @Bean
    @Profile("google & !demo")
    SecurityFilterChain googleLogin(HttpSecurity http, ClientRegistrationRepository clients,
            SocialUserService users) throws Exception {
        var oidc = new OidcUserService();
        oidc.setRetrieveUserInfo(request -> false);
        return http.securityMatcher("/oauth2/authorization/google", "/login/oauth2/code/google")
                .requestCache(cache -> cache.disable())
                .securityContext(context -> context.securityContextRepository(new RequestAttributeSecurityContextRepository()))
                .oauth2Login(login -> login.clientRegistrationRepository(clients)
                        .authorizedClientRepository(new HttpSessionOAuth2AuthorizedClientRepository())
                        .userInfoEndpoint(info -> info.oidcUserService(oidc))
                        .successHandler((request, response, auth) -> complete(request, response, auth, users))
                        .failureHandler((request, response, error) -> failed(request, response)))
                .build();
    }

    private void complete(HttpServletRequest request, HttpServletResponse response, Authentication auth,
            SocialUserService users) {
        // OAuth 상태와 토큰은 임시 세션에만 둔다. 서비스 세션에 복사하지 않는다.
        clear(request);
        try {
            if (!(auth.getPrincipal() instanceof OidcUser oidc)) {
                redirect(response, "/#login");
                return;
            }
            var user = users.login(oidc.getIdToken().getSubject());
            if (user.status() == User.Status.WITHDRAWN) {
                redirect(response, "/#login");
                return;
            }
            boolean registered = user.status() == User.Status.ACTIVE;
            request.getSession(true).setAttribute(AccountSession.ATTRIBUTE,
                    new AccountSession(user.getId(), registered));
            redirect(response, registered ? "/#stock" : "/#signup");
        } catch (RuntimeException failure) {
            log.error("Google login could not establish a member session ({})", failure.getClass().getSimpleName());
            failed(request, response);
        }
    }

    private void failed(HttpServletRequest request, HttpServletResponse response) {
        // 잘못된 콜백 GET으로 기존 회원의 로그아웃을 유발하지 않는다.
        var session = request.getSession(false);
        if (session == null || session.getAttribute(AccountSession.ATTRIBUTE) == null) clear(request);
        redirect(response, "/#login");
    }

    private void clear(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        var session = request.getSession(false);
        if (session != null) session.invalidate();
    }

    private void redirect(HttpServletResponse response, String destination) {
        response.setHeader("Cache-Control", "no-store");
        response.setStatus(HttpServletResponse.SC_FOUND);
        response.setHeader("Location", destination);
    }
}
