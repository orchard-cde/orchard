package dev.orchard.woodshed.web;

import dev.orchard.woodshed.config.WoodshedProperties;
import dev.orchard.woodshed.pull.ManifestService;
import dev.orchard.woodshed.store.ManifestStore.Manifest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Collections;

/** The read side of the OCI distribution API, for clients using this server as a registry mirror. */
@RestController
public class RegistryController {

    private static final String DEFAULT_UPSTREAM = "docker.io";

    private final WoodshedProperties properties;
    private final ManifestService manifests;

    public RegistryController(WoodshedProperties properties, ManifestService manifests) {
        this.properties = properties;
        this.manifests = manifests;
    }

    @RequestMapping("/v2/**")
    public void handle(HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        String method = request.getMethod();
        if (!method.equals("GET") && !method.equals("HEAD")) {
            response.setHeader("Allow", "GET, HEAD");
            OciError.write(response, 405, OciError.Code.UNSUPPORTED, "only GET and HEAD are supported");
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
            OciError.write(response, 404, OciError.Code.NAME_UNKNOWN, "unknown registry");
            return;
        }
        RegistryPath target = RegistryPath.parse(upstream, path).orElse(null);
        if (target == null) {
            OciError.write(response, 404, OciError.Code.NAME_UNKNOWN, "invalid repository or reference");
            return;
        }
        switch (target.kind()) {
            case MANIFEST -> manifest(target, request, response);
            case BLOB -> OciError.write(response, 404, OciError.Code.UNSUPPORTED, "blobs are not served");
        }
    }

    private void manifest(RegistryPath target, HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        // Clients send one Accept header per media type.
        String accept = String.join(", ", Collections.list(request.getHeaders("Accept")));
        ManifestService.Result result = manifests.resolve(
                target.upstream(), target.repository(), target.reference(), accept.isEmpty() ? null : accept);
        switch (result) {
            case ManifestService.Result.Found(Manifest manifest) -> {
                response.setHeader("Content-Type", manifest.mediaType());
                response.setHeader("Docker-Content-Digest", manifest.digest().toString());
                response.setContentLength(manifest.body().length);
                if (request.getMethod().equals("GET")) {
                    response.getOutputStream().write(manifest.body());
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
}
