package org.orchard.trellis.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Where the gateway is reached: by cultivators over SSH, used to build every grove's connection
 * string, and by the acorn daemon in a grove at {@code acornUrl}, which is one address for the
 * whole system. It must be a {@code wss://} URL; blank means {@link #DEFAULT_ACORN_URL}, the
 * container engine's host alias. It is rewritten into a grove on every start.
 */
@ConfigurationProperties("orchard.gateway")
public record GatewayAddress(String sshHost, int sshPort, String acornUrl) {

    /** The engine's host alias, on the gateway's acorn listener port. */
    public static final String DEFAULT_ACORN_URL = "wss://host.docker.internal:8443/acorn/v1/connect";

    public GatewayAddress {
        if (acornUrl == null || acornUrl.isBlank()) {
            acornUrl = DEFAULT_ACORN_URL;
        }
        // acorn dials nothing but wss, and would exit at start on anything else.
        if (!isWssUrl(acornUrl)) {
            throw new IllegalArgumentException("orchard.gateway.acorn-url must be a wss:// URL with a host: " + acornUrl);
        }
    }

    private static boolean isWssUrl(String url) {
        try {
            URI uri = new URI(url);
            return "wss".equalsIgnoreCase(uri.getScheme()) && uri.getRawAuthority() != null;
        } catch (URISyntaxException e) {
            return false;
        }
    }
}
