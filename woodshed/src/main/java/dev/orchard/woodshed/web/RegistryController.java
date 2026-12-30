package dev.orchard.woodshed.web;

import dev.orchard.woodshed.config.WoodshedProperties;
import dev.orchard.woodshed.pull.BlobService;
import dev.orchard.woodshed.pull.ManifestService;
import dev.orchard.woodshed.pull.ServedBytes;
import dev.orchard.woodshed.store.Digest;
import dev.orchard.woodshed.store.ManifestStore.Manifest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Collections;
import org.springframework.http.HttpStatus;

/** The read side of the OCI distribution API, for clients using this server as a registry mirror. */
@RestController
public class RegistryController {

    private static final String DEFAULT_UPSTREAM = "docker.io";

    private final WoodshedProperties properties;
    private final ManifestService manifests;

    private final BlobService blobs;
    private final ServedBytes served;

    public RegistryController(WoodshedProperties properties, ManifestService manifests, BlobService blobs,
            ServedBytes served) {
        this.properties = properties;
        this.manifests = manifests;
        this.blobs = blobs;
        this.served = served;
    }

    @RequestMapping("/v2/**")
    public void handle(HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        String method = request.getMethod();
        if (!method.equals("GET") && !method.equals("HEAD")) {
            response.setHeader("Allow", "GET, HEAD");
            OciError.write(response, HttpStatus.METHOD_NOT_ALLOWED.value(), OciError.Code.UNSUPPORTED, "only GET and HEAD are supported");
            return;
        }
        // The raw path: decoding it first would turn an encoded slash or dot into a real one.
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.equals("/v2") || path.equals("/v2/")) {
            return;
        }
        String ns = request.getParameter("ns");
        String upstream = ns == null ? DEFAULT_UPSTREAM : ns;
        if (!properties.upstreams().containsKey(upstream)) {
            OciError.write(response, HttpStatus.NOT_FOUND.value(), OciError.Code.NAME_UNKNOWN, "unknown registry");
            return;
        }
        RegistryPath target = RegistryPath.parse(upstream, path).orElse(null);
        if (target == null) {
            OciError.write(response, HttpStatus.NOT_FOUND.value(), OciError.Code.NAME_UNKNOWN, "invalid repository or reference");
            return;
        }
        switch (target.kind()) {
            case MANIFEST -> manifest(target, request, response);
            case BLOB -> blob(target, request, response);
        }
    }

    private void manifest(RegistryPath target, HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        // Clients send one Accept header per media type.
        String accept = String.join(", ", Collections.list(request.getHeaders("Accept")));
        ManifestService.Result result = manifests.resolve(
                target.upstream(), target.repository(), target.reference(), accept.isEmpty() ? null : accept);
        switch (result) {
            case ManifestService.Result.Found(Manifest manifest, boolean cached) -> {
                response.setHeader("Content-Type", manifest.mediaType());
                response.setHeader("Docker-Content-Digest", manifest.digest().toString());
                response.setContentLength(manifest.body().length);
                if (request.getMethod().equals("GET")) {
                    response.getOutputStream().write(manifest.body());
                    served.add(cached, target.upstream(), manifest.body().length);
                }
            }
            case ManifestService.Result.Failed(int status, String retryAfter, boolean unavailable) -> {
                if (retryAfter != null) {
                    response.setHeader("Retry-After", retryAfter);
                }
                OciError.write(response, status, OciError.Code.MANIFEST_UNKNOWN, "manifest unavailable");
            }
        }
    }

    private void blob(RegistryPath target, HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        Digest digest = Digest.parse(target.reference()).orElseThrow();
        boolean head = request.getMethod().equals("HEAD");
        BlobService.Result result = blobs.open(
                target.upstream(), target.repository(), digest, head, request.getHeader("Range"));
        switch (result) {
            case BlobService.Result.Failed(int status, String retryAfter) -> {
                if (retryAfter != null) {
                    response.setHeader("Retry-After", retryAfter);
                }
                OciError.write(response, status, OciError.Code.BLOB_UNKNOWN, "blob unavailable");
            }
            case BlobService.Result.Content content -> {
                try (content) {
                    write(content, digest, request, response);
                }
            }
        }
    }

    private static void write(BlobService.Result.Content content, Digest digest, HttpServletRequest request,
            HttpServletResponse response) throws IOException, InterruptedException {
        boolean head = request.getMethod().equals("HEAD");
        // Without a length, HTTP/1.0 ends a body by closing, so a cut response would look complete.
        if (!head && content.length().isEmpty() && request.getProtocol().equals("HTTP/1.0")) {
            OciError.write(response, HttpStatus.BAD_GATEWAY.value(), OciError.Code.BLOB_UNKNOWN, "blob unavailable over HTTP/1.0");
            return;
        }
        response.setStatus(content.status());
        response.setHeader("Content-Type", "application/octet-stream");
        response.setHeader("Docker-Content-Digest", digest.toString());
        response.setHeader("Accept-Ranges", "bytes");
        if (content.contentRange() != null) {
            response.setHeader("Content-Range", content.contentRange());
        }
        // A length of 0 would complete a GET before its content is verified.
        content.length().ifPresent(length -> {
            if (head || length > 0) {
                response.setContentLengthLong(length);
            }
        });
        if (!head) {
            // Committed first, so that every later failure cuts the connection instead of answering 500.
            response.flushBuffer();
            content.body().writeTo(response.getOutputStream());
        }
    }
}
