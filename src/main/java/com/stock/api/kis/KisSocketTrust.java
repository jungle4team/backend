package com.stock.api.kis;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Private roots are scoped to the configured WSS upstream. Never modify JVM/REST trust. */
final class KisSocketTrust {
    private KisSocketTrust() {}

    static HttpClient client(String file) {
        Path path = Path.of(file);
        if (!path.isAbsolute()) throw new IllegalArgumentException("Expected absolute KIS WSS CA path");
        try (var input = Files.newInputStream(path)) {
            var certificates = CertificateFactory.getInstance("X.509").generateCertificates(input);
            var roots = KeyStore.getInstance("PKCS12");
            roots.load(null,null);
            for (var certificate : certificates) {
                var x509 = (X509Certificate)certificate;
                x509.checkValidity();
                if (x509.getBasicConstraints()<0) throw new GeneralSecurityException("Not a CA");
                roots.setCertificateEntry("ca-" + roots.size(),x509);
            }
            if (roots.size()==0) throw new GeneralSecurityException("Empty CA bundle");
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(roots);
            var tls = SSLContext.getInstance("TLS");
            tls.init(null,trust.getTrustManagers(),null);
            return HttpClient.newBuilder().sslContext(tls).version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
        } catch (IOException | GeneralSecurityException invalid) {
            throw new IllegalStateException("Invalid KIS WSS CA bundle");
        }
    }
}
