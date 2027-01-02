package com.stock.api.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@Profile("google & !demo")
final class SignupTerms {
    private final String version;

    SignupTerms(@Value("${auth.terms-version}") String version, Environment environment) {
        if (!version.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,31}")
                || (environment.matchesProfiles("prod") && version.equalsIgnoreCase("local-v1"))) {
            throw new IllegalArgumentException("Configure TERMS_VERSION with a valid terms identifier for this environment");
        }
        this.version = version;
    }

    String version() {
        return version;
    }
}
