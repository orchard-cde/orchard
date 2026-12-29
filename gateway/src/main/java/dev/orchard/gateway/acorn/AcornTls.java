package dev.orchard.gateway.acorn;

import dev.orchard.gateway.config.GatewayProperties;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;

/**
 * TLS for the acorn listener. When the operator configures
 * {@code acorn-tls-cert}/{@code acorn-tls-key} those PEM files are used as-is.
 * Otherwise a local CA is generated once at {@code acorn-ca-path} (default
 * {@code ~/.orchard/gateway-ca.pem}, its key beside it with mode 0600) and each
 * start mints a leaf signed by it with SANs for the names a grove uses to
 * reach the gateway host: {@code localhost}, {@code host.docker.internal} and
 * {@code host.containers.internal}. The CA file is what trellis delivers to
 * acorn as its trust root.
 */
public final class AcornTls {

    private static final Logger log = LoggerFactory.getLogger(AcornTls.class);

    static final List<String> SUBJECT_ALTERNATIVE_NAMES =
            List.of("localhost", "host.docker.internal", "host.containers.internal");
    private static final String CA_SUBJECT = "CN=Orchard Gateway CA";
    private static final String LEAF_SUBJECT = "CN=localhost";
    private static final Duration CA_VALIDITY = Duration.ofDays(3650);
    private static final Duration LEAF_VALIDITY = Duration.ofDays(825);
    private static final String KEYSTORE_PASSWORD = "orchard-acorn";

    static {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    private final SSLContext sslContext;
    private final Path caCertPath;
    private final X509Certificate serverCertificate;

    private AcornTls(SSLContext sslContext, Path caCertPath, X509Certificate serverCertificate) {
        this.sslContext = sslContext;
        this.caCertPath = caCertPath;
        this.serverCertificate = serverCertificate;
    }

    public SSLContext sslContext() {
        return sslContext;
    }

    /** The generated CA certificate to deliver as acorn's trust root, or null when the operator's cert is in use. */
    public Path caCertPath() {
        return caCertPath;
    }

    /** The leaf (or configured) certificate the listener presents. */
    X509Certificate serverCertificate() {
        return serverCertificate;
    }

    public static AcornTls load(GatewayProperties properties) throws Exception {
        String certPath = properties.getAcornTlsCert();
        String keyPath = properties.getAcornTlsKey();
        if (isBlank(certPath) && isBlank(keyPath)) {
            return generated(Path.of(properties.getAcornCaPath()));
        }
        if (isBlank(certPath) || isBlank(keyPath)) {
            throw new IllegalStateException(
                    "orchard.gateway.acorn-tls-cert and acorn-tls-key must be set together (or neither, to generate a CA)");
        }
        Certificate[] chain = certChain(Path.of(certPath));
        PrivateKey key = privateKey(Path.of(keyPath));
        log.info("acorn TLS listener using configured certificate {} and key {}", certPath, keyPath);
        return new AcornTls(serverContext(key, chain), null, (X509Certificate) chain[0]);
    }

    static AcornTls generated(Path caCertPath) throws Exception {
        Path caKeyPath = caCertPath.resolveSibling("gateway-ca-key.pem");
        KeyPair caKeys;
        X509Certificate caCert;
        if (Files.exists(caCertPath) && Files.exists(caKeyPath)) {
            caCert = (X509Certificate) certChain(caCertPath)[0];
            caKeys = new KeyPair(caCert.getPublicKey(), privateKey(caKeyPath));
            log.info("acorn TLS listener reusing CA {} ", caCertPath);
        } else {
            caKeys = rsaKeyPair();
            caCert = selfSigned(caKeys, CA_SUBJECT, CA_VALIDITY, true, List.of());
            writePem(caCertPath, "CERTIFICATE", caCert.getEncoded(), true);
            writePem(caKeyPath, "PRIVATE KEY", caKeys.getPrivate().getEncoded(), false);
            log.info("acorn TLS listener generated a CA at {}", caCertPath);
        }

        KeyPair leafKeys = rsaKeyPair();
        X509Certificate leaf = signedByCa(leafKeys, caKeys, caCert);
        return new AcornTls(serverContext(leafKeys.getPrivate(), new Certificate[]{leaf, caCert}), caCertPath, leaf);
    }

    // --- certificate minting -------------------------------------------------

    private static X509Certificate selfSigned(KeyPair keys, String subject, Duration validity,
                                              boolean ca, List<String> sans) throws Exception {
        Instant now = Instant.now();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                new X500Name(subject), serial(),
                Date.from(now.minus(Duration.ofDays(1))), Date.from(now.plus(validity)),
                new X500Name(subject), SubjectPublicKeyInfo.getInstance(keys.getPublic().getEncoded()));
        addExtensions(builder, keys.getPublic(), null, ca, sans);
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate());
        return convert(builder.build(signer));
    }

    private static X509Certificate signedByCa(KeyPair leafKeys, KeyPair caKeys, X509Certificate caCert) throws Exception {
        Instant now = Instant.now();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                new X500Name(caCert.getSubjectX500Principal().getName()),
                serial(),
                Date.from(now.minus(Duration.ofDays(1))), Date.from(now.plus(LEAF_VALIDITY)),
                new X500Name(LEAF_SUBJECT), SubjectPublicKeyInfo.getInstance(leafKeys.getPublic().getEncoded()));
        addExtensions(builder, leafKeys.getPublic(), caCert.getPublicKey(), false, SUBJECT_ALTERNATIVE_NAMES);
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(caKeys.getPrivate());
        return convert(builder.build(signer));
    }

    private static void addExtensions(JcaX509v3CertificateBuilder builder, java.security.PublicKey subjectKey,
                                      java.security.PublicKey issuerKey, boolean ca, List<String> sans) throws Exception {
        JcaX509ExtensionUtils utils = new JcaX509ExtensionUtils();
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
        if (ca) {
            builder.addExtension(Extension.keyUsage, true,
                    new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
        } else {
            builder.addExtension(Extension.keyUsage, true,
                    new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
            builder.addExtension(Extension.extendedKeyUsage, false,
                    new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
            GeneralName[] names = sans.stream().map(name -> new GeneralName(GeneralName.dNSName, name)).toArray(GeneralName[]::new);
            builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));
        }
        builder.addExtension(Extension.subjectKeyIdentifier, false,
                utils.createSubjectKeyIdentifier(SubjectPublicKeyInfo.getInstance(subjectKey.getEncoded())));
        if (issuerKey != null) {
            builder.addExtension(Extension.authorityKeyIdentifier, false,
                    utils.createAuthorityKeyIdentifier(SubjectPublicKeyInfo.getInstance(issuerKey.getEncoded())));
        }
    }

    private static X509Certificate convert(X509CertificateHolder holder) throws Exception {
        return new JcaX509CertificateConverter().setProvider(BouncyCastleProvider.PROVIDER_NAME).getCertificate(holder);
    }

    private static BigInteger serial() {
        byte[] bytes = new byte[8];
        new SecureRandom().nextBytes(bytes);
        BigInteger serial = new BigInteger(1, bytes);
        return serial.signum() == 0 ? BigInteger.ONE : serial;
    }

    // --- key/cert IO ----------------------------------------------------------

    private static SSLContext serverContext(PrivateKey key, Certificate[] chain) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, KEYSTORE_PASSWORD.toCharArray());
        keyStore.setKeyEntry("acorn", key, KEYSTORE_PASSWORD.toCharArray(), chain);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, KEYSTORE_PASSWORD.toCharArray());
        SSLContext context = SSLContext.getInstance("TLSv1.2");
        context.init(kmf.getKeyManagers(), null, null);
        return context;
    }

    private static Certificate[] certChain(Path path) throws Exception {
        String pem = Files.readString(path, StandardCharsets.UTF_8);
        List<Certificate> certs = new ArrayList<>();
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        for (byte[] der : pemBlocks(pem, "CERTIFICATE")) {
            certs.add(factory.generateCertificate(new java.io.ByteArrayInputStream(der)));
        }
        if (certs.isEmpty()) {
            throw new IllegalStateException("no CERTIFICATE block in " + path);
        }
        return certs.toArray(Certificate[]::new);
    }

    private static PrivateKey privateKey(Path path) throws Exception {
        String pem = Files.readString(path, StandardCharsets.UTF_8);
        List<byte[]> blocks = pemBlocks(pem, "PRIVATE KEY");
        if (blocks.isEmpty()) {
            throw new IllegalStateException("no PRIVATE KEY (PKCS8) block in " + path);
        }
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(blocks.get(0));
        for (String algorithm : List.of("RSA", "EC", "Ed25519")) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(spec);
            } catch (java.security.spec.InvalidKeySpecException ignored) {
                // Try the next algorithm.
            }
        }
        throw new IllegalStateException("cannot parse private key in " + path + " (expected PKCS8)");
    }

    private static List<byte[]> pemBlocks(String pem, String label) {
        String begin = "-----BEGIN " + label + "-----";
        String end = "-----END " + label + "-----";
        List<byte[]> blocks = new ArrayList<>();
        int from = 0;
        while (true) {
            int start = pem.indexOf(begin, from);
            if (start < 0) {
                break;
            }
            int bodyStart = start + begin.length();
            int bodyEnd = pem.indexOf(end, bodyStart);
            if (bodyEnd < 0) {
                break;
            }
            String body = pem.substring(bodyStart, bodyEnd).replaceAll("\\s", "");
            blocks.add(Base64.getDecoder().decode(body));
            from = bodyEnd + end.length();
        }
        return blocks;
    }

    private static void writePem(Path path, String label, byte[] der, boolean worldReadable) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(der);
        String pem = "-----BEGIN " + label + "-----\n" + body + "\n-----END " + label + "-----\n";
        Path tmp = Files.createTempFile(parent, ".acorn-tls-", ".tmp");
        try {
            Files.writeString(tmp, pem, StandardCharsets.UTF_8);
            setPerms(tmp, worldReadable ? "rw-r--r--" : "rw-------");
            try {
                Files.move(tmp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void setPerms(Path path, String spec) {
        try {
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString(spec));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystems fall back to the OS default.
        }
    }

    private static KeyPair rsaKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
