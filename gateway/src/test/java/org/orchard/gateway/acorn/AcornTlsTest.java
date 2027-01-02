package org.orchard.gateway.acorn;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AcornTlsTest {

    private static X509Certificate loadCert(Path pem) throws Exception {
        try (var in = Files.newInputStream(pem)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    @Test
    void generatedCaIsWrittenWith0600Key_andReusedOnTheNextStart(@TempDir Path dir) throws Exception {
        Path caPath = dir.resolve("nested/gateway-ca.pem");

        AcornTls first = AcornTls.generated(caPath);

        assertThat(Files.exists(caPath)).isTrue();
        Path keyPath = caPath.resolveSibling("gateway-ca-key.pem");
        assertThat(Files.getPosixFilePermissions(keyPath))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));

        X509Certificate ca = loadCert(caPath);
        assertThat(ca.getBasicConstraints()).isGreaterThanOrEqualTo(0);

        AcornTls second = AcornTls.generated(caPath);
        assertThat(loadCert(caPath).getSerialNumber()).isEqualTo(ca.getSerialNumber());
        assertThat(second.sslContext()).isNotNull();
        assertThat(first.serverCertificate()).isNotNull();
    }

    @Test
    void leafHasTheHostAliasSans_andIsSignedByTheCa(@TempDir Path dir) throws Exception {
        AcornTls tls = AcornTls.generated(dir.resolve("gateway-ca.pem"));
        X509Certificate leaf = tls.serverCertificate();
        X509Certificate ca = loadCert(tls.caCertPath());

        List<String> dnsNames = leaf.getSubjectAlternativeNames().stream()
                .filter(name -> name.get(0).equals(2)) // dNSName
                .map(name -> (String) name.get(1))
                .toList();
        assertThat(dnsNames).containsExactlyInAnyOrder(
                "localhost", "host.docker.internal", "host.containers.internal");
        assertThat(leaf.getBasicConstraints()).isEqualTo(-1);

        // Throws unless the leaf really was signed by the generated CA.
        leaf.verify(ca.getPublicKey());
        assertThat(leaf.getIssuerX500Principal()).isEqualTo(ca.getSubjectX500Principal());
    }

    @Test
    void offersTls13(@TempDir Path dir) throws Exception {
        AcornTls tls = AcornTls.generated(dir.resolve("gateway-ca.pem"));

        assertThat(tls.sslContext().getDefaultSSLParameters().getProtocols()).contains("TLSv1.3", "TLSv1.2");
    }
}
