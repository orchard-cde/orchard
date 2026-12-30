package dev.orchard.woodshed.upstream;

import dev.orchard.woodshed.config.WoodshedProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/**
 * Anonymous client for the configured upstream registries: answers bearer challenges, follows redirects
 * and bounds every wait by the connect and idle-read timeouts. Thread-safe.
 */
@Component
public class UpstreamClient implements AutoCloseable {

    private static final int MAX_REDIRECTS = 5;
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final long DEFAULT_TOKEN_SECONDS = 60;
    private static final long MAX_TOKEN_SECONDS = 86_400;
    private static final int MAX_TOKEN_BYTES = 1 << 20;
    /** Per cache. Anonymous callers choose the repository names, so the least recently used entry is dropped. */
    private static final int MAX_CACHE_ENTRIES = 256;
    private static final Pattern CHALLENGE_PARAMETER = Pattern.compile("(\\w+)=\"([^\"]*)\"");
    private static final Set<String> CREDENTIAL_HEADERS = credentialHeaders();

    private final WoodshedProperties properties;
    private final Clock clock;
    private final HttpClient http;
    private final ScheduledThreadPoolExecutor timer;
    private final JsonMapper json = JsonMapper.builder().build();
    /** The scope each repository was last challenged for, so a cached token can be sent up front. */
    private final Map<CacheKey, String> scopes = boundedCache();
    private final Map<CacheKey, Token> tokens = boundedCache();

    public UpstreamClient(WoodshedProperties properties) {
        this(properties, Clock.systemUTC());
    }

    @Autowired
    public UpstreamClient(WoodshedProperties properties, ObjectProvider<Clock> clock) {
        this(properties, clock.getIfAvailable(Clock::systemUTC));
    }

    UpstreamClient(WoodshedProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
        // HTTP/1.1 gives each download its own connection, so one slow reader cannot starve the others.
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.timer = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("upstream-idle-timeout").factory());
        this.timer.setRemoveOnCancelPolicy(true);
    }

    /**
     * Sends one request for {@code /v2/<repository>/<path>} to a configured upstream. The caller is
     * responsible for validating {@code repository} and {@code path}. Credential headers are not forwarded.
     * A token endpoint that answers 401, 403, 429 or 5xx is returned as that status with only its
     * {@code Retry-After} header and an empty body.
     *
     * @throws UnusableResponseException for a redirect or token response that cannot be used
     * @throws IOException on connect failure or timeout
     * @throws IllegalArgumentException if the upstream is not configured
     */
    public UpstreamResponse exchange(String upstream, String method, String repository, String path,
            Map<String, String> requestHeaders) throws IOException, InterruptedException {
        WoodshedProperties.Upstream configured = properties.upstreams().get(upstream);
        if (configured == null) {
            throw new IllegalArgumentException("Unknown upstream: " + upstream);
        }
        String base = configured.url().toString().replaceAll("/+$", "");
        URI uri = URI.create(base + "/v2/" + repository + "/" + path);

        CacheKey repositoryKey = new CacheKey(upstream, repository);
        String scope = scopes.get(repositoryKey);
        Token cached = scope == null ? null : tokens.get(new CacheKey(upstream, scope));
        if (cached != null && !clock.instant().isBefore(cached.expiry())) {
            cached = null;
        }

        Answer answer = send(method, uri, requestHeaders, cached == null ? null : cached.value());
        Map<String, String> challenge = bearerChallenge(uri, answer);
        if (challenge == null) {
            return answer.response();
        }
        answer.response().close();

        String challenged = challenge.getOrDefault("scope", "");
        CacheKey tokenKey = new CacheKey(upstream, challenged);
        if (cached != null) {
            tokens.remove(tokenKey, cached);
        }
        TokenAnswer fetched = fetchToken(uri, challenge);
        if (fetched.refusal() != null) {
            return fetched.refusal();
        }
        tokens.put(tokenKey, fetched.token());
        scopes.put(repositoryKey, challenged);
        return send(method, uri, requestHeaders, fetched.token().value()).response();
    }

    int cacheEntries() {
        return scopes.size() + tokens.size();
    }

    @Override
    public void close() {
        http.shutdownNow();
        timer.shutdownNow();
    }

    /** Resolves a redirect or token realm, refusing non-HTTP schemes and any step down from HTTPS. */
    static URI resolveTarget(URI from, String location) throws IOException {
        URI target;
        try {
            target = from.resolve(location);
        } catch (IllegalArgumentException e) {
            throw new UnusableResponseException("Upstream sent a malformed URL", e);
        }
        boolean secure = "https".equalsIgnoreCase(target.getScheme());
        boolean plain = "http".equalsIgnoreCase(target.getScheme()) && !"https".equalsIgnoreCase(from.getScheme());
        if (target.getHost() == null || !(secure || plain)) {
            throw new UnusableResponseException("Upstream sent an unsupported URL: " + target.getScheme() + "://" + target.getHost());
        }
        return target;
    }

    /** Sends the request, following redirects; the token goes only to the origin of {@code uri}. */
    private Answer send(String method, URI uri, Map<String, String> headers, String token)
            throws IOException, InterruptedException {
        URI target = uri;
        for (int redirects = 0; ; redirects++) {
            HttpRequest.Builder request = HttpRequest.newBuilder(target)
                    .method(method, HttpRequest.BodyPublishers.noBody());
            headers.forEach((name, value) -> {
                if (!CREDENTIAL_HEADERS.contains(name)) {
                    request.header(name, value);
                }
            });
            if (token != null && sameOrigin(uri, target)) {
                request.header("Authorization", "Bearer " + token);
            }
            HttpResponse<InputStream> response = awaitHeaders(request.build());
            String location = response.headers().firstValue("Location").orElse(null);
            if (!REDIRECTS.contains(response.statusCode()) || location == null) {
                InputStream body = new IdleTimeoutInputStream(response.body(), properties.idleReadTimeout(), timer);
                return new Answer(new UpstreamResponse(response.statusCode(), response.headers(), body), target);
            }
            response.body().close();
            if (redirects == MAX_REDIRECTS) {
                throw new UnusableResponseException("More than " + MAX_REDIRECTS + " redirects from " + uri.getHost());
            }
            target = resolveTarget(target, location);
        }
    }

    /**
     * Waits at most the idle-read timeout for the response headers. {@code HttpRequest.timeout} is not used
     * because whether it also limits the body differs between JDK releases.
     */
    private HttpResponse<InputStream> awaitHeaders(HttpRequest request) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<InputStream>> pending =
                http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        try {
            return pending.get(properties.idleReadTimeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            abandon(pending);
            throw new HttpTimeoutException("no response from " + request.uri().getHost() + " within "
                    + properties.idleReadTimeout());
        } catch (InterruptedException e) {
            abandon(pending);
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("Request to " + request.uri().getHost() + " failed", e.getCause());
        }
    }

    private static void abandon(CompletableFuture<HttpResponse<InputStream>> pending) {
        if (!pending.cancel(true) && !pending.isCompletedExceptionally()) {
            try {
                pending.join().body().close();
            } catch (IOException ignored) {
                // Nothing left to release.
            }
        }
    }

    /** The parameters of a bearer challenge from the upstream itself, or null if there is none to answer. */
    private static Map<String, String> bearerChallenge(URI uri, Answer answer) {
        if (answer.response().status() != HttpStatus.UNAUTHORIZED.value() || !sameOrigin(uri, answer.from())) {
            return null;
        }
        for (String header : answer.response().headers().allValues("WWW-Authenticate")) {
            if (header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                Map<String, String> parameters = new HashMap<>();
                Matcher matcher = CHALLENGE_PARAMETER.matcher(header);
                while (matcher.find()) {
                    parameters.put(matcher.group(1), matcher.group(2));
                }
                return parameters.containsKey("realm") ? parameters : null;
            }
        }
        return null;
    }

    private TokenAnswer fetchToken(URI challenged, Map<String, String> challenge)
            throws IOException, InterruptedException {
        URI realm = resolveTarget(challenged, challenge.get("realm"));
        List<String> query = new ArrayList<>();
        for (String name : List.of("service", "scope")) {
            if (challenge.containsKey(name)) {
                query.add(name + "=" + URLEncoder.encode(challenge.get(name), StandardCharsets.UTF_8));
            }
        }
        URI uri = query.isEmpty() ? realm
                : URI.create(realm + (realm.getRawQuery() == null ? "?" : "&") + String.join("&", query));

        Instant requested = clock.instant();
        UpstreamResponse response = send("GET", uri, Map.of(), null).response();
        int status = response.status();
        if (status == HttpStatus.UNAUTHORIZED.value() || status == HttpStatus.FORBIDDEN.value()
                || status == HttpStatus.TOO_MANY_REQUESTS.value() || status >= HttpStatus.INTERNAL_SERVER_ERROR.value()) {
            response.close();
            return new TokenAnswer(null, refusal(response));
        }
        try (response) {
            // Any other failure is not the content's status: a 404 here must not read as a missing manifest.
            if (status != HttpStatus.OK.value()) {
                throw new UnusableResponseException("Token request to " + uri.getHost() + " returned " + status);
            }
            // One window for the whole body, so that a trickling token endpoint cannot hold the request.
            byte[] answer = new MinimumProgressInputStream(response.body(), clock, Long.MAX_VALUE,
                    response.headers().firstValueAsLong("Content-Length")).readNBytes(MAX_TOKEN_BYTES);
            JsonNode body = json.readTree(answer);
            String value = body.path("token").asString("");
            if (value.isEmpty()) {
                value = body.path("access_token").asString("");
            }
            if (value.isEmpty()) {
                throw new UnusableResponseException("Token response from " + uri.getHost() + " holds no token");
            }
            if (value.chars().anyMatch(c -> c <= ' ' || c >= 0x7f)) {
                throw new UnusableResponseException("Token from " + uri.getHost() + " cannot be sent in a header");
            }
            long seconds = Math.min(body.path("expires_in").asLong(DEFAULT_TOKEN_SECONDS), MAX_TOKEN_SECONDS);
            return new TokenAnswer(new Token(value, requested.plusSeconds(seconds)), null);
        } catch (JacksonException e) {
            throw new UnusableResponseException("Token response from " + uri.getHost() + " is not usable JSON", e);
        }
    }

    static boolean sameOrigin(URI one, URI other) {
        return one.getScheme().equalsIgnoreCase(other.getScheme())
                && one.getHost().equalsIgnoreCase(other.getHost())
                && effectivePort(one) == effectivePort(other);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static UpstreamResponse refusal(UpstreamResponse response) {
        List<String> retryAfter = response.headers().allValues("Retry-After");
        HttpHeaders headers = HttpHeaders.of(
                retryAfter.isEmpty() ? Map.of() : Map.of("retry-after", retryAfter), (name, value) -> true);
        return new UpstreamResponse(response.status(), headers, InputStream.nullInputStream());
    }

    private static <V> Map<CacheKey, V> boundedCache() {
        return Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<CacheKey, V> eldest) {
                return size() > MAX_CACHE_ENTRIES;
            }
        });
    }

    private static Set<String> credentialHeaders() {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(List.of("Authorization", "Cookie", "Proxy-Authorization"));
        return names;
    }

    private record CacheKey(String upstream, String name) {
    }

    private record Token(String value, Instant expiry) {
    }

    /** Exactly one of the two is set. */
    private record TokenAnswer(Token token, UpstreamResponse refusal) {
    }

    private record Answer(UpstreamResponse response, URI from) {
    }
}
