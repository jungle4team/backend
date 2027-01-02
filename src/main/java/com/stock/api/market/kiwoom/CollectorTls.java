package com.stock.api.market.kiwoom;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import org.apache.catalina.connector.*;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;

/** Separate direct-TLS listener for the private relay, independent of public ALB forwarding. */
final class CollectorTls implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private final Connector connector;
    private final String path;

    CollectorTls(String address,int port,String file,String password) throws IOException {
        this(address, port, file, password, CollectorSocket.PATH);
    }

    CollectorTls(String address, int port, String file, String password, String path) throws IOException {
        this.path = path;
        if (address.isBlank() || port < 0 || port > 65535 || !Path.of(file).isAbsolute() || password.isBlank())
            throw new IllegalArgumentException("Invalid collector TLS configuration");
        var protocol = new Http11NioProtocol();
        protocol.setAddress(InetAddress.getByName(address));
        protocol.setSSLEnabled(true);
        protocol.setMaxConnections(32);
        protocol.setConnectionTimeout(10000);
        connector = new Connector(protocol);
        connector.setPort(port);
        connector.setScheme("https");
        connector.setSecure(true);
        var host = new SSLHostConfig();
        host.setProtocols("TLSv1.2,+TLSv1.3");
        var certificate = new SSLHostConfigCertificate(host, SSLHostConfigCertificate.Type.UNDEFINED);
        certificate.setCertificateKeystoreType("PKCS12");
        certificate.setCertificateKeystoreFile(file);
        certificate.setCertificateKeystorePassword(password);
        host.addCertificate(certificate);
        connector.addSslHostConfig(host);
    }

    @Override public void customize(TomcatServletWebServerFactory factory) {
        factory.addAdditionalConnectors(connector);
        factory.addEngineValves(new ValveBase(true) {
            @Override public void invoke(Request request, Response response) throws IOException, ServletException {
                boolean internal = request.getConnector() == connector;
                if (internal != path.equals(request.getRequestURI())
                        || internal != path.equals(request.getDecodedRequestURI())) {
                    response.setStatus(404);
                    return;
                }
                getNext().invoke(request,response);
            }
        });
    }
}
