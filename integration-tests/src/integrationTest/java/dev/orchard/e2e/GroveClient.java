package dev.orchard.e2e;

import dev.orchard.api.dto.BeeResponse;
import dev.orchard.api.dto.CreateBeeRequest;
import dev.orchard.api.dto.CreateGroveRequest;
import dev.orchard.api.dto.GroveResponse;
import dev.orchard.api.dto.ProviderInstanceResponse;
import dev.orchard.api.service.GroveFileInstaller;
import dev.orchard.api.service.GroveService;
import dev.orchard.core.model.BeeState;
import dev.orchard.core.model.BeeType;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.Plot;
import dev.orchard.core.model.PlotState;
import dev.orchard.nursery.DevcontainerCli;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.trellis.config.GatewayAddress;
import dev.orchard.vine.ShellQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.orchard.e2e.E2ETestConstants.E2E_SECRET_NAME;
import static dev.orchard.e2e.E2ETestConstants.GROVE_CLEARED_TIMEOUT;
import static dev.orchard.e2e.E2ETestConstants.GROVE_DORMANT_TIMEOUT;
import static dev.orchard.e2e.E2ETestConstants.GROVE_FLOURISHING_TIMEOUT;
import static dev.orchard.e2e.E2ETestConstants.POLL_INTERVAL;
import static dev.orchard.e2e.E2ETestConstants.TEST_REPO_BRANCH;
import static dev.orchard.e2e.E2ETestConstants.TEST_REPO_URL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.awaitility.Awaitility.await;

final class GroveClient {

    private static final Logger log = LoggerFactory.getLogger(GroveClient.class);

    private final RestTemplate restTemplate = new RestTemplate();
    private final String baseUrl;

    GroveClient(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    UUID plant() {
        return plant(null);
    }

    UUID plant(String provider) {
        var request = new CreateGroveRequest(TEST_REPO_URL, TEST_REPO_BRANCH, null, "small", null, null, provider);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        ResponseEntity<GroveResponse> response = restTemplate.exchange(
            baseUrl + "/api/groves", HttpMethod.POST, new HttpEntity<>(request, headers), GroveResponse.class);

        assertThat(response.getStatusCode()).as("plant: status").isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).as("plant: body").isNotNull();
        assertThat(response.getBody().id()).as("plant: grove id").isNotNull();
        assertThat(response.getBody().state()).as("plant: initial state")
            .isIn(GroveState.PREPARING, GroveState.PLANTING);
        return response.getBody().id();
    }

    ProviderInstanceResponse provider(String name) {
        ResponseEntity<List<ProviderInstanceResponse>> response = restTemplate.exchange(
            baseUrl + "/api/nursery/providers", HttpMethod.GET, null,
            new ParameterizedTypeReference<List<ProviderInstanceResponse>>() {});
        assertThat(response.getStatusCode()).as("list providers: status").isEqualTo(HttpStatus.OK);
        return response.getBody().stream()
            .filter(instance -> name.equals(instance.name()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no provider instance named " + name));
    }

    ProviderInstanceResponse createProvider(String name, String type, Map<String, Object> config) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<ProviderInstanceResponse> response = restTemplate.exchange(
            baseUrl + "/api/nursery/providers", HttpMethod.POST,
            new HttpEntity<>(Map.of("name", name, "type", type, "config", config), headers),
            ProviderInstanceResponse.class);
        assertThat(response.getStatusCode()).as("create provider %s: status", name).isEqualTo(HttpStatus.CREATED);
        return response.getBody();
    }

    void registerSshKey(String name, String publicKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Void> response = restTemplate.exchange(baseUrl + "/api/ssh-keys", HttpMethod.POST,
            new HttpEntity<>(Map.of("name", name, "publicKey", publicKey), headers), Void.class);
        assertThat(response.getStatusCode()).as("register ssh key: status").isEqualTo(HttpStatus.CREATED);
    }

    void updateProvider(ProviderInstanceResponse current, Map<String, Object> config) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = Map.of("name", current.name(), "type", current.type(), "config", config);
        ResponseEntity<ProviderInstanceResponse> response = restTemplate.exchange(
            baseUrl + "/api/nursery/providers/" + current.id(), HttpMethod.PUT,
            new HttpEntity<>(body, headers), ProviderInstanceResponse.class);
        assertThat(response.getStatusCode()).as("update provider %s: status", current.name())
            .isEqualTo(HttpStatus.OK);
    }

    void configureQemuForE2e() {
        var qemu = provider("qemu-local");
        updateProvider(qemu, QemuInstanceConfig.e2e(qemu.config()));
    }

    ProviderInstanceResponse configureContainer(Path workspaceRoot) {
        var container = provider("container");
        Map<String, Object> config = new LinkedHashMap<>(container.config());
        config.put("workspaceRoot", workspaceRoot.toString());
        updateProvider(container, config);
        return container;
    }

    GroveResponse get(UUID groveId) {
        try {
            return restTemplate.getForEntity(baseUrl + "/api/groves/" + groveId, GroveResponse.class).getBody();
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
                return null;
            }
            throw e;
        }
    }

    GroveResponse awaitFlourishing(UUID groveId, String step) {
        GroveResponse resp = awaitRooted(groveId, step);
        assertThat(resp.plot().sshPort()).as("%s: ssh port", step).isBetween(49200, 49299);
        return resp;
    }

    GroveResponse awaitRooted(UUID groveId, String step) {
        await()
            .atMost(GROVE_FLOURISHING_TIMEOUT)
            .pollInterval(POLL_INTERVAL)
            .failFast(() -> assertThat(stateOf(get(groveId)))
                .as("%s: grove %s blighted while waiting for FLOURISHING", step, groveId)
                .isNotEqualTo(GroveState.BLIGHTED))
            .untilAsserted(() -> assertThat(stateOf(get(groveId)))
                .as("%s: waiting for FLOURISHING", step)
                .isEqualTo(GroveState.FLOURISHING));

        GroveResponse resp = get(groveId);
        assertThat(resp.plot()).as("%s: plot", step).isNotNull();
        assertThat(resp.plot().state()).as("%s: plot state", step).isEqualTo(PlotState.ROOTED);
        return resp;
    }

    void stopAndAwaitDormant(UUID groveId) {
        ResponseEntity<GroveResponse> response = restTemplate.postForEntity(
            baseUrl + "/api/groves/" + groveId + "/actions/stop", null, GroveResponse.class);
        assertThat(response.getStatusCode()).as("stop: status").isEqualTo(HttpStatus.OK);

        await()
            .atMost(GROVE_DORMANT_TIMEOUT)
            .pollInterval(POLL_INTERVAL)
            .untilAsserted(() -> assertStopped(groveId, GroveState.DORMANT, "stop"));
    }

    void assertStopped(UUID groveId, GroveState expected, String step) {
        GroveResponse resp = get(groveId);
        assertThat(stateOf(resp)).as("%s: grove state", step).isEqualTo(expected);
        assertThat(resp.plot().state()).as("%s: plot state", step).isEqualTo(PlotState.DORMANT);
    }

    void start(UUID groveId) {
        ResponseEntity<GroveResponse> response = restTemplate.postForEntity(
            baseUrl + "/api/groves/" + groveId + "/actions/start", null, GroveResponse.class);
        assertThat(response.getStatusCode()).as("start: status").isEqualTo(HttpStatus.OK);
    }

    void clearAndAwaitCleared(UUID groveId) {
        ResponseEntity<Void> response = restTemplate.exchange(
            baseUrl + "/api/groves/" + groveId, HttpMethod.DELETE, null, Void.class);
        assertThat(response.getStatusCode()).as("clear: status").isEqualTo(HttpStatus.NO_CONTENT);

        // Await a terminal state rather than CLEARED alone: ORPHANED is terminal too (#228), and
        // waiting only for CLEARED would burn the full timeout instead of failing with this message.
        await()
            .atMost(GROVE_CLEARED_TIMEOUT)
            .pollInterval(POLL_INTERVAL)
            .untilAsserted(() -> assertThat(stateOf(get(groveId)))
                .as("Waiting for teardown to reach a terminal state")
                .isIn(GroveState.CLEARED, GroveState.ORPHANED));

        assertThat(get(groveId).state())
            .as("clear: teardown reached a terminal state but it was ORPHANED, not CLEARED")
            .isEqualTo(GroveState.CLEARED);
    }

    void clearQuietly(UUID groveId) {
        try {
            GroveResponse resp = get(groveId);
            if (resp == null || isTerminal(resp.state())) {
                return;
            }
            restTemplate.delete(baseUrl + "/api/groves/" + groveId);
            await()
                .atMost(GROVE_CLEARED_TIMEOUT)
                .pollInterval(POLL_INTERVAL)
                .ignoreExceptions()
                .until(() -> {
                    GroveResponse r = get(groveId);
                    return r == null || isTerminal(r.state());
                });
        } catch (Exception e) {
            // Best effort; killStrayVmsAndScratch reaps any VM left behind
        }
    }

    void putSecret(String name, String value) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Void> response = restTemplate.exchange(baseUrl + "/api/secrets/" + name, HttpMethod.PUT,
            new HttpEntity<>(Map.of("value", value), headers), Void.class);
        assertThat(response.getStatusCode()).as("put secret %s: status", name)
            .isIn(HttpStatus.CREATED, HttpStatus.OK);
    }

    void deleteSecret(String name) {
        ResponseEntity<Void> response = restTemplate.exchange(
            baseUrl + "/api/secrets/" + name, HttpMethod.DELETE, null, Void.class);
        assertThat(response.getStatusCode()).as("delete secret %s: status", name).isEqualTo(HttpStatus.NO_CONTENT);
    }

    void deleteSecretQuietly(String name) {
        try {
            restTemplate.delete(baseUrl + "/api/secrets/" + name);
        } catch (Exception e) {
            // Best effort
        }
    }

    /** A grove's primary fruit as persisted, with the provider and plot that host it. */
    record PrimaryFruit(GroveProvider provider, Plot plot, UUID fruitId, String containerId) {

        static PrimaryFruit of(GroveService groveService, ProviderInstanceRegistry providers, UUID groveId) {
            Grove grove = groveService.getGrove(groveId).orElseThrow();
            Fruit fruit = grove.fruits().getFirst();
            assertThat(fruit.remoteUser()).as("fruit remote user").isNotBlank();
            return new PrimaryFruit(providers.provider(grove.plot().providerId()), grove.plot(), fruit.id(),
                fruit.containerId());
        }
    }

    /** Runs {@code command} inside the fruit through {@code devcontainer exec}, as trellis does. */
    static String runInFruit(DevcontainerCli cli, PrimaryFruit fruit, String command) throws Exception {
        return cli.exec(fruit.provider().execTarget(fruit.plot()), fruit.fruitId(), command).trim();
    }

    static String fruitLoginEnv(DevcontainerCli cli, PrimaryFruit fruit, String name) throws Exception {
        return runInFruit(cli, fruit, "sh -lc 'printf %s \"$" + name + "\"'");
    }

    static void assertSecretDelivered(DevcontainerCli cli, PrimaryFruit fruit, String name, String value, String step)
        throws Exception {
        assertThat(fruitLoginEnv(cli, fruit, name)).as("%s: fruit login shell sees %s", step, name)
            .isEqualTo(value);
        assertThat(runInFruit(cli, fruit, "printf %s \"${" + name + "-}\""))
            .as("%s: a non-login exec gets no value from the CLI's command line", step).isEmpty();
        if ("yes".equals(runInFruit(cli, fruit, "command -v zsh >/dev/null 2>&1 && echo yes || echo no"))) {
            assertThat(runInFruit(cli, fruit, "zsh -lc 'printf %s \"$" + name + "\"'"))
                .as("%s: fruit zsh login shell sees %s", step, name).isEqualTo(value);
        } else {
            log.warn("{}: zsh is absent from the fruit; skipping the zsh login-shell check", step);
        }
        String group = runInFruit(cli, fruit, "id -gn");
        assertThat(runInFruit(cli, fruit, "stat -c '%U %G %a' " + GroveFileInstaller.FRUIT_SECRETS_PATH))
            .as("%s: fruit secrets file ownership", step).isEqualTo("root " + group + " 440");
        String diff = fruit.provider().host(fruit.plot()).execute(
            fruit.provider().execTarget(fruit.plot()).runtime().cli() + " diff " + ShellQuote.quote(fruit.containerId()));
        assertThat(diff).as("%s: container layer holds the hook but not the secrets file", step)
            .contains("orchard-secrets.sh")
            .doesNotContain("secrets.env");
    }

    /** Text checks only: neither e2e suite starts a gateway, so this does not prove the gateway route works. */
    static void assertGatewaySshConfig(TestRestTemplate rest, GatewayAddress gateway, UUID groveId) {
        ResponseEntity<String> response = rest.getForEntity("/api/groves/" + groveId + "/ssh-config", String.class);

        assertThat(response.getStatusCode()).as("ssh-config: status").isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).as("ssh-config: body")
            .contains("Host orchard-")
            .contains("Port " + gateway.sshPort())
            .contains("User " + groveId);
    }

    /** Hatches an OpenCode bee in the fruit, checks that its server answers, and smokes it. */
    static void smokeBee(TestRestTemplate rest, GroveProvider provider, Plot plot, UUID groveId, String secret)
        throws Exception {
        assumeThat(hasCurl(provider, plot)).as("fruit has curl, which bee provisioning needs").isTrue();

        ResponseEntity<BeeResponse> hatched = rest.postForEntity(
            "/api/groves/" + groveId + "/bees", new CreateBeeRequest(BeeType.OPENCODE, null, null),
            BeeResponse.class);
        assertThat(hatched.getStatusCode()).as("bee: hatch status").isEqualTo(HttpStatus.ACCEPTED);
        UUID beeId = hatched.getBody().id();

        await().atMost(GROVE_DORMANT_TIMEOUT).pollInterval(POLL_INTERVAL)
            .untilAsserted(() -> assertThat(beeState(rest, groveId, beeId)).as("bee: hatched")
                .isIn(BeeState.HIBERNATING, BeeState.BUZZING));
        await().atMost(GROVE_DORMANT_TIMEOUT).pollInterval(POLL_INTERVAL)
            .untilAsserted(() -> assertThat(beeState(rest, groveId, beeId)).as("bee: buzzing")
                .isEqualTo(BeeState.BUZZING));
        String beeLog = provider.vine(plot).commands().execute("cat /tmp/opencode.log || true");
        assertThat(provider.vine(plot).commands().execute(
            "curl -sS -o /dev/null -w '%{http_code}' --max-time 5 http://127.0.0.1:4096/").trim())
            .as("bee: opencode server answers inside the fruit; log: %s", beeLog).matches("\\d{3}");
        String pid = rest.getForObject("/api/groves/" + groveId + "/bees/" + beeId, BeeResponse.class)
            .processId();
        assertThat(pid).as("bee: process id").matches("\\d+");
        assertThat(provider.vine(plot).commands().execute("cat /proc/" + pid + "/environ | tr '\\0' '\\n'").lines())
            .as("bee: environment carries the secret").contains(E2E_SECRET_NAME + "=" + secret);

        ResponseEntity<BeeResponse> smoked = rest.postForEntity(
            "/api/groves/" + groveId + "/bees/" + beeId + "/actions/smoke", null, BeeResponse.class);
        assertThat(smoked.getStatusCode()).as("bee: smoke status").isEqualTo(HttpStatus.OK);
        assertThat(smoked.getBody().state()).as("bee: smoked").isEqualTo(BeeState.SMOKED);
    }

    private static BeeState beeState(TestRestTemplate rest, UUID groveId, UUID beeId) {
        return rest.getForObject("/api/groves/" + groveId + "/bees/" + beeId, BeeResponse.class).state();
    }

    private static boolean hasCurl(GroveProvider provider, Plot plot) throws InterruptedException {
        try {
            provider.vine(plot).commands().execute("command -v curl");
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static String runOnSeedling(int sshPort, String command) throws Exception {
        return runOnSeedling(sshPort, command, null);
    }

    static String runOnSeedling(int sshPort, String command, byte[] stdin) throws Exception {
        Path privateKey = Path.of(System.getProperty("orchard.ssh.key-path",
            System.getProperty("user.home") + "/.ssh/orchard_ed25519"));

        ProcessBuilder pb = new ProcessBuilder(
            "ssh",
            "-o", "StrictHostKeyChecking=no",
            "-o", "UserKnownHostsFile=/dev/null",
            "-o", "LogLevel=ERROR",
            "-o", "ConnectTimeout=10",
            "-i", privateKey.toString(),
            "-p", String.valueOf(sshPort),
            "cultivator@127.0.0.1",
            command
        );
        pb.redirectErrorStream(true);

        Process process = pb.start();
        try (OutputStream in = process.getOutputStream()) {
            if (stdin != null) {
                in.write(stdin);
            }
        }
        String output;
        try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            output = reader.lines().reduce("", (a, b) -> a + "\n" + b).trim();
        }
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);

        assertThat(finished).as("ssh %s: should complete within 30 seconds", command).isTrue();
        assertThat(process.exitValue()).as("ssh %s: exit code (output: %s)", command, output).isZero();
        return output;
    }

    static void killStrayVmsAndScratch() {
        try {
            new ProcessBuilder("pkill", "-f", "qemu-system.*orchard-e2e")
                .redirectErrorStream(true)
                .start()
                .waitFor(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            // Best effort
        }

        try {
            Path e2eDir = Path.of("/tmp/orchard-e2e");
            if (Files.exists(e2eDir)) {
                try (var paths = Files.walk(e2eDir)) {
                    paths.sorted(Comparator.reverseOrder())
                        .forEach(path -> {
                            try { Files.deleteIfExists(path); } catch (Exception ignored) {}
                        });
                }
            }
        } catch (Exception e) {
            // Best effort
        }
    }

    private static GroveState stateOf(GroveResponse resp) {
        return resp == null ? null : resp.state();
    }

    private static boolean isTerminal(GroveState state) {
        return state == GroveState.CLEARED || state == GroveState.ORPHANED;
    }
}
