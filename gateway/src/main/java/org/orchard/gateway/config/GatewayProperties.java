package org.orchard.gateway.config;

import org.orchard.vine.KubernetesRetry;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.time.Duration;

@ConfigurationProperties("orchard.gateway")
public class GatewayProperties {

    public static final int DEFAULT_ACORN_MAX_QUEUED_CONTROL_BYTES = 4 << 20;
    /** A floor against an accidental zero, not a benchmarked value. */
    private static final int MIN_ACORN_MAX_QUEUED_CONTROL_BYTES = 64 << 10;

    private int sshPort = 2222;
    private int acornPort = 8443;
    private String acornBindAddress = "0.0.0.0";
    /** PEM server certificate for the acorn TLS listener; blank means use the generated CA below. */
    private String acornTlsCert = "";
    /** PEM private key (PKCS8) for {@link #acornTlsCert}; blank means use the generated CA below. */
    private String acornTlsKey = "";
    /** Where the generated acorn CA certificate is written (and re-read) when no TLS cert/key is configured. */
    private String acornCaPath = Path.of(System.getProperty("user.home"), ".orchard", "gateway-ca.pem").toString();
    /**
     * Frames other than {@code DATA} that may wait to be written on one acorn connection before
     * it is dropped. Pending benchmark.
     */
    private int acornMaxQueuedControlBytes = DEFAULT_ACORN_MAX_QUEUED_CONTROL_BYTES;
    private String hostKeyPath = Path.of(System.getProperty("user.home"), ".orchard", "gateway-host-key").toString();
    private String internalSshKeyPath = Path.of(System.getProperty("user.home"), ".ssh", "orchard_ed25519").toString();
    /** How long a relay waits for a client that is not taking output, while its channel stays open. */
    private Duration waitForSpaceTimeout = Duration.ofDays(365);
    private final Fence fence = new Fence();
    private final OAuth2 oauth2 = new OAuth2();
    private final Trellis trellis = new Trellis();
    private final Kubernetes kubernetes = new Kubernetes();

    public static class Fence {
        private String issuerUri = "http://localhost:7779";
        public String getIssuerUri() { return issuerUri; }
        public void setIssuerUri(String issuerUri) { this.issuerUri = issuerUri; }
    }

    public static class OAuth2 {
        private String clientId = "orchard-gateway";
        private String clientSecret = "";
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
    }

    /** How Kubernetes API calls that may be made again are repeated. */
    public static class Kubernetes {
        private int apiRetries = KubernetesRetry.DEFAULT.retries();
        private Duration apiRetryDelay = KubernetesRetry.DEFAULT.firstDelay();
        private Duration apiRetryTimeout = KubernetesRetry.DEFAULT.timeout();
        public int getApiRetries() { return apiRetries; }
        public void setApiRetries(int apiRetries) { this.apiRetries = apiRetries; }
        public Duration getApiRetryDelay() { return apiRetryDelay; }
        public void setApiRetryDelay(Duration apiRetryDelay) { this.apiRetryDelay = apiRetryDelay; }
        public Duration getApiRetryTimeout() { return apiRetryTimeout; }
        public void setApiRetryTimeout(Duration apiRetryTimeout) { this.apiRetryTimeout = apiRetryTimeout; }
        public KubernetesRetry retry() { return new KubernetesRetry(apiRetries, apiRetryDelay, apiRetryTimeout); }
    }

    public static class Trellis {
        private String baseUrl = "http://localhost:8080";
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    }

    public int getSshPort() { return sshPort; }
    public void setSshPort(int sshPort) { this.sshPort = sshPort; }
    public int getAcornPort() { return acornPort; }
    public void setAcornPort(int acornPort) { this.acornPort = acornPort; }
    public String getAcornBindAddress() { return acornBindAddress; }
    public void setAcornBindAddress(String acornBindAddress) { this.acornBindAddress = acornBindAddress; }
    public String getAcornTlsCert() { return acornTlsCert; }
    public void setAcornTlsCert(String acornTlsCert) { this.acornTlsCert = acornTlsCert; }
    public String getAcornTlsKey() { return acornTlsKey; }
    public void setAcornTlsKey(String acornTlsKey) { this.acornTlsKey = acornTlsKey; }
    public String getAcornCaPath() { return acornCaPath; }
    public void setAcornCaPath(String acornCaPath) { this.acornCaPath = acornCaPath; }
    public int getAcornMaxQueuedControlBytes() { return acornMaxQueuedControlBytes; }
    public void setAcornMaxQueuedControlBytes(int bytes) {
        if (bytes < MIN_ACORN_MAX_QUEUED_CONTROL_BYTES) {
            throw new IllegalArgumentException("orchard.gateway.acorn-max-queued-control-bytes must be at least "
                    + MIN_ACORN_MAX_QUEUED_CONTROL_BYTES + " (64 KiB), was " + bytes);
        }
        this.acornMaxQueuedControlBytes = bytes;
    }
    public String getHostKeyPath() { return hostKeyPath; }
    public void setHostKeyPath(String hostKeyPath) { this.hostKeyPath = hostKeyPath; }
    public String getInternalSshKeyPath() { return internalSshKeyPath; }
    public void setInternalSshKeyPath(String internalSshKeyPath) { this.internalSshKeyPath = internalSshKeyPath; }
    public Duration getWaitForSpaceTimeout() { return waitForSpaceTimeout; }
    public void setWaitForSpaceTimeout(Duration waitForSpaceTimeout) { this.waitForSpaceTimeout = waitForSpaceTimeout; }
    public Fence getFence() { return fence; }
    public OAuth2 getOauth2() { return oauth2; }
    public Trellis getTrellis() { return trellis; }
    public Kubernetes getKubernetes() { return kubernetes; }
}
