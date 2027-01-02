package org.orchard.api.service;

import org.orchard.api.dto.CreateGroveRequest;
import org.orchard.api.event.GroveStateChangedEvent;
import org.orchard.core.RepoUrls;
import org.orchard.core.model.*;
import org.orchard.harvest.DevcontainerParser;
import org.orchard.harvest.DevfileParser;
import org.orchard.harvest.SeedSerializer;
import org.orchard.nursery.DevcontainerCliConfig;
import org.orchard.nursery.GroveProvider;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.orchard.nursery.SeedlingProvisioningException;
import org.orchard.vine.CommandRunner;
import org.orchard.vine.ShellQuote;
import org.orchard.roots.entity.FruitEntity;
import org.orchard.roots.entity.GroveEntity;
import org.orchard.roots.repository.FruitRepository;
import org.orchard.roots.repository.GroveRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.regex.Pattern;

@Service
public class GroveService {

    private static final Logger log = LoggerFactory.getLogger(GroveService.class);
    private static final ObjectMapper devcontainerMapper = JsonMapper.builder()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .build();

    private final GroveRepository groveRepository;
    private final FruitRepository fruitRepository;
    private final ProviderInstanceRegistry registry;
    private final ProviderInstanceService providerInstanceService;
    private final DevcontainerCliConfig devcontainerCliConfig;
    private final CultivatorService cultivatorService;
    private final SshPublicKeyService sshPublicKeyService;
    private final DevcontainerParser devcontainerParser;
    private final DevfileParser devfileParser;
    private final SeedSerializer seedSerializer;
    private final ApplicationEventPublisher eventPublisher;
    private final BeeService beeService;
    private final TransactionTemplate transactionTemplate;
    private final SecretInjector secretInjector;
    private final SecretService secretService;
    private final AcornService acornService;

    public GroveService(
            GroveRepository groveRepository,
            FruitRepository fruitRepository,
            ProviderInstanceRegistry registry,
            ProviderInstanceService providerInstanceService,
            DevcontainerCliConfig devcontainerCliConfig,
            CultivatorService cultivatorService,
            ApplicationEventPublisher eventPublisher,
            SshPublicKeyService sshPublicKeyService,
            BeeService beeService,
            TransactionTemplate transactionTemplate,
            SecretInjector secretInjector,
            SecretService secretService,
            AcornService acornService) {
        this.groveRepository = groveRepository;
        this.fruitRepository = fruitRepository;
        this.registry = registry;
        this.providerInstanceService = providerInstanceService;
        this.devcontainerCliConfig = devcontainerCliConfig;
        this.cultivatorService = cultivatorService;
        this.sshPublicKeyService = sshPublicKeyService;
        this.devcontainerParser = new DevcontainerParser();
        this.devfileParser = new DevfileParser();
        this.seedSerializer = new SeedSerializer();
        this.eventPublisher = eventPublisher;
        this.beeService = beeService;
        this.transactionTemplate = transactionTemplate;
        this.secretInjector = secretInjector;
        this.secretService = secretService;
        this.acornService = acornService;
    }

    @Transactional
    public Grove plantGrove(UUID cultivatorId, CreateGroveRequest request) {
        RepoUrls.requirePasswordFree(request.repositoryUrl());
        log.info("Planting grove for cultivator {} with repo {}", cultivatorId, RepoUrls.redact(request.repositoryUrl()));

        // Parse --spec up front so an invalid value fails before any rows are created.
        final SeedSpec seedSpec = SeedSpec.fromFlag(request.spec());

        cultivatorService.ensureCultivator(cultivatorId);

        String name = request.name() != null ? request.name() :
            extractRepoName(request.repositoryUrl()) + "-" + request.branch();

        Grove grove = Grove.plant(cultivatorId, name, request.repositoryUrl(), request.branch());
        grove = grove.withState(GroveState.PLANTING);
        grove = grove.withSeedSpec(seedSpec);

        ProviderInstance instance = providerInstanceService.resolveForPlant(request.provider());
        GroveProvider provider = registry.provider(instance.id());
        PlotSizes sizes = provider.sizes();
        SeedlingSpec seedlingSpec = switch (request.machineSize()) {
            case "medium" -> SeedlingSpec.of("medium", sizes.medium(), request.serialOutput());
            case "large" -> SeedlingSpec.of("large", sizes.large(), request.serialOutput());
            default -> SeedlingSpec.of("small", sizes.small(), request.serialOutput());
        };

        grove = grove.withPlot(provider.reserve(grove.id(), seedlingSpec));

        GroveEntity entity = GroveEntity.fromModel(grove);
        groveRepository.save(entity);

        // Start async provisioning after the transaction commits,
        // so the grove row exists before updateGroveState() runs
        final Grove groveToProvision = grove;
        runAfterCommit(() -> provisionGrove(groveToProvision, seedSpec));

        return grove;
    }

    void provisionGrove(Grove grove, SeedSpec seedSpec) {
        try {
            log.info("Starting provisioning for grove {}", grove.id());

            // Bake the cultivator's registered SSH public keys into a VM plot so the
            // provider's cloud-init grants them access alongside the shared trellis key.
            Plot plotToPlant = grove.plot();
            if (plotToPlant instanceof VmPlot vm) {
                List<String> registeredKeys = sshPublicKeyService.listForCultivator(grove.cultivatorId())
                    .stream()
                    .map(SshPublicKey::publicKey)
                    .toList();
                plotToPlant = vm.withAuthorizedKeys(registeredKeys);
            }

            GroveProvider provider = registry.provider(plotToPlant.providerId());
            Plot plantedPlot = provider.plantSubstrate(plotToPlant).join();
            grove = grove.withPlot(plantedPlot);
            grove = grove.withState(GroveState.GROWING);
            updateGroveState(grove);

            if (plantedPlot.state() == PlotState.BLIGHTED) {
                abandonPlant(plantedPlot);
                grove = grove.withState(GroveState.BLIGHTED);
                updateGroveState(grove);
                return;
            }

            // A VM boots asynchronously; cloud-init installs docker, git, node, devcontainer CLI, etc.
            if (plantedPlot instanceof VmPlot) {
                waitForCloudInit(provider, plantedPlot);
            }

            // The pinned devcontainer CLI must be on the host channel: cloud-init installs it on a VM;
            // a container plot uses the trellis host's.
            provider.verifyDevcontainerCli(plantedPlot, devcontainerCliConfig.version());

            CloneResult clone = cloneRepository(provider, plantedPlot, grove.cultivatorId(),
                grove.repositoryUrl(), grove.branch());
            if (clone.failureReason() != null) {
                abandonPlant(plantedPlot);
                grove = grove.withState(GroveState.BLIGHTED).withFailureReason(clone.failureReason());
                updateGroveState(grove);
                return;
            }
            grove = grove.withCommit(clone.commitSha());
            updateGroveState(grove);

            // Discover seed from the cloned repo, honoring the requested --spec precedence.
            Seed seed = discoverSeed(provider, plantedPlot, seedSpec);

            // Ensure a devcontainer.json exists in the workspace when using the devcontainer
            // path — when the repo has none, we fall back to a default Seed but devcontainer
            // up still needs the file on disk. No-op for devfile-based seeds.
            ensureWorkspaceConfig(provider, plantedPlot, seed);

            grove = provisionPrimaryFruit(provider, grove, plantedPlot, seed);

            log.info("Grove {} is now {}", grove.id(), grove.state());

        } catch (Exception e) {
            log.error("Failed to provision grove {}", grove.id(), e);
            abandonPlant(grove.plot());
            grove = grove.withState(GroveState.BLIGHTED);
            updateGroveState(grove);
        }
    }

    private void abandonPlant(Plot plot) {
        try {
            registry.provider(plot.providerId()).abandonPlant(plot);
        } catch (RuntimeException e) {
            log.warn("Could not abandon the plant of plot {}", plot.id(), e);
        }
    }

    /**
     * Provisions the primary fruit for a grove. Dispatches on the concrete {@link Seed} type:
     *
     * <ul>
     *   <li>{@link DevcontainerSeed} — uses the devcontainer CLI path (or legacy docker path
     *       when the feature flag is off). Compose-mode is handled transparently by the CLI.</li>
     *   <li>{@link DevfileSeed} — runs the container directly from the image declared in the
     *       devfile {@code container} component. The devcontainer CLI is not involved.</li>
     * </ul>
     */
    private Grove provisionPrimaryFruit(GroveProvider provider, Grove grove, Plot plot, Seed seed) {
        String serviceName = switch (seed) {
            case DevcontainerSeed dc -> dc.dockerComposeFile() != null ? dc.service() : null;
            case DevfileSeed ignored -> null;
            default -> null;
        };

        Fruit fruit = Fruit.bud(grove.id(), plot.id(), seed, serviceName);
        grove = grove.withFruit(fruit);
        saveFruits(grove.fruits());
        updateGroveState(grove);

        Fruit grownFruit = provider.growFruit(plot, fruit).join();
        grove = grove.withFruit(grownFruit);
        saveFruits(grove.fruits());
        if (grove.plot() instanceof ContainerPlot container && grownFruit.remoteUser() != null) {
            grove = grove.withPlot(container.withRemoteUser(grownFruit.remoteUser()));
        }

        if (grownFruit.state() == FruitState.RIPE) {
            try {
                secretInjector.inject(provider, grove, grownFruit);
                acornService.start(provider, grove, grownFruit);
                grove = grove.withState(GroveState.FLOURISHING);
            } catch (RuntimeException e) {
                log.error("Grove {} could not receive its secrets or start acorn: {}", grove.id(), e.getMessage(), e);
                grove = grove.withState(GroveState.BLIGHTED);
            }
        } else {
            grove = grove.withState(GroveState.BLIGHTED);
        }

        updateGroveState(grove);
        return grove;
    }

    /** Terminal classification of a {@code cloud-init status} snapshot. */
    enum CloudInitStatus { IN_PROGRESS, DONE, FAILED }

    /**
     * Classifies a raw {@code cloud-init status} line (e.g. {@code "status: running"}).
     *
     * <p>Only an explicit terminal-and-healthy state is reported as {@link CloudInitStatus#DONE};
     * an errored cloud-init is reported as {@link CloudInitStatus#FAILED} rather than mistaken for
     * completion, and an empty/unreadable snapshot stays {@link CloudInitStatus#IN_PROGRESS}. The
     * previous {@code contains("done") || contains("not available")} check masked failures and an
     * unanswerable status, surfacing them downstream as a confusing
     * {@code devcontainer: command not found} (issue #113).
     *
     * <p>{@code "degraded done"} (cloud-init finished with recoverable errors) counts as DONE — the
     * authoritative check is {@link GroveProvider#verifyDevcontainerCli}, which directly probes
     * the CLI rather than trusting cloud-init's self-report.
     */
    static CloudInitStatus classifyCloudInitStatus(String raw) {
        String state = raw == null ? "" : raw.trim();
        int colon = state.indexOf(':');
        if (colon >= 0 && state.regionMatches(true, 0, "status", 0, "status".length())) {
            state = state.substring(colon + 1).trim();
        }
        state = state.toLowerCase(java.util.Locale.ROOT);

        if ("error".equals(state)) {
            return CloudInitStatus.FAILED;
        }
        if (state.isEmpty() || "running".equals(state) || "not run".equals(state)) {
            return CloudInitStatus.IN_PROGRESS;
        }
        // "done", "degraded done", "disabled" — cloud-init is no longer working.
        return CloudInitStatus.DONE;
    }

    private void waitForCloudInit(GroveProvider provider, Plot plot) {
        log.info("Waiting for cloud-init to complete on plot {}", plot.id());
        CommandRunner ssh = provider.host(plot);
        int maxAttempts = 60; // up to ~5 minutes
        for (int i = 0; i < maxAttempts; i++) {
            try {
                // `|| true` keeps the snapshot readable even when cloud-init reports a non-zero
                // (error/degraded) exit, which CommandRunner would otherwise raise — we classify the
                // state ourselves so a failed cloud-init is never mistaken for completion.
                String raw = ssh.execute("cloud-init status 2>/dev/null || true").trim();
                CloudInitStatus status = classifyCloudInitStatus(raw);
                if (status == CloudInitStatus.FAILED) {
                    throw new SeedlingProvisioningException(
                        "cloud-init failed on plot " + plot.id()
                            + " — provisioning cannot continue. Last 40 lines of "
                            + "/var/log/cloud-init-output.log:\n" + cloudInitLogTail(ssh));
                }
                if (status == CloudInitStatus.DONE) {
                    log.info("Cloud-init finished on plot {} ({})", plot.id(), raw);
                    return;
                }
                log.debug("Cloud-init still running on plot {}: {}", plot.id(), raw);
            } catch (IOException e) {
                log.debug("Cloud-init check failed on plot {}: {}", plot.id(), e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.warn("Timeout waiting for cloud-init on plot {} after {} attempts", plot.id(), maxAttempts);
    }

    /** Best-effort tail of the remote cloud-init log, for diagnosing a failed boot. */
    private String cloudInitLogTail(CommandRunner ssh) {
        try {
            return ssh.execute("sudo tail -n 40 /var/log/cloud-init-output.log 2>/dev/null || true").trim();
        } catch (IOException e) {
            return "(unable to read cloud-init log: " + e.getMessage() + ")";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "(interrupted reading cloud-init log)";
        }
    }

    /** Remote transports a container grove may clone over; its host is the trellis machine itself. */
    private static final Pattern CONTAINER_REPO_URL = Pattern.compile(
        "(?i)(https?|ssh)://.+|[A-Za-z0-9._-]+@[^/:\\s]+:.+");

    private static final String GITHUB_TOKEN = "GITHUB_TOKEN";
    private static final long CLONE_TIMEOUT_SECONDS = 600;

    /** Git run without the host user's configuration, credential helpers, hooks or prompts. */
    private static final String LOCKED_DOWN_GIT_PREFIX = "env GIT_TERMINAL_PROMPT=0 GIT_CONFIG_GLOBAL=/dev/null "
        + "GIT_CONFIG_NOSYSTEM=1 git -c core.hooksPath=/dev/null";
    private static final String LOCKED_DOWN_GIT = LOCKED_DOWN_GIT_PREFIX + " -c credential.helper=";

    /** Answers git's credential request for https github.com only, with the token from ORCHARD_GIT_TOKEN. */
    static final String CREDENTIAL_HELPER =
        "!f(){ p=; h=; while IFS= read -r l && [ -n \"$l\" ]; do case \"$l\" in protocol=*) p=${l#protocol=};; host=*) h=${l#host=};; esac; done; "
            + "[ \"$1\" = get ] && [ \"$p\" = https ] && [ \"$h\" = github.com ] || return 1; "
            + "echo username=x-access-token; echo \"password=$ORCHARD_GIT_TOKEN\"; }; f";

    /** Reads the token from stdin, so argv carries only the variable's name. */
    private static final String READ_TOKEN = "IFS= read -r ORCHARD_GIT_TOKEN; export ORCHARD_GIT_TOKEN; ";

    /** Outcome of a clone: the checked-out commit, or the grove error code when it failed. */
    private record CloneResult(String commitSha, FailureReason failureReason) {
    }

    private static boolean isGithubHttps(String repoUrl) {
        try {
            URI uri = URI.create(repoUrl);
            return "https".equalsIgnoreCase(uri.getScheme()) && "github.com".equalsIgnoreCase(uri.getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The clone command; with a token, git reads it from stdin and the helper names only the variable. */
    static String cloneCommand(String git, String branch, String repoUrl, String workspace,
                               boolean container, boolean withToken) {
        String clone = " clone --branch %s --depth 1 -- %s %s".formatted(
            ShellQuote.quote(branch), ShellQuote.quote(repoUrl), ShellQuote.quote(workspace));
        if (!withToken) {
            return (container ? LOCKED_DOWN_GIT : git) + clone;
        }
        String helper = " -c credential.helper=" + ShellQuote.quote(CREDENTIAL_HELPER);
        return READ_TOKEN + (container ? LOCKED_DOWN_GIT_PREFIX : git) + helper + clone;
    }

    /** The token as stdin for {@link #cloneCommand}; null when there is no token. */
    static byte[] cloneStdin(String token) {
        if (token == null) {
            return null;
        }
        String t = token;
        if (t.endsWith("\r\n")) {
            t = t.substring(0, t.length() - 2);
        } else if (t.endsWith("\n")) {
            t = t.substring(0, t.length() - 1);
        }
        if (t.indexOf('\n') >= 0 || t.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("clone token must not contain a line break");
        }
        return (t + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private CloneResult cloneRepository(GroveProvider provider, Plot plot, UUID cultivatorId,
                                        String repoUrl, String branch) {
        String safeUrl = RepoUrls.redact(repoUrl);
        boolean container = plot instanceof ContainerPlot;
        if (container && !CONTAINER_REPO_URL.matcher(repoUrl).matches()) {
            throw new IllegalArgumentException("unsupported repository URL for a container grove: " + safeUrl);
        }
        String git = container ? LOCKED_DOWN_GIT : "git";
        log.info("Cloning {} branch {} to plot {}", safeUrl, branch, plot.id());
        try {
            byte[] stdin = null;
            if (isGithubHttps(repoUrl)) {
                byte[] token = secretService.resolve(cultivatorId, List.of(GITHUB_TOKEN)).get(GITHUB_TOKEN);
                if (token != null) {
                    try {
                        stdin = cloneStdin(new String(token, StandardCharsets.UTF_8));
                    } catch (IllegalArgumentException e) {
                        log.error("Stored {} for cultivator {} is not usable as a clone token", GITHUB_TOKEN, cultivatorId);
                        return new CloneResult(null, FailureReason.GROVE_CLONE_TOKEN_INVALID);
                    }
                }
            }
            CommandRunner host = provider.host(plot);
            String ws = provider.workspacePath(plot);
            String command = cloneCommand(git, branch, repoUrl, ws, container, stdin != null);
            if (stdin != null) {
                host.execute(command, stdin, CLONE_TIMEOUT_SECONDS);
            } else {
                host.execute(command, CLONE_TIMEOUT_SECONDS);
            }
            String commitSha = host.execute(git + " -C " + ShellQuote.quote(ws) + " rev-parse HEAD").trim();
            log.info("Repository cloned, commit: {}", commitSha);
            return new CloneResult(commitSha, null);
        } catch (IOException e) {
            log.error("Failed to clone repository {} to plot {}: {}", safeUrl, plot.id(), RepoUrls.redact(e.getMessage()));
            return new CloneResult(null, FailureReason.fromCloneStderr(e.getMessage()));
        } catch (InterruptedException e) {
            log.error("Interrupted cloning repository {} to plot {}", safeUrl, plot.id());
            Thread.currentThread().interrupt();
            return new CloneResult(null, FailureReason.GROVE_CLONE_FAILED);
        }
    }

    /** Standard workspace-relative locations for a devcontainer config, in precedence order. */
    private static final List<String> DEVCONTAINER_PATHS = List.of(
        ".devcontainer/devcontainer.json",
        ".devcontainer.json");

    /** Standard workspace-relative locations for a devfile, in precedence order. */
    private static final List<String> DEVFILE_PATHS = List.of(
        "devfile.yaml",
        "devfile.yml",
        ".devfile.yaml",
        ".devfile.yml");

    /** Shared defaults for a synthesized seed when a repo ships no workspace config. */
    private static final String DEFAULT_SEED_NAME = "orchard-workspace";
    private static final String DEFAULT_SEED_IMAGE = DevcontainerSeed.DEFAULT_IMAGE;
    private static final List<String> DEFAULT_SEED_PORTS = List.of("8080", "3000");

    private Seed discoverSeed(GroveProvider provider, Plot plot, SeedSpec spec) {
        CommandRunner host = provider.host(plot);
        String ws = provider.workspacePath(plot);
        return resolveSeed(spec, rel -> host.readFile(ws + "/" + rel), devcontainerParser, devfileParser);
    }

    /**
     * Resolves the {@link Seed} for a cloned workspace — the precedence rule when a repo ships
     * both a {@code devcontainer.json} and a {@code devfile.yaml}:
     *
     * <ul>
     *   <li>{@link SeedSpec#AUTO} — devcontainer.json wins; devfile.yaml is the fallback; then a default seed.</li>
     *   <li>{@link SeedSpec#DEVCONTAINER} — devcontainer.json only; a default devcontainer seed when absent.</li>
     *   <li>{@link SeedSpec#DEVFILE} — devfile.yaml only; a default devfile seed when absent.</li>
     * </ul>
     *
     * <p>Reader-injected so the rules are unit-testable without a live plot; the reader receives
     * workspace-relative paths.
     */
    static Seed resolveSeed(SeedSpec spec,
                            Function<String, Optional<String>> reader,
                            DevcontainerParser devcontainerParser,
                            DevfileParser devfileParser) {
        if (spec != SeedSpec.DEVFILE) {
            Optional<DevcontainerSeed> parsed = readFirst(DEVCONTAINER_PATHS, reader, devcontainerParser::parseJson);
            if (parsed.isPresent()) {
                return parsed.get();
            }
        }
        if (spec != SeedSpec.DEVCONTAINER) {
            Optional<DevfileSeed> parsed = readFirst(DEVFILE_PATHS, reader, devfileParser::parseYaml);
            if (parsed.isPresent()) {
                return parsed.get();
            }
        }

        // Nothing discovered — synthesize a default seed of the requested kind.
        if (spec == SeedSpec.DEVFILE) {
            log.info("No devfile found (spec=devfile); using default devfile seed");
            return defaultDevfileSeed();
        }
        log.info("No devcontainer.json or devfile found; using default devcontainer seed");
        return defaultDevcontainerSeed();
    }

    /** Reads the first present, non-blank, parseable file from {@code paths}. */
    private static <T extends Seed> Optional<T> readFirst(
            List<String> paths,
            Function<String, Optional<String>> reader,
            Function<String, Optional<T>> parser) {
        for (String path : paths) {
            Optional<String> content = reader.apply(path);
            if (content.isPresent() && !content.get().isBlank()) {
                Optional<T> parsed = parser.apply(content.get());
                if (parsed.isPresent()) {
                    log.info("Found and parsed workspace config at {}", path);
                    return parsed;
                }
                // Present but unparseable — warn so a broken config isn't indistinguishable
                // from an absent one when we fall through to a default seed.
                log.warn("Found workspace config at {} but could not parse it; skipping", path);
            }
        }
        return Optional.empty();
    }

    private static DevcontainerSeed defaultDevcontainerSeed() {
        return Seed.devcontainer()
            .name(DEFAULT_SEED_NAME)
            .image(DEFAULT_SEED_IMAGE)
            .forwardPorts(DEFAULT_SEED_PORTS)
            .build();
    }

    private static DevfileSeed defaultDevfileSeed() {
        return Seed.devfile()
            .name(DEFAULT_SEED_NAME)
            .componentName(DEFAULT_SEED_NAME)
            .image(DEFAULT_SEED_IMAGE)
            .forwardPorts(DEFAULT_SEED_PORTS)
            .build();
    }

    /**
     * Ensures the workspace on the plot has the configuration file it needs to start.
     *
     * <ul>
     *   <li>{@link DevcontainerSeed} — writes {@code <workspace>/.devcontainer/devcontainer.json}
     *       if not already present, so that {@code devcontainer up} doesn't fail with
     *       "Config not found".</li>
     *   <li>{@link DevfileSeed} — no-op; the devfile is already on disk (we discovered it from
     *       the cloned repo), and the docker-direct grow path doesn't need a config file.</li>
     * </ul>
     */
    private void ensureWorkspaceConfig(GroveProvider provider, Plot plot, Seed seed) {
        switch (seed) {
            case DevcontainerSeed dc -> ensureDevcontainerConfig(provider, plot, dc);
            case DevfileSeed ignored -> log.debug(
                "Devfile-based seed — skipping devcontainer.json write on plot {}", plot.id());
            default -> log.warn("Unknown seed type {} — skipping workspace config write", seed.getClass().getSimpleName());
        }
    }

    /**
     * Ensures the workspace on the plot has a devcontainer.json. If the cloned repo has
     * {@code .devcontainer/devcontainer.json} or {@code .devcontainer.json}, this is a no-op.
     * Otherwise it serialises the given Seed to the former, so that
     * {@code devcontainer up --workspace-folder <workspace>} does not fail with "Config not found".
     */
    private void ensureDevcontainerConfig(GroveProvider provider, Plot plot, DevcontainerSeed seed) {
        CommandRunner host = provider.host(plot);
        String configPath = ShellQuote.quote(provider.workspacePath(plot) + "/.devcontainer/devcontainer.json");
        String rootConfigPath = ShellQuote.quote(provider.workspacePath(plot) + "/.devcontainer.json");
        String configDir = ShellQuote.quote(provider.workspacePath(plot) + "/.devcontainer");
        try {
            if (host.execute("test -f " + configPath + " || test -f " + rootConfigPath + " && echo yes || echo no")
                    .trim().equals("yes")) {
                return;
            }
            log.info("Writing devcontainer.json to workspace on plot {} from seed", plot.id());

            ObjectNode root = devcontainerMapper.createObjectNode();
            if (seed.image() != null) {
                root.put("image", seed.image());
            }
            if (!seed.forwardPorts().isEmpty()) {
                ArrayNode ports = root.putArray("forwardPorts");
                for (String port : seed.forwardPorts()) {
                    try { ports.add(Integer.parseInt(port)); }
                    catch (NumberFormatException e) { ports.add(port); }
                }
            }
            if (!seed.features().isEmpty()) {
                root.set("features", devcontainerMapper.valueToTree(seed.features()));
            }
            if (!seed.containerEnv().isEmpty()) {
                root.set("containerEnv", devcontainerMapper.valueToTree(seed.containerEnv()));
            }

            String json = devcontainerMapper.writeValueAsString(root);
            String b64 = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
            host.execute("mkdir -p " + configDir + " && echo " + ShellQuote.quote(b64)
                + " | base64 -d > " + configPath);
        } catch (IOException | InterruptedException e) {
            log.warn("Failed to ensure devcontainer.json on plot {}", plot.id(), e);
        }
    }

    @Transactional
    public void updateGroveState(Grove grove) {
        try {
            GroveState previousState = groveRepository.findById(grove.id())
                .map(GroveEntity::getState)
                .orElse(null);

            GroveEntity entity = GroveEntity.fromModel(grove);
            groveRepository.save(entity);

            if (previousState != null) {
                publishStateChange(grove, previousState);
            }
        } catch (Exception e) {
            log.error("Failed to update grove state", e);
        }
    }

    @Transactional
    public void saveFruits(List<Fruit> fruits) {
        if (fruits == null || fruits.isEmpty()) {
            return;
        }
        List<FruitEntity> entities = fruits.stream()
            .map(FruitEntity::fromModel)
            .toList();
        fruitRepository.saveAll(entities);
    }

    public Optional<Grove> getGrove(UUID groveId) {
        return groveRepository.findById(groveId)
            .map(this::entityToModel);
    }

    public List<Grove> getGrovesForCultivator(UUID cultivatorId) {
        return getGrovesForCultivator(cultivatorId, false);
    }

    public List<Grove> getGrovesForCultivator(UUID cultivatorId, boolean all) {
        var entities = all
            ? groveRepository.findByCultivatorId(cultivatorId)
            : groveRepository.findByCultivatorIdAndStateNotIn(cultivatorId, List.of(GroveState.CLEARED));
        return entities.stream()
            .map(this::entityToModel)
            .toList();
    }

    @Transactional
    public void clearGrove(UUID groveId) {
        groveRepository.findById(groveId).ifPresent(entity -> {
            GroveState state = entity.getState();
            if (state == GroveState.CLEARING) {
                log.warn("Cannot clear grove {} in state {} — teardown already in flight", groveId, state);
                return;
            }
            if (state == GroveState.CLEARED) {
                log.warn("Cannot clear grove {} in state {}", groveId, state);
                return;
            }
            // Everything else stays clearable on purpose: ORPHANED is the retry path, and a grove
            // stuck in PREPARING/PLANTING/GROWING must still be removable. Returns void and the
            // controller always answers 204, so this guard's only effect is the warn above.
            log.info("Clearing grove {}", groveId);
            entity.setState(GroveState.CLEARING);
            groveRepository.save(entity);

            Grove grove = entityToModel(entity);
            runAfterCommit(() -> tearDownAndRecord(groveId, grove, entity));
        });
    }

    /**
     * Tears down a grove's substrate, then records the outcome.
     *
     * <p>The substrate is released before the fruit rows are deleted, so a failure leaves the
     * records naming the leaked resource and the grove becomes {@link GroveState#ORPHANED}.
     *
     * <p>Package-private so tests can drive it directly; production enters via
     * {@code afterCommit} → {@code runAsync}, which no test can reach.
     */
    void tearDownAndRecord(UUID groveId, Grove grove, GroveEntity entity) {
        // The grove is being cleared: its acorn secret dies with it, whatever happens below.
        acornService.revoke(groveId);

        // Phase 1 — release the substrate. A failure here may have left a resource behind, so
        // every record is retained and the grove is marked ORPHANED.
        try {
            if (grove.plot() != null) {
                GroveProvider provider = registry.provider(grove.plot().providerId());
                compostFruitsIfReachable(groveId, grove, provider);
                log.info("Uprooting plot {} for grove {}", grove.plot().id(), groveId);
                provider.uproot(grove.plot()).join();
            }
        } catch (Exception e) {
            log.error("Substrate teardown failed for grove {} — marking ORPHANED and retaining "
                + "records; operator action required", groveId, e);
            entity.setState(GroveState.ORPHANED);
            groveRepository.save(entity);
            return;
        }

        // Phase 2 — the substrate is gone, so a failure here must not report ORPHANED: that
        // would send an operator hunting a resource that no longer exists. In-process only — if
        // the save() below is what fails, the row keeps CLEARING and the reconciler marks it
        // ORPHANED at the next startup instead.
        try {
            entity.setState(GroveState.CLEARED);
            if (grove.plot() != null) {
                entity.setPlot(grove.plot().withState(PlotState.WITHERED));
            }
            groveRepository.save(entity);
            fruitRepository.deleteAllById(grove.fruits() == null ? List.of()
                : grove.fruits().stream().map(Fruit::id).toList());
            log.info("Grove {} reached {}", groveId, GroveState.CLEARED);
        } catch (Exception e) {
            log.error("Grove {} substrate was released but bookkeeping failed; state or fruit rows "
                + "may be stale. The substrate is NOT leaked.", groveId, e);
        }
    }

    /** Best-effort container cleanup, gated on provider inspection. */
    private void compostFruitsIfReachable(UUID groveId, Grove grove, GroveProvider provider) {
        if (grove.fruits() == null || grove.fruits().stream().noneMatch(f -> f.containerId() != null)) {
            return;
        }
        try {
            if (provider.inspect(grove.plot()).join().state() != PlotState.ROOTED) {
                log.info("Plot not running for grove {} — skipping container cleanup", groveId);
                return;
            }
        } catch (Exception e) {
            log.warn("Inspecting plot for grove {} failed — skipping container cleanup", groveId, e);
            return;
        }
        for (Fruit fruit : grove.fruits()) {
            if (fruit.containerId() != null) {
                log.info("Composting fruit {} for grove {}", fruit.id(), groveId);
                try {
                    provider.compostFruit(grove.plot(), fruit).join();
                } catch (Exception e) {
                    log.warn("Composting fruit {} for grove {} failed — continuing", fruit.id(), groveId, e);
                }
            }
        }
    }

    /**
     * Stops a grove without destroying it: the grove becomes {@link GroveState#DORMANT} at once,
     * then its fruits are picked and its plot powered off, keeping disk and containers. Allowed
     * from {@link GroveState#GROWING}, {@link GroveState#FLOURISHING}, or {@link GroveState#BLIGHTED}
     * with a {@link PlotState#ROOTED} plot, or with a {@link PlotState#DORMANT} one that
     * {@link GroveProvider#dormantMayHoldCompute}. That last plot is persisted {@code ROOTED} until
     * it is released, so a start cannot run against the release.
     *
     * @throws IllegalStateException if the grove cannot be stopped in its current state
     */
    @Transactional
    public Optional<Grove> stopGrove(UUID groveId) {
        return groveRepository.findById(groveId).map(entity -> {
            GroveState state = entity.getState();
            Plot plot = entity.plot();
            boolean running = state == GroveState.GROWING || state == GroveState.FLOURISHING;
            boolean blightedButRooted = state == GroveState.BLIGHTED && plot.state() == PlotState.ROOTED;
            boolean blightedHoldingCompute = state == GroveState.BLIGHTED && plot.state() == PlotState.DORMANT
                && registry.provider(plot.providerId()).dormantMayHoldCompute();
            if (!running && !blightedButRooted && !blightedHoldingCompute) {
                throw refusal("stop", groveId, state, plot);
            }

            log.info("Stopping grove {}", groveId);
            Plot accepted = blightedHoldingCompute ? plot.withState(PlotState.ROOTED) : plot;
            Grove grove = transitionNow(entity, accepted, GroveState.DORMANT, "stop").withPlot(accepted);
            beeService.hibernateAll(groveId);
            runAfterCommit(() -> completeStop(grove));
            return grove;
        });
    }

    /**
     * Starts a stopped grove on the same plot: powers it on and starts the same containers,
     * walking {@link GroveState#PLANTING} → {@link GroveState#GROWING} →
     * {@link GroveState#FLOURISHING}. Allowed only while the plot is {@link PlotState#DORMANT}
     * and the grove is {@link GroveState#DORMANT} or {@link GroveState#BLIGHTED}.
     *
     * @throws IllegalStateException if the grove cannot be started in its current state
     */
    @Transactional
    public Optional<Grove> startGrove(UUID groveId) {
        return groveRepository.findById(groveId).map(entity -> {
            GroveState state = entity.getState();
            Plot plot = entity.plot();
            boolean stopped = state == GroveState.DORMANT || state == GroveState.BLIGHTED;
            if (!stopped || plot.state() != PlotState.DORMANT) {
                throw refusal("start", groveId, state, plot);
            }

            log.info("Starting grove {}", groveId);
            Grove grove = transitionNow(entity, plot, GroveState.PLANTING, "start");
            runAfterCommit(() -> completeStart(grove));
            return grove;
        });
    }

    private static void runAfterCommit(Runnable task) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                CompletableFuture.runAsync(task);
            }
        });
    }

    private static IllegalStateException refusal(String action, UUID groveId, GroveState state, Plot plot) {
        return new IllegalStateException("Cannot %s grove %s: grove is %s and its plot is %s"
            .formatted(action, groveId, state, plot.state()));
    }

    /**
     * Moves the grove from the state the request observed, conditionally, so that of two
     * concurrent requests only one proceeds and the other is refused.
     */
    private Grove transitionNow(GroveEntity entity, Plot plot, GroveState next, String action) {
        GroveState observed = entity.getState();
        int rows = groveRepository.transitionIfState(
            entity.getId(), observed, next, GroveEntity.serializePlot(plot));
        if (rows != 1) {
            throw refusal(action, entity.getId(), observed, plot);
        }
        Grove grove = entityToModel(entity).withState(next);
        publishStateChange(grove, observed);
        return grove;
    }

    /**
     * The async half of {@link #stopGrove}. Package-private so tests can drive it directly.
     * A plot that already inspects {@link PlotState#DORMANT} has no fruit to pick; it is
     * powered off only if {@link GroveProvider#dormantMayHoldCompute}, then recorded. Any failure
     * leaves the grove {@link GroveState#BLIGHTED} with its plot as last persisted, still
     * {@link PlotState#ROOTED}, so stop can be retried.
     */
    void completeStop(Grove grove) {
        Grove current = grove;
        try {
            GroveProvider provider = registry.provider(grove.plot().providerId());
            Plot inspected = inspectQuietly(provider, current.plot());
            if (inspected != null && inspected.state() == PlotState.DORMANT) {
                Plot off = inspected;
                if (provider.dormantMayHoldCompute()) {
                    if (!advance(grove.id(), GroveState.DORMANT, current)) {
                        return;
                    }
                    off = provider.dormant(inspected).join();
                }
                if (advance(grove.id(), GroveState.DORMANT, current.withPlot(off))) {
                    log.info("Grove {} is DORMANT; its plot was already powered off", grove.id());
                }
                return;
            }
            for (Fruit fruit : current.fruits()) {
                if (fruit.containerId() != null) {
                    current = current.withFruit(provider.pickFruit(current.plot(), fruit).join());
                }
            }
            if (!advance(grove.id(), GroveState.DORMANT, current)) {
                return;
            }
            current = current.withPlot(provider.dormant(current.plot()).join());
            if (advance(grove.id(), GroveState.DORMANT, current)) {
                log.info("Grove {} is DORMANT", grove.id());
            }
        } catch (Exception e) {
            log.error("Stopping grove {} failed — marking BLIGHTED", grove.id(), e);
            blight(GroveState.DORMANT, current);
        }
    }

    /**
     * The async half of {@link #startGrove}. Package-private so tests can drive it directly.
     * Any failure leaves the grove {@link GroveState#BLIGHTED} with its plot as last known:
     * {@link PlotState#DORMANT} if watering failed (start again), {@link PlotState#ROOTED} if
     * ripening failed (stop again). A grove with no fruit, or a fruit without a container, has no
     * workspace to start and fails the same way rather than reaching FLOURISHING.
     */
    void completeStart(Grove grove) {
        Grove current = grove;
        GroveState expected = GroveState.PLANTING;
        try {
            GroveProvider provider = registry.provider(grove.plot().providerId());
            current = current.withPlot(provider.water(current.plot()).join()).withState(GroveState.GROWING);
            if (!advance(grove.id(), expected, current)) {
                return;
            }
            expected = GroveState.GROWING;
            if (current.fruits().isEmpty() || current.fruits().stream().anyMatch(f -> f.containerId() == null)) {
                throw new IllegalStateException("grove " + grove.id() + " has no container to start");
            }
            for (Fruit fruit : current.fruits()) {
                Fruit ripened = provider.ripenFruit(current.plot(), fruit).join();
                if (ripened.state() != FruitState.RIPE) {
                    throw new IllegalStateException("fruit " + fruit.id() + " ended " + ripened.state());
                }
                current = current.withFruit(ripened);
                if (!advance(grove.id(), expected, current)) {
                    return;
                }
                secretInjector.inject(provider, current, ripened);
                acornService.start(provider, current, ripened);
            }
            current = current.withState(GroveState.FLOURISHING);
            if (advance(grove.id(), expected, current)) {
                log.info("Grove {} is FLOURISHING", grove.id());
            }
        } catch (Exception e) {
            log.error("Starting grove {} failed — marking BLIGHTED", grove.id(), e);
            blight(expected, current);
        }
    }

    private Plot inspectQuietly(GroveProvider provider, Plot plot) {
        try {
            return provider.inspect(plot).join();
        } catch (Exception e) {
            log.warn("Inspecting plot {} failed — assuming it may still be running", plot.id(), e);
            return null;
        }
    }

    private void blight(GroveState expected, Grove current) {
        try {
            advance(current.id(), expected, current.withState(GroveState.BLIGHTED));
        } catch (Exception e) {
            log.error("Could not mark grove {} BLIGHTED", current.id(), e);
        }
    }

    /**
     * Writes {@code next} only if the grove is still in {@code expected}, together with its fruit
     * rows, in one transaction. Returns false when the grove has moved on (e.g. a clear landed),
     * in which case nothing is written and the caller abandons.
     */
    private boolean advance(UUID groveId, GroveState expected, Grove next) {
        boolean applied = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            int rows = groveRepository.transitionIfState(
                groveId, expected, next.state(), GroveEntity.serializePlot(next.plot()));
            if (rows != 1) {
                return false;
            }
            saveFruits(next.fruits());
            publishStateChange(next, expected);
            return true;
        }));
        if (!applied) {
            log.info("Grove {} is no longer {} — abandoning its move to {}", groveId, expected, next.state());
        }
        return applied;
    }

    private void publishStateChange(Grove grove, GroveState previous) {
        if (previous == grove.state()) {
            return;
        }
        eventPublisher.publishEvent(GroveStateChangedEvent.of(
            grove.id(), grove.cultivatorId(), grove.name(), previous, grove.state()));
        log.info("Published state change event for grove {}: {} -> {}", grove.id(), previous, grove.state());
    }

    private Grove entityToModel(GroveEntity entity) {
        List<Fruit> fruits = fruitRepository.findByGroveId(entity.getId())
            .stream()
            .map(FruitEntity::toModel)
            .toList();

        return new Grove(
            entity.getId(),
            entity.getCultivatorId(),
            entity.getName(),
            entity.getRepositoryUrl(),
            entity.getBranch(),
            entity.getCommitSha(),
            entity.getState(),
            entity.getSeedSpec() != null ? entity.getSeedSpec() : SeedSpec.AUTO,
            entity.plot(),
            fruits,
            entity.getPlantedAt(),
            entity.getLastAccessedAt(),
            entity.getFailureReason() == null ? null : FailureReason.valueOf(entity.getFailureReason())
        );
    }

    private String extractRepoName(String repoUrl) {
        String name = repoUrl;
        if (name.endsWith(".git")) {
            name = name.substring(0, name.length() - 4);
        }
        int lastSlash = name.lastIndexOf('/');
        if (lastSlash >= 0) {
            name = name.substring(lastSlash + 1);
        }
        return name;
    }
}
