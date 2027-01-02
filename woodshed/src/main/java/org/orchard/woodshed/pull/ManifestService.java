package org.orchard.woodshed.pull;

import org.orchard.woodshed.store.Digest;
import org.orchard.woodshed.store.ManifestStore;
import org.orchard.woodshed.store.ManifestStore.Manifest;
import org.orchard.woodshed.upstream.UnusableResponseException;
import org.orchard.woodshed.upstream.MinimumProgressInputStream;
import org.orchard.woodshed.upstream.UpstreamClient;
import org.orchard.woodshed.upstream.UpstreamResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;

/**
 * Pull-through manifests. A digest is served from the store without asking upstream; a tag is revalidated
 * with an upstream HEAD each time, and served from the store only if upstream cannot answer.
 */
@Service
public class ManifestService {

    private static final Logger log = LoggerFactory.getLogger(ManifestService.class);

    private final UpstreamClient upstreams;
    private final ManifestStore store;

    private final Clock clock;

    @Autowired
    public ManifestService(UpstreamClient upstreams, ManifestStore store) {
        this(upstreams, store, Clock.systemUTC());
    }

    ManifestService(UpstreamClient upstreams, ManifestStore store, Clock clock) {
        this.upstreams = upstreams;
        this.store = store;
        this.clock = clock;
    }

    public sealed interface Result {

        record Found(Manifest manifest, boolean cached) implements Result {
        }

        /**
         * {@code retryAfter} is upstream's header value, or null. {@code unavailable} is true when upstream
         * could not answer, which is the only failure a cached tag may stand in for.
         */
        record Failed(int status, String retryAfter, boolean unavailable) implements Result {
        }
    }

    /**
     * The caller has validated {@code repository} and {@code reference}; {@code upstream} is configured.
     *
     * @param accept the client's Accept header, or null
     */
    public Result resolve(String upstream, String repository, String reference, String accept)
            throws InterruptedException {
        Request request = new Request(upstream, repository, reference, accept);
        Optional<Digest> digest = Digest.parse(reference);
        if (digest.isEmpty()) {
            return byTag(request);
        }
        Optional<Manifest> cached = find(digest.get());
        if (cached.isPresent()) {
            return new Result.Found(cached.get(), true);
        }
        try {
            return fetch(request, digest.get(), null);
        } catch (IOException e) {
            return unreachable(request, e);
        }
    }

    private Result byTag(Request request) throws InterruptedException {
        try {
            Digest announced;
            try (UpstreamResponse head = exchange(request, "HEAD")) {
                if (head.status() != HttpStatus.OK.value()) {
                    return fallBack(request, failure(head));
                }
                announced = contentDigest(head).orElse(null);
            }
            Optional<Manifest> cached = announced == null ? Optional.empty() : find(announced);
            if (cached.isPresent()) {
                recordTag(request, announced);
                return new Result.Found(cached.get(), true);
            }
            Result fetched = fetch(request, null, announced);
            return switch (fetched) {
                case Result.Found found -> found;
                case Result.Failed failed -> fallBack(request, failed);
            };
        } catch (IOException e) {
            return fallBack(request, unreachable(request, e));
        }
    }

    /**
     * GETs, verifies and stores a manifest. {@code requested} is the digest asked for, or null for a tag, in
     * which case the bytes must match the digest upstream names, {@code announced} by HEAD if GET has none.
     */
    private Result fetch(Request request, Digest requested, Digest announced)
            throws IOException, InterruptedException {
        try (UpstreamResponse response = exchange(request, "GET")) {
            if (response.status() != HttpStatus.OK.value()) {
                return failure(response);
            }
            Digest expected = requested != null ? requested : contentDigest(response).orElse(announced);
            String mediaType = response.headers().firstValue("Content-Type").orElse(null);
            // No rate is high enough for Long.MAX_VALUE, so the whole body has one window.
            byte[] body = new MinimumProgressInputStream(response.body(), clock, Long.MAX_VALUE,
                    response.headers().firstValueAsLong("Content-Length")).readNBytes(ManifestStore.MAX_BYTES + 1);
            if (expected == null || mediaType == null || body.length > ManifestStore.MAX_BYTES
                    || !expected.equals(Digest.of(body))) {
                log.warn("Unusable manifest for {}/{}:{}", request.upstream(), request.repository(),
                        request.reference());
                return new Result.Failed(HttpStatus.BAD_GATEWAY.value(), null, false);
            }
            Manifest manifest = new Manifest(expected, mediaType, body);
            if (save(manifest) && requested == null) {
                recordTag(request, expected);
            }
            return new Result.Found(manifest, false);
        }
    }

    /** Serves the last digest seen for the tag if upstream is unavailable and the client can read it. */
    private Result fallBack(Request request, Result.Failed failed) {
        if (!failed.unavailable()) {
            return failed;
        }
        return attempt(() -> store.findTag(request.upstream(), request.repository(), request.reference()))
                .flatMap(this::find)
                .filter(manifest -> accepts(request.accept(), manifest.mediaType()))
                .<Result>map(manifest -> new Result.Found(manifest, true))
                .orElse(failed);
    }

    private static Result.Failed unreachable(Request request, IOException e) {
        log.warn("Upstream {} failed for {}: {}", request.upstream(), request.repository(), e.toString());
        return new Result.Failed(HttpStatus.BAD_GATEWAY.value(), null, !(e instanceof UnusableResponseException));
    }

    private UpstreamResponse exchange(Request request, String method) throws IOException, InterruptedException {
        Map<String, String> headers = request.accept() == null ? Map.of() : Map.of("Accept", request.accept());
        return upstreams.exchange(request.upstream(), method, request.repository(),
                "manifests/" + request.reference(), headers);
    }

    private static Result.Failed failure(UpstreamResponse response) {
        boolean unavailable = response.status() == HttpStatus.TOO_MANY_REQUESTS.value()
                || response.status() >= HttpStatus.INTERNAL_SERVER_ERROR.value();
        return new Result.Failed(response.failureStatus(), response.retryAfter(), unavailable);
    }

    private Optional<Manifest> find(Digest digest) {
        return attempt(() -> store.find(digest));
    }

    /** A store that cannot be read is a cache miss. */
    private static <T> Optional<T> attempt(Supplier<Optional<T>> read) {
        try {
            return read.get();
        } catch (UncheckedIOException e) {
            log.warn("Cannot read the manifest store", e);
            return Optional.empty();
        }
    }

    private boolean save(Manifest manifest) {
        try {
            store.save(manifest);
            return true;
        } catch (IOException e) {
            log.warn("Cannot store manifest {}", manifest.digest(), e);
            return false;
        }
    }

    private void recordTag(Request request, Digest digest) {
        Optional<Digest> recorded =
                attempt(() -> store.findTag(request.upstream(), request.repository(), request.reference()));
        if (recorded.equals(Optional.of(digest))) {
            return;
        }
        try {
            store.saveTag(request.upstream(), request.repository(), request.reference(), digest);
        } catch (IOException e) {
            log.warn("Cannot record tag {}/{}:{}", request.upstream(), request.repository(), request.reference(), e);
        }
    }

    private static Optional<Digest> contentDigest(UpstreamResponse response) {
        return response.headers().firstValue("Docker-Content-Digest").flatMap(Digest::parse);
    }

    private static boolean accepts(String accept, String mediaType) {
        if (accept == null) {
            return true;
        }
        try {
            MediaType type = MediaType.parseMediaType(mediaType);
            return MediaType.parseMediaTypes(accept).stream()
                    .anyMatch(accepted -> accepted.getQualityValue() > 0 && accepted.includes(type));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    private record Request(String upstream, String repository, String reference, String accept) {
    }
}
