package org.orchard.woodshed.web;

import org.orchard.woodshed.pull.BlobService;
import org.orchard.woodshed.pull.ManifestService;
import org.orchard.woodshed.pull.RegistryService;
import org.orchard.woodshed.pull.RegistryService.Reason;
import org.orchard.woodshed.pull.RegistryService.Reply;
import org.orchard.woodshed.pull.ServedBytes;
import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.store.ManifestStore.Manifest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Collections;

/** The read side of the OCI distribution API, for clients using this server as a registry mirror. */
@RestController
public class RegistryController {

    private final RegistryService registry;
    private final ServedBytes served;

    public RegistryController(RegistryService registry, ServedBytes served) {
        this.registry = registry;
        this.served = served;
    }

    @RequestMapping("/v2/**")
    public void handle(HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        // The raw path: decoding it first would turn an encoded slash or dot into a real one.
        String path = request.getRequestURI().substring(request.getContextPath().length());
        var reply = registry.handle(new RegistryService.Request(request.getMethod(), path,
                request.getParameter("ns"), Collections.list(request.getHeaders("Accept")),
                request.getHeader("Range")));
        switch (reply) {
            case Reply.Ping ping -> { }
            case Reply.Rejected rejected -> reject(rejected.reason(), response);
            case Reply.Manifest manifest -> manifest(manifest, response);
            case Reply.Blob blob -> blob(blob, request, response);
        }
    }

    private static void reject(Reason reason, HttpServletResponse response) throws IOException {
        switch (reason) {
            case METHOD_NOT_ALLOWED -> {
                response.setHeader("Allow", "GET, HEAD");
                OciError.write(response, HttpStatus.METHOD_NOT_ALLOWED.value(), OciError.Code.UNSUPPORTED,
                        "only GET and HEAD are supported");
            }
            case UNKNOWN_REGISTRY -> OciError.write(response, HttpStatus.NOT_FOUND.value(),
                    OciError.Code.NAME_UNKNOWN, "unknown registry");
            case INVALID_PATH -> OciError.write(response, HttpStatus.NOT_FOUND.value(),
                    OciError.Code.NAME_UNKNOWN, "invalid repository or reference");
        }
    }

    private void manifest(Reply.Manifest reply, HttpServletResponse response) throws IOException {
        switch (reply.result()) {
            case ManifestService.Result.Found(Manifest manifest, boolean cached) -> {
                response.setHeader("Content-Type", manifest.mediaType());
                response.setHeader("Docker-Content-Digest", manifest.digest().toString());
                response.setContentLength(manifest.body().length);
                if (!reply.head()) {
                    response.getOutputStream().write(manifest.body());
                    served.add(cached, reply.upstream(), manifest.body().length);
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

    private static void blob(Reply.Blob reply, HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        switch (reply.result()) {
            case BlobService.Result.Failed(int status, String retryAfter) -> {
                if (retryAfter != null) {
                    response.setHeader("Retry-After", retryAfter);
                }
                OciError.write(response, status, OciError.Code.BLOB_UNKNOWN, "blob unavailable");
            }
            case BlobService.Result.Content content -> {
                try (content) {
                    write(content, reply.digest(), request, response);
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
