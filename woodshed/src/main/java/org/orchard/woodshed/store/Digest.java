package org.orchard.woodshed.store;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

/** A sha256 content digest. The hex is validated, so it is safe to use as a file name. */
public record Digest(String hex) {

    private static final String PREFIX = "sha256:";
    private static final Pattern HEX = Pattern.compile("[0-9a-f]{64}");

    public Digest {
        if (!HEX.matcher(hex).matches()) {
            throw new IllegalArgumentException("Not a sha256 hex string: " + hex);
        }
    }

    public static Digest of(byte[] content) {
        return new Digest(HexFormat.of().formatHex(sha256().digest(content)));
    }

    /** A new SHA-256 hasher, for content that does not arrive in one piece. */
    public static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Optional<Digest> parse(String s) {
        if (s == null || !s.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String hex = s.substring(PREFIX.length());
        return HEX.matcher(hex).matches() ? Optional.of(new Digest(hex)) : Optional.empty();
    }

    /** Whether {@code sha}, once it has consumed the content, holds this digest. */
    public boolean matches(MessageDigest sha) {
        return HexFormat.of().formatHex(sha.digest()).equals(hex);
    }

    @Override
    public String toString() {
        return PREFIX + hex;
    }
}
