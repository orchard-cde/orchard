package org.orchard.woodshed.pull;

import org.orchard.woodshed.store.Digest;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A validated manifest or blob request. The repository and reference are safe to put into an upstream URL:
 * neither holds {@code ..}, a percent escape or a path parameter.
 */
public record RegistryPath(String upstream, String repository, Kind kind, String reference) {

    public enum Kind { MANIFEST, BLOB }

    private static final String PREFIX = "/v2/";
    private static final int MAX_REPOSITORY_LENGTH = 255;
    private static final String COMPONENT = "[a-z0-9]+((\\.|_|__|-+)[a-z0-9]+)*";
    private static final Pattern REPOSITORY = Pattern.compile(COMPONENT + "(/" + COMPONENT + ")*");
    private static final Pattern TAG = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9._-]{0,127}");

    /** Parses the raw, still percent-encoded request path; empty if it is not a valid request. */
    static Optional<RegistryPath> parse(String upstream, String rawPath) {
        if (!rawPath.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String path = rawPath.substring(PREFIX.length());
        int manifests = path.lastIndexOf("/manifests/");
        int blobs = path.lastIndexOf("/blobs/");
        Kind kind = manifests > blobs ? Kind.MANIFEST : Kind.BLOB;
        int split = Math.max(manifests, blobs);
        if (split < 0 || split > MAX_REPOSITORY_LENGTH) {
            return Optional.empty();
        }
        String repository = path.substring(0, split);
        String reference = path.substring(split + (kind == Kind.MANIFEST ? "/manifests/" : "/blobs/").length());
        boolean digest = Digest.parse(reference).isPresent();
        boolean tag = kind == Kind.MANIFEST && TAG.matcher(reference).matches() && !reference.contains("..");
        if (!REPOSITORY.matcher(repository).matches() || !(digest || tag)) {
            return Optional.empty();
        }
        return Optional.of(new RegistryPath(upstream, repository, kind, reference));
    }
}
