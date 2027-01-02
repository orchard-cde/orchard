package org.orchard.api.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code orchard.acorn.*}: whether trellis installs and starts the acorn daemon in container
 * groves at all (default true; turn it off where no gateway runs), where its binaries come from
 * (see {@link AcornBinaries}), the CA file delivered
 * into the grove for the gateway's TLS (blank: acorn falls back to its embedded roots), and
 * how trellis authenticates to fence as its own client to issue and revoke per-grove secrets.
 */
@ConfigurationProperties("orchard.acorn")
public class AcornProperties {

    static final String DEFAULT_DOWNLOAD_BASE_URL = "https://github.com/orchard-cde/orchard/releases/download";

    private boolean enabled = true;
    private String binaryDir = "";
    private String downloadBaseUrl = DEFAULT_DOWNLOAD_BASE_URL;
    private String caFile = "";
    private final Fence fence = new Fence();

    public static class Fence {
        private String baseUrl = "http://localhost:7779";
        private String clientId = "orchard-trellis";
        private String clientSecret = "";
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration readTimeout = Duration.ofSeconds(10);

        public Duration getConnectTimeout() { return connectTimeout; }
        public void setConnectTimeout(Duration connectTimeout) { this.connectTimeout = connectTimeout; }
        public Duration getReadTimeout() { return readTimeout; }
        public void setReadTimeout(Duration readTimeout) { this.readTimeout = readTimeout; }

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getBinaryDir() { return binaryDir; }
    public void setBinaryDir(String binaryDir) { this.binaryDir = binaryDir; }
    public String getDownloadBaseUrl() { return downloadBaseUrl; }
    public void setDownloadBaseUrl(String downloadBaseUrl) { this.downloadBaseUrl = downloadBaseUrl; }
    public String getCaFile() { return caFile; }
    public void setCaFile(String caFile) { this.caFile = caFile; }
    public Fence getFence() { return fence; }
}
