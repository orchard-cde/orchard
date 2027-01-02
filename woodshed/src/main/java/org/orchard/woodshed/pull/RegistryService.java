package org.orchard.woodshed.pull;

import org.orchard.woodshed.config.WoodshedProperties;
import org.orchard.woodshed.store.Digest;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;

/**
 * Decides what a registry request asks for and fetches it. The web layer only writes the answer, so nothing
 * here knows about status codes or headers beyond the reasons a request is refused.
 */
@Service
public class RegistryService {

    private static final String DEFAULT_UPSTREAM = "docker.io";

    private final WoodshedProperties properties;
    private final ManifestService manifests;
    private final BlobService blobs;

    public RegistryService(WoodshedProperties properties, ManifestService manifests, BlobService blobs) {
        this.properties = properties;
        this.manifests = manifests;
        this.blobs = blobs;
    }

    /** A request as the web layer received it. {@code rawPath} is still percent-encoded and has no context path. */
    public record Request(String method, String rawPath, String ns, List<String> accept, String range) {
    }

    public sealed interface Reply {

        /** {@code /v2} or {@code /v2/}: an empty success. */
        record Ping() implements Reply {
        }

        record Rejected(Reason reason) implements Reply {
        }

        record Manifest(String upstream, boolean head, ManifestService.Result result) implements Reply {
        }

        record Blob(Digest digest, boolean head, BlobService.Result result) implements Reply {
        }
    }

    public enum Reason { METHOD_NOT_ALLOWED, UNKNOWN_REGISTRY, INVALID_PATH }

    public Reply handle(Request request) throws IOException, InterruptedException {
        if (!request.method().equals("GET") && !request.method().equals("HEAD")) {
            return new Reply.Rejected(Reason.METHOD_NOT_ALLOWED);
        }
        String path = request.rawPath();
        if (path.equals("/v2") || path.equals("/v2/")) {
            return new Reply.Ping();
        }
        String upstream = request.ns() == null ? DEFAULT_UPSTREAM : request.ns();
        if (!properties.upstreams().containsKey(upstream)) {
            return new Reply.Rejected(Reason.UNKNOWN_REGISTRY);
        }
        RegistryPath target = RegistryPath.parse(upstream, path).orElse(null);
        if (target == null) {
            return new Reply.Rejected(Reason.INVALID_PATH);
        }
        boolean head = request.method().equals("HEAD");
        return switch (target.kind()) {
            case MANIFEST -> manifest(target, request, head);
            case BLOB -> blob(target, request, head);
        };
    }

    private Reply manifest(RegistryPath target, Request request, boolean head) throws InterruptedException {
        // Clients send one Accept header per media type.
        String accept = String.join(", ", request.accept());
        ManifestService.Result result = manifests.resolve(
                target.upstream(), target.repository(), target.reference(), accept.isEmpty() ? null : accept);
        return new Reply.Manifest(target.upstream(), head, result);
    }

    private Reply blob(RegistryPath target, Request request, boolean head) throws IOException, InterruptedException {
        Digest digest = Digest.parse(target.reference()).orElseThrow();
        BlobService.Result result = blobs.open(
                target.upstream(), target.repository(), digest, head, request.range());
        return new Reply.Blob(digest, head, result);
    }
}
