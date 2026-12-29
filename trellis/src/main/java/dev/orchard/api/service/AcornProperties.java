package dev.orchard.api.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code orchard.acorn.*}: whether trellis installs and starts the acorn daemon in container
 * groves at all (default false — a gateway-less setup never runs it), the CA file delivered
 * into the grove for the gateway's TLS (blank: acorn falls back to its embedded roots), and
 * how trellis authenticates to fence as its own client to issue and revoke per-grove secrets.
 */
@ConfigurationProperties("orchard.acorn")
public class AcornProperties {

    private boolean enabled;
    private String caFile = "";
    private final Fence fence = new Fence();

    public static class Fence {
        private String baseUrl = "http://localhost:7779";
        private String clientId = "orchard-trellis";
        private String clientSecret = "";

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getCaFile() { return caFile; }
    public void setCaFile(String caFile) { this.caFile = caFile; }
    public Fence getFence() { return fence; }
}
