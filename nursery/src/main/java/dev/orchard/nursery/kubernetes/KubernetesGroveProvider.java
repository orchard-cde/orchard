package dev.orchard.nursery.kubernetes;

import com.google.gson.JsonParseException;
import dev.orchard.core.model.ContainerRuntime;
import dev.orchard.core.model.ContainerSpec;
import dev.orchard.core.model.DevcontainerSeed;
import dev.orchard.core.model.DevfileSeed;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.FruitState;
import dev.orchard.core.model.LifecycleCommand;
import dev.orchard.core.model.Plot;
import dev.orchard.core.model.PlotState;
import dev.orchard.core.model.PodPlot;
import dev.orchard.core.model.ProviderType;
import dev.orchard.core.model.RouteConnectionDetails;
import dev.orchard.core.model.Seed;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.harvest.DevcontainerParser;
import dev.orchard.nursery.AbstractGroveProvider;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.FruitGrower;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ContainerExec;
import dev.orchard.vine.ContainerVine;
import dev.orchard.vine.KubernetesClients;
import dev.orchard.vine.KubernetesRetry;
import dev.orchard.vine.PodCommandRunner;
import dev.orchard.vine.PodExec;
import dev.orchard.vine.PodRef;
import dev.orchard.vine.ShellQuote;
import dev.orchard.vine.Vine;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.apis.CoreV1Api;
import io.kubernetes.client.openapi.models.V1ContainerStateTerminated;
import io.kubernetes.client.openapi.models.V1ContainerStateWaiting;
import io.kubernetes.client.openapi.models.V1ContainerStatus;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1Pod;
import io.kubernetes.client.openapi.models.V1PodCondition;
import io.kubernetes.client.openapi.models.V1Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Grove provider whose substrate is a pod that is itself the dev container, on a volume that holds its
 * whole filesystem. A plant builds the image in a build pod with the devcontainer CLI, unpacks it onto
 * the volume from a second pod, and starts the grove pod on it; the pod's manifest is kept on the volume's
 * claim, so starting a stopped grove needs nothing else. A pod is a {@link PodPlot}; commands reach it
 * over the Kubernetes exec API.
 */
public class KubernetesGroveProvider extends AbstractGroveProvider<PodPlot, PodRef> {

    private static final Logger log = LoggerFactory.getLogger(KubernetesGroveProvider.class);

    private static final String POD_ANNOTATION = "orchard.dev/grove-pod";
    private static final String BUILD_SUFFIX = "-build";
    private static final String UNPACK_SUFFIX = "-unpack";
    private static final String SCRIPTS = "/tmp/orchard";
    private static final String INSTALLED = "/v/rootfs/.orchard/";
    /** How often the claim is read and replaced before a conflict is given up on. */
    private static final int RECORD_ATTEMPTS = 5;
    private static final int ARCHIVE_PORT = 8080;
    private static final int TOKEN_BYTES = 32;
    /** Of a repository's file read into this process; {@code read.sh} sends one byte more. */
    private static final int MAX_CONFIG_BYTES = 1 << 20;

    /** The hooks run once, at plant, in order. */
    private static final List<PodDevcontainer.Hook> PLANT_HOOKS = List.of(PodDevcontainer.Hook.ON_CREATE,
        PodDevcontainer.Hook.UPDATE_CONTENT, PodDevcontainer.Hook.POST_CREATE);

    private static final Duration READY_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration DELETE_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
    private static final Duration CLOSE_DRAIN_LIMIT = Duration.ofMinutes(10);

    private static final long FILE_TIMEOUT_SECONDS = 60;
    private static final long SETUP_TIMEOUT_SECONDS = 900;
    /** Builds, transfers and lifecycle commands; the build and unpack pods live no longer than this. */
    private static final long LONG_TIMEOUT_SECONDS = 3600;

    private final KubernetesConfig config;
    private final DevcontainerCliConfig devcontainerCli;
    private final ApiClient client;
    private final CoreV1Api api;
    private final SecureRandom random = new SecureRandom();

    /** The provider owns {@code client} and closes it. */
    public KubernetesGroveProvider(UUID id, String name, KubernetesConfig config,
                                   DevcontainerCliConfig devcontainerCli, FruitGrower fruitGrower, ApiClient client) {
        super(id, name, PodPlot.class, Executors.newVirtualThreadPerTaskExecutor(), fruitGrower);
        this.config = config;
        this.devcontainerCli = devcontainerCli;
        this.client = client;
        this.api = new CoreV1Api(client);
    }

    /** What {@code build.sh} prints. */
    private record Build(String label, List<String> env, String user, List<String> entrypoint,
                         List<String> entrypointAndCmd, String imageSha256, String workspaceSha256) {

        PodDevcontainer.ImageConfig image() {
            return new PodDevcontainer.ImageConfig(env, user, entrypointAndCmd);
        }
    }

    /** What {@code unpack.sh} prints. */
    private record Unpacked(List<String> rootDirs) {
    }

    @Override
    public ProviderType type() {
        return ProviderType.KUBERNETES;
    }

    @Override
    public boolean isAvailable() {
        for (String namespace : List.of(config.namespace(), config.buildNamespace())) {
            try {
                KubernetesRetry.send(() -> api.listNamespacedPod(namespace).limit(1).execute(), true);
            } catch (ApiException | RuntimeException e) {
                log.debug("Cannot list pods in namespace {}", namespace, e);
                return false;
            }
        }
        return true;
    }

    @Override
    protected PodPlot draft(UUID groveId, SeedlingSpec spec) {
        UUID id = UUID.randomUUID();
        return new PodPlot(id, groveId, id(), null, PlotState.GERMINATING, Instant.now(), null,
            Path.of(GrovePodSpec.WORKSPACE_ROOT, id.toString()),
            new ContainerSpec(spec.cpuCores(), spec.memoryMb()), null,
            config.namespace(), "grove-" + id, spec.diskGb());
    }

    @Override
    protected PodRef launch(PodPlot plot) throws Exception {
        return explainingRefusals(() -> {
            KubernetesRetry.send(() -> api.createNamespacedPersistentVolumeClaim(plot.namespace(),
                GrovePodSpec.claim(plot, config.storageClass())).execute(), false);
            startPod(plot, GrovePodSpec.buildPod(plot, config));
            CommandRunner builder = runner(buildRef(plot));
            runScript(builder, "setup-builder.sh", null, SETUP_TIMEOUT_SECONDS, devcontainerCli.version());
            builder.execute("mkdir -p " + ShellQuote.quote(workspacePathFor(plot)));
            return refOf(plot);
        });
    }

    @Override
    protected PodPlot ready(PodPlot plot, PodRef pod) {
        return new PodPlot(plot.id(), plot.groveId(), plot.providerId(), pod.name(), plot.state(),
            plot.plantedAt(), plot.readyAt(), plot.workspacePath(), plot.spec(), plot.remoteUser(),
            plot.namespace(), plot.podName(), plot.diskGb());
    }

    @Override
    protected Vine vineFor(PodPlot plot) {
        return new ContainerVine(plot, runner(refOf(plot)));
    }

    @Override
    protected CommandRunner hostFor(PodPlot plot) {
        return new PodCommandRunner(() -> new PodExec(client, hostPod(plot)));
    }

    /** The grove pod, or the build pod while there is no grove pod yet. */
    private PodRef hostPod(PodPlot plot) throws IOException {
        try {
            return pod(plot) != null ? refOf(plot) : buildRef(plot);
        } catch (ApiException e) {
            throw new IOException("Cannot look up pod " + plot.namespace() + "/" + plot.podName()
                + ": " + describe(e), e);
        }
    }

    /** None: the pod is the fruit. */
    @Override
    protected ContainerRuntime runtime(PodPlot plot) {
        return null;
    }

    @Override
    protected String workspacePathFor(PodPlot plot) {
        return plot.workspacePath().toString();
    }

    /** Deletes the build pod, which {@link #growFruit} would otherwise have deleted. */
    @Override
    public void abandonPlant(Plot plot) {
        deleteQuietly(buildRef(narrow(plot)));
    }

    /**
     * Builds the seed's image, unpacks it onto the volume and starts the grove pod on it, then runs the
     * lifecycle commands. Any failure returns the fruit {@link FruitState#ROTTED} and leaves no pod.
     */
    @Override
    public CompletableFuture<Fruit> growFruit(Plot plot, Fruit fruit) {
        PodPlot pod = narrow(plot);
        return CompletableFuture.supplyAsync(() -> {
            try {
                return explainingRefusals(() -> grow(pod, fruit));
            } catch (Exception | StackOverflowError | OutOfMemoryError e) {
                // A repository's config can bring on either error, and its pods must still go.
                log.error("Failed to grow fruit {} on plot {}", fruit.id(), pod.id(), e);
                for (PodRef ref : List.of(buildRef(pod), unpackRef(pod), refOf(pod))) {
                    logEviction(ref);
                    deleteQuietly(ref);
                }
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                return fruit.withState(FruitState.ROTTED);
            }
        }, executor);
    }

    private Fruit grow(PodPlot plot, Fruit fruit) throws Exception {
        String workspace = workspacePathFor(plot);
        CommandRunner builder = runner(buildRef(plot));
        Build build;
        PodDevcontainer devcontainer;
        // The user a grove's commands are recorded to run as; container groves record none for a devfile.
        String remoteUser;
        switch (fruit.seed()) {
            case DevfileSeed seed -> {
                build = buildDevfile(builder, workspace, seed);
                devcontainer = PodDevcontainer.devfile(build.image(), build.entrypoint(), seed);
                remoteUser = null;
            }
            case DevcontainerSeed seed -> {
                if (seed.initializeCommand() != null) {
                    initialize(builder, workspace, seed.initializeCommand());
                }
                DevcontainerSeed grown = seed;
                if (seed.dockerComposeFile() == null) {
                    build = buildAsConfigured(plot, builder, workspace, seed);
                } else {
                    Optional<Build> composed = buildComposeService(plot, builder, workspace, seed);
                    if (composed.isPresent()) {
                        build = composed.get();
                    } else {
                        // As for a devcontainer.json that cannot be parsed: the default stands in for all of it.
                        grown = Seed.devcontainer().image(DevcontainerSeed.DEFAULT_IMAGE).build();
                        build = buildImage(builder, workspace, grown.image());
                    }
                }
                devcontainer = PodDevcontainer.resolve(build.label(), build.image(), grown, plot.id().toString(),
                    "/workspaces/" + plot.id());
                remoteUser = devcontainer.remoteUser();
            }
            default -> throw new IllegalArgumentException("unknown seed " + fruit.seed().getClass());
        }
        devcontainer.ignored().forEach(what -> ignoring(plot, what));
        List<String> rootDirs = unpack(plot, builder, build, devcontainer);
        deletePod(buildRef(plot));
        deletePod(unpackRef(plot));

        V1Pod grovePod = GrovePodSpec.grovePod(plot, devcontainer, rootDirs);
        recordPod(plot, grovePod);
        startPod(plot, grovePod);

        CommandRunner grove = runner(refOf(plot));
        trustWorkspace(grove, devcontainer.workspaceFolder());
        for (var hook : PLANT_HOOKS) {
            if (!devcontainer.hooks(hook).isEmpty()) {
                grove.execute(runHook(hook), LONG_TIMEOUT_SECONDS);
            }
        }
        grove.execute(runHook(PodDevcontainer.Hook.POST_START), LONG_TIMEOUT_SECONDS);
        return fruit.withContainerDetails(plot.namespace() + "/" + plot.podName(), List.of())
            .withRemoteEnv(devcontainer.workspaceFolder(), remoteUser)
            .withState(FruitState.RIPE);
    }

    private static void ignoring(PodPlot plot, String what) {
        log.warn("Ignoring {} for plot {}: not supported on Kubernetes groves", what, plot.id());
    }

    /** Builds with the config the CLI finds in {@code workspace}. */
    private Build build(CommandRunner builder, String workspace, String... sourceAndConfig)
            throws IOException, InterruptedException {
        List<String> arguments = new ArrayList<>(List.of(workspace, "/out"));
        arguments.addAll(List.of(sourceAndConfig));
        return JsonMapper.shared().readValue(runScript(builder, "build.sh", null, LONG_TIMEOUT_SECONDS,
            arguments.toArray(String[]::new)), Build.class);
    }

    /** Runs {@code preStart} and builds the devfile's image, with a config kept outside the workspace. */
    private Build buildDevfile(CommandRunner builder, String workspace, DevfileSeed seed)
            throws IOException, InterruptedException {
        if (seed.image() == null || seed.image().isBlank()) {
            throw new IllegalArgumentException("the devfile's container component has no image");
        }
        if (seed.preStartCommand() != null) {
            initialize(builder, workspace, seed.preStartCommand());
        }
        return buildImage(builder, workspace, seed.image());
    }

    /** Builds {@code image} alone, from a config kept outside the workspace. */
    private Build buildImage(CommandRunner builder, String workspace, String image)
            throws IOException, InterruptedException {
        upload(builder, "devcontainer.json", JsonMapper.shared().writeValueAsBytes(Map.of("image", image)));
        return build(builder, workspace, workspace, SCRIPTS + "/devcontainer.json");
    }

    /**
     * Builds with the workspace's own config, or, when its {@code build.options} ask for more than the build
     * pod gives, from a copy of the workspace whose config is without them.
     */
    private Build buildAsConfigured(PodPlot plot, CommandRunner builder, String workspace, DevcontainerSeed seed)
            throws IOException, InterruptedException {
        Set<String> dropped = new LinkedHashSet<>();
        List<String> options = PodDevcontainer.buildOptions(seed.buildOptions(), dropped);
        if (dropped.isEmpty()) {
            return build(builder, workspace);
        }
        dropped.forEach(what -> ignoring(plot, what));
        Config found = findConfig(builder, workspace, parsed -> !parsed.buildOptions().isEmpty());
        Path source = copyWorkspace(builder, workspace);
        place(builder, source, found.path(), new DevcontainerParser().withBuildOptions(found.content(), options));
        return build(builder, workspace, source.toString(), source.resolve(found.path()).toString());
    }

    /** A devcontainer.json of the workspace, by its path in it. */
    private record Config(Path path, String content) {
    }

    /**
     * The first devcontainer.json that is {@code wanted}. Trellis writes a config beside a repository's
     * .devcontainer.json, so the first one there is may not be it.
     */
    private Config findConfig(CommandRunner builder, String workspace, Predicate<DevcontainerSeed> wanted) {
        DevcontainerParser parser = new DevcontainerParser();
        for (String name : List.of(".devcontainer/devcontainer.json", ".devcontainer.json")) {
            Optional<String> content = read(builder, workspace, Path.of(workspace, name));
            if (content.flatMap(parser::parseJson).filter(wanted).isPresent()) {
                return new Config(Path.of(name), content.get());
            }
        }
        throw new IllegalStateException("cannot read the workspace's devcontainer.json again");
    }

    /** A copy of the workspace to build from with a rewritten config, which the user never sees. */
    private Path copyWorkspace(CommandRunner builder, String workspace) throws IOException, InterruptedException {
        builder.execute("rm -rf " + SCRIPTS + "/src && mkdir -p " + SCRIPTS + "/src && cp -a "
            + ShellQuote.quote(workspace) + " " + SCRIPTS + "/src/", LONG_TIMEOUT_SECONDS);
        return Path.of(SCRIPTS, "src").resolve(Path.of(workspace).getFileName());
    }

    /**
     * Builds the image of the compose service devcontainer.json names, as a single container: from a copy of
     * the workspace whose config has the service's image or build in place of compose. Empty when compose
     * rejects the project or the service has nothing to run.
     */
    private Optional<Build> buildComposeService(PodPlot plot, CommandRunner builder, String workspace,
                                                DevcontainerSeed seed) throws IOException, InterruptedException {
        Path root = Path.of(workspace);
        Config found = findConfig(builder, workspace, parsed -> parsed.dockerComposeFile() != null);
        Path directory = root.resolve(found.path()).getParent();
        ComposeService service = composeService(plot, builder, workspace, directory, seed).orElse(null);
        if (service == null) {
            return Optional.empty();
        }
        String name = seed.service();
        ignoring(plot, "everything of the compose project but the image or build of service " + name);

        ComposeService.Build build = service.build();
        if (build != null && !build.isWithin(root)) {
            ignoring(plot, "the build of compose service " + name
                + " (its context is not a directory, or it reaches outside the workspace)");
            build = null;
        }
        if (build == null && service.image() == null) {
            log.warn("Compose service {} has nothing to run for plot {}; growing the default image", name, plot.id());
            return Optional.empty();
        }

        Path source = copyWorkspace(builder, workspace);
        Map<String, Object> replacement;
        if (build == null) {
            replacement = Map.of("image", service.image());
        } else {
            Path context = Path.of(build.context());
            Path dockerfile = build.dockerfile(context);
            if (build.dockerfileInline() != null) {
                dockerfile = directory.resolve("orchard-inline.Dockerfile");
                place(builder, source, root.relativize(dockerfile), build.dockerfileInline());
            }
            Map<String, Object> options = new LinkedHashMap<>();
            options.put("context", relative(directory, context));
            options.put("dockerfile", relative(directory, dockerfile));
            if (build.target() != null) {
                options.put("target", build.target());
            }
            if (!build.args().isEmpty()) {
                options.put("args", build.args());
            }
            replacement = Map.of("build", options);
        }
        place(builder, source, found.path(), new DevcontainerParser().withoutCompose(found.content(), replacement));
        return Optional.of(build(builder, workspace, source.toString(), source.resolve(found.path()).toString()));
    }

    /** The service as compose resolves it, over several files, {@code include} and {@code extends}. */
    private Optional<ComposeService> composeService(PodPlot plot, CommandRunner builder, String workspace,
                                                    Path directory, DevcontainerSeed seed)
            throws IOException, InterruptedException {
        if (seed.service() == null || seed.service().isBlank()) {
            log.warn("devcontainer.json names no compose service for plot {}; growing the default image", plot.id());
            return Optional.empty();
        }
        List<String> arguments = new ArrayList<>(List.of(seed.service()));
        seed.dockerComposeFiles().forEach(file -> arguments.add(
            directory.resolve(file.replace("${localWorkspaceFolder}", workspace)).normalize().toString()));
        String output = runScript(builder, "compose.sh", null, SETUP_TIMEOUT_SECONDS,
            arguments.toArray(String[]::new));
        if (!output.startsWith("{")) {
            log.warn("Compose rejects the project of plot {}; growing the default image: {}", plot.id(),
                output.strip());
            return Optional.empty();
        }
        Optional<ComposeService> service = ComposeService.read(output, seed.service());
        if (service.isEmpty()) {
            log.warn("The compose project of plot {} has no service {}; growing the default image", plot.id(),
                seed.service());
        }
        return service;
    }

    private static String relative(Path from, Path to) {
        String path = from.relativize(to).toString();
        return path.isEmpty() ? "." : path;
    }

    private Optional<String> read(CommandRunner pod, String workspace, Path file) {
        try {
            String content = runScript(pod, "read.sh", null, FILE_TIMEOUT_SECONDS, workspace, file.toString());
            if (content.getBytes(StandardCharsets.UTF_8).length > MAX_CONFIG_BYTES) {
                throw new IllegalArgumentException(file + " is larger than 1 MiB");
            }
            return content.isEmpty() ? Optional.empty() : Optional.of(content);
        } catch (IOException e) {
            log.warn("Cannot read {}", file, e);
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CompletionException(e);
        }
    }

    private void place(CommandRunner pod, Path copy, Path file, String content)
            throws IOException, InterruptedException {
        runScript(pod, "place.sh", content.getBytes(StandardCharsets.UTF_8), FILE_TIMEOUT_SECONDS,
            copy.toString(), file.toString());
    }

    /** Runs {@code initializeCommand} or a devfile's {@code preStart} where the workspace is cloned, as the CLI does on its host. */
    private void initialize(CommandRunner builder, String workspace, LifecycleCommand command)
            throws IOException, InterruptedException {
        StringBuilder script = new StringBuilder("cd ").append(ShellQuote.quote(workspace))
            .append(" || exit\n");
        // A subshell each, so that one step's cd or exit leaves the others alone.
        PodDevcontainer.commandLines(command)
            .forEach(line -> script.append("(\n").append(line).append("\n) || exit\n"));
        String path = upload(builder, "initialize", script.toString().getBytes(StandardCharsets.UTF_8));
        builder.execute(logged(path, ShellQuote.quote(SCRIPTS + "/initialize.log")), LONG_TIMEOUT_SECONDS);
    }

    /** The command that runs a hook's script, written to the volume at plant. */
    private static String runHook(PodDevcontainer.Hook hook) {
        String script = "/.orchard/" + fileName(hook);
        return logged(script, script + ".log");
    }

    /**
     * Runs a script with its output in a file, not on the exec: a process the script leaves running would
     * hold the exec's output open, and the exec does not end before that does. What a failing script
     * wrote last goes to standard error.
     */
    private static String logged(String script, String log) {
        return "sh " + script + " >" + log + " 2>&1 </dev/null || { status=$?; tail -c 65536 " + log
            + " >&2; exit $status; }";
    }

    /** Unpacks the built image and the workspace onto the volume and returns the image's top-level directories. */
    private List<String> unpack(PodPlot plot, CommandRunner builder, Build build, PodDevcontainer devcontainer)
            throws ApiException, IOException, InterruptedException {
        startPod(plot, GrovePodSpec.unpackPod(plot, config));
        CommandRunner unpacker = runner(unpackRef(plot));
        runScript(unpacker, "setup-unpacker.sh", null, SETUP_TIMEOUT_SECONDS);

        byte[] secret = new byte[TOKEN_BYTES];
        random.nextBytes(secret);
        byte[] token = HexFormat.of().formatHex(secret).getBytes(StandardCharsets.US_ASCII);
        runScript(builder, "serve.sh", token, FILE_TIMEOUT_SECONDS, "/out");
        String address = read(buildRef(plot)).getStatus().getPodIP();
        String host = address.contains(":") ? "[" + address + "]" : address;
        runScript(unpacker, "fetch.sh", token, LONG_TIMEOUT_SECONDS, "http://" + host + ":" + ARCHIVE_PORT,
            build.imageSha256(), build.workspaceSha256());

        List<String> arguments = new ArrayList<>(List.of(devcontainer.remoteUser(), devcontainer.containerUser()));
        devcontainer.volumeMounts().forEach(mount -> arguments.add(mount.target()));
        Unpacked unpacked = JsonMapper.shared().readValue(runScript(unpacker, "unpack.sh", null,
            LONG_TIMEOUT_SECONDS, arguments.toArray(String[]::new)), Unpacked.class);

        write(unpacker, INSTALLED + "enter", "755", script("enter.sh"));
        write(unpacker, INSTALLED + "defaults", "644", defaults(devcontainer).getBytes(StandardCharsets.UTF_8));
        // Run from the volume, so that the commands are not arguments of an exec.
        for (var hook : PodDevcontainer.Hook.values()) {
            // ripenFruit runs post-start without knowing whether there are any commands.
            if (hook == PodDevcontainer.Hook.POST_START || !devcontainer.hooks(hook).isEmpty()) {
                write(unpacker, INSTALLED + fileName(hook), "644",
                    hookScript(devcontainer.hooks(hook)).getBytes(StandardCharsets.UTF_8));
            }
        }
        return unpacked.rootDirs();
    }

    /** The name of the hook's script under {@code /.orchard}. */
    private static String fileName(PodDevcontainer.Hook hook) {
        return switch (hook) {
            case ON_CREATE -> "on-create";
            case UPDATE_CONTENT -> "update-content";
            case POST_CREATE -> "post-create";
            case POST_START -> "post-start";
        };
    }

    /** What {@code /.orchard/enter} reads. */
    private static String defaults(PodDevcontainer devcontainer) {
        StringBuilder defaults = new StringBuilder()
            .append("orchard_user=").append(ShellQuote.quote(devcontainer.remoteUser())).append('\n')
            .append("orchard_workdir=").append(ShellQuote.quote(devcontainer.workspaceFolder())).append('\n')
            // The ':' keeps the body from being empty, which is a syntax error.
            .append("orchard_remote_env() {\n:\n");
        // Each value is already a whole shell word.
        devcontainer.remoteEnv().forEach((name, word) ->
            defaults.append("export ").append(name).append('=').append(word).append('\n'));
        devcontainer.unsetEnv().forEach(name -> defaults.append("unset ").append(name).append('\n'));
        return defaults.append("}\n").toString();
    }

    /**
     * A script running each entry's commands through {@code enter}, the commands of one entry in parallel,
     * and stopping after the first entry with a failure.
     */
    private static String hookScript(List<List<String>> entries) {
        StringBuilder script = new StringBuilder("#!/bin/sh\nset -e\n");
        for (List<String> commands : entries) {
            List<String> lines = commands.stream()
                .map(command -> ContainerExec.inPod().shell(command).commandLine())
                .toList();
            if (lines.size() == 1) {
                script.append(lines.getFirst()).append('\n');
                continue;
            }
            script.append("pids=\n");
            lines.forEach(line -> script.append(line).append(" & pids=\"$pids $!\"\n"));
            script.append("status=0\nfor pid in $pids; do wait \"$pid\" || status=$?; done\n[ \"$status\" = 0 ]\n");
        }
        return script.toString();
    }

    /** The clone is owned by the remote user, and git run as anyone else would refuse it. */
    private void trustWorkspace(CommandRunner grove, String workspaceFolder) throws InterruptedException {
        String folder = ShellQuote.quote(workspaceFolder);
        String command = "command -v git >/dev/null 2>&1 || exit 0; "
            + "git config --system --get-all safe.directory 2>/dev/null | grep -qxF " + folder
            + " || git config --system --add safe.directory " + folder;
        try {
            grove.execute(ContainerExec.inPod().user("root").shell(command).commandLine());
        } catch (IOException e) {
            log.warn("Could not mark {} as a git safe.directory", workspaceFolder, e);
        }
    }

    /** Runs a script of this module's {@code kubernetes} resources in a pod. */
    private String runScript(CommandRunner pod, String name, byte[] stdin, long timeoutSeconds, String... args)
            throws IOException, InterruptedException {
        upload(pod, name, script(name));
        List<String> command = new ArrayList<>(List.of("sh", SCRIPTS + "/" + name));
        command.addAll(List.of(args));
        return stdin == null
            ? pod.execute(ShellQuote.join(command), timeoutSeconds)
            : pod.execute(ShellQuote.join(command), stdin, timeoutSeconds);
    }

    /** Writes a script to the pod on stdin, as an exec's arguments travel in its URL, and returns its quoted path. */
    private static String upload(CommandRunner pod, String name, byte[] content)
            throws IOException, InterruptedException {
        String path = ShellQuote.quote(SCRIPTS + "/" + name);
        pod.execute("mkdir -p " + SCRIPTS + " && cat > " + path, content, FILE_TIMEOUT_SECONDS);
        return path;
    }

    private static byte[] script(String name) throws IOException {
        try (InputStream in = KubernetesGroveProvider.class.getResourceAsStream("/kubernetes/" + name)) {
            return Objects.requireNonNull(in, name).readAllBytes();
        }
    }

    private static void write(CommandRunner pod, String path, String mode, byte[] content)
            throws IOException, InterruptedException {
        String file = ShellQuote.quote(path);
        pod.execute("cat > " + file + " && chmod " + mode + " " + file, content, FILE_TIMEOUT_SECONDS);
    }

    /** Keeps the grove pod's manifest on its volume's claim, for {@link #water}. */
    private void recordPod(PodPlot plot, V1Pod grovePod) throws ApiException {
        String manifest = JSON.serialize(grovePod);
        for (int attempt = 1; ; attempt++) {
            V1PersistentVolumeClaim claim = claim(plot);
            claim.getMetadata().putAnnotationsItem(POD_ANNOTATION, manifest);
            try {
                KubernetesRetry.send(() -> api.replaceNamespacedPersistentVolumeClaim(plot.podName(),
                    plot.namespace(), claim).execute(), false);
                return;
            } catch (ApiException e) {
                // The volume's controllers write to the claim too.
                if (e.getCode() != 409 || attempt == RECORD_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    /** Replaces whatever pod is left with the one recorded on the volume. */
    @Override
    public CompletableFuture<Plot> water(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(() -> {
            V1PersistentVolumeClaim claim = claim(pod);
            String manifest = claim == null || claim.getMetadata().getAnnotations() == null ? null
                : claim.getMetadata().getAnnotations().get(POD_ANNOTATION);
            if (manifest == null) {
                throw new IllegalStateException("plot " + pod.id() + " has no grove pod to start: the volume's "
                    + "PersistentVolumeClaim " + pod.namespace() + "/" + pod.podName()
                    + (claim == null ? " is gone" : " records none"));
            }
            deletePod(refOf(pod));
            startPod(pod, V1Pod.fromJson(manifest));
            return pod.withState(PlotState.ROOTED);
        });
    }

    @Override
    public CompletableFuture<Plot> dormant(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(() -> {
            deletePod(buildRef(pod));
            deletePod(unpackRef(pod));
            deletePod(refOf(pod));
            return pod.withState(PlotState.DORMANT);
        });
    }

    /** No engine to call: the pod goes with {@link #dormant} or {@link #uproot}. */
    @Override
    public CompletableFuture<Fruit> pickFruit(Plot plot, Fruit fruit) {
        narrow(plot);
        return CompletableFuture.completedFuture(fruit.withState(FruitState.PICKED));
    }

    @Override
    public CompletableFuture<Void> compostFruit(Plot plot, Fruit fruit) {
        narrow(plot);
        return CompletableFuture.completedFuture(null);
    }

    /** Runs the post-start commands written at plant; a failure is logged. */
    @Override
    public CompletableFuture<Fruit> ripenFruit(Plot plot, Fruit fruit) {
        PodPlot pod = narrow(plot);
        return CompletableFuture.supplyAsync(() -> {
            try {
                runner(refOf(pod)).execute(runHook(PodDevcontainer.Hook.POST_START), LONG_TIMEOUT_SECONDS);
            } catch (IOException e) {
                log.warn("Post-start commands of fruit {} failed", fruit.id(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CompletionException(e);
            }
            return fruit.withState(FruitState.RIPE);
        }, executor);
    }

    /** DORMANT covers a pod that is not Ready, a build pod and a pod not yet deleted. */
    @Override
    public boolean dormantMayHoldCompute() {
        return true;
    }

    @Override
    public RouteConnectionDetails route(Plot plot, Fruit fruit) {
        PodPlot pod = narrow(plot);
        return new RouteConnectionDetails.Pod(pod.namespace(), pod.podName(),
            fruit.remoteUser(), fruit.workspaceFolder());
    }

    @Override
    public CompletableFuture<Plot> inspect(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(() -> {
            if (claim(pod) == null) {
                return pod.withState(PlotState.WITHERED);
            }
            V1Pod found = pod(pod);
            return pod.withState(found != null && isReady(found) ? PlotState.ROOTED : PlotState.DORMANT);
        });
    }

    @Override
    public CompletableFuture<Void> uproot(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(() -> {
            log.info("Uprooting plot {}", pod.id());
            deletePod(buildRef(pod));
            deletePod(unpackRef(pod));
            deletePod(refOf(pod));
            delete(() -> api.deleteNamespacedPersistentVolumeClaim(pod.podName(), pod.namespace()).execute(),
                () -> claim(pod), "PersistentVolumeClaim " + pod.namespace() + "/" + pod.podName());
            return null;
        });
    }

    @Override
    public void close() {
        closeAfterDrain(() -> KubernetesClients.close(client), CLOSE_DRAIN_LIMIT);
    }

    private <T> CompletableFuture<T> async(Callable<T> task) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return explainingRefusals(task);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CompletionException(e);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, executor);
    }

    /** Rethrows a 403, however deeply wrapped, naming what grants the missing permission. */
    private <T> T explainingRefusals(Callable<T> task) throws Exception {
        try {
            return task.call();
        } catch (Exception e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof ApiException refusal && refusal.getCode() == 403) {
                    throw new IllegalStateException("Kubernetes refused access: this provider needs namespaces '"
                        + config.namespace() + "' and '" + config.buildNamespace() + "' with RoleBindings to the "
                        + "chart's ClusterRoles; install the chart with groves.enabled=true, then add them to "
                        + "groves.namespaces (name: " + config.namespace() + ", buildNamespace: "
                        + config.buildNamespace() + ") or bind the roles by hand"
                        + " (" + describe(refusal) + ")", e);
                }
            }
            throw e;
        }
    }

    private PodCommandRunner runner(PodRef pod) {
        return new PodCommandRunner(new PodExec(client, pod));
    }

    private static PodRef refOf(PodPlot plot) {
        return new PodRef(plot.namespace(), plot.podName());
    }

    private PodRef buildRef(PodPlot plot) {
        return new PodRef(config.buildNamespace(), plot.podName() + BUILD_SUFFIX);
    }

    private static PodRef unpackRef(PodPlot plot) {
        return new PodRef(plot.namespace(), plot.podName() + UNPACK_SUFFIX);
    }

    /** The server's own message when it sent one; the exception's runs to every response header. */
    private static String describe(ApiException refusal) {
        try {
            V1Status status = JSON.getGson().fromJson(refusal.getResponseBody(), V1Status.class);
            if (status != null && status.getMessage() != null) {
                return "HTTP " + refusal.getCode() + ": " + status.getMessage();
            }
        } catch (JsonParseException e) {
            // not a Status: the whole of the exception's message is all there is
        }
        return refusal.getMessage();
    }

    /** A call to the API server. */
    private interface Call<T> {
        T execute() throws ApiException;
    }

    /** What the repeatable {@code call} finds, or null when the server has no such object. */
    private static <T> T orNull(Call<T> call) throws ApiException {
        try {
            return KubernetesRetry.send(call::execute, true);
        } catch (ApiException e) {
            if (e.getCode() == 404) {
                return null;
            }
            throw e;
        }
    }

    private V1Pod read(PodRef pod) throws ApiException {
        return orNull(() -> api.readNamespacedPod(pod.name(), pod.namespace()).execute());
    }

    /** The grove pod. */
    private V1Pod pod(PodPlot plot) throws ApiException {
        return read(refOf(plot));
    }

    private V1PersistentVolumeClaim claim(PodPlot plot) throws ApiException {
        return orNull(() -> api.readNamespacedPersistentVolumeClaim(plot.podName(), plot.namespace()).execute());
    }

    private static boolean isReady(V1Pod pod) {
        return pod.getMetadata().getDeletionTimestamp() == null
            && pod.getStatus() != null
            && "Running".equals(pod.getStatus().getPhase())
            && orEmpty(pod.getStatus().getConditions()).stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
    }

    /** The client leaves an absent list null. */
    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    /** Creates one of the plot's pods and waits until it is Ready. */
    private void startPod(PodPlot plot, V1Pod manifest) throws ApiException, InterruptedException {
        PodRef ref = new PodRef(manifest.getMetadata().getNamespace(), manifest.getMetadata().getName());
        KubernetesRetry.send(() -> api.createNamespacedPod(ref.namespace(), manifest).execute(), false);
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (true) {
            V1Pod pod = read(ref);
            if (pod != null && isReady(pod)) {
                return;
            }
            String phase = pod == null || pod.getStatus() == null ? null : pod.getStatus().getPhase();
            boolean finished = pod == null || "Failed".equals(phase) || "Succeeded".equals(phase);
            if (finished || System.nanoTime() >= deadline) {
                boolean mountsVolume = orEmpty(manifest.getSpec().getVolumes()).stream()
                    .anyMatch(volume -> volume.getPersistentVolumeClaim() != null);
                throw new IllegalStateException(notReady(plot, ref, mountsVolume, pod, finished));
            }
            Thread.sleep(POLL_INTERVAL);
        }
    }

    private String notReady(PodPlot plot, PodRef ref, boolean mountsVolume, V1Pod pod, boolean finished) {
        StringBuilder message = new StringBuilder("Pod ").append(ref.namespace()).append('/').append(ref.name())
            .append(finished ? " ended before becoming ready" : " was not ready after " + READY_TIMEOUT);
        podReasons(pod).forEach(reason -> message.append("; ").append(reason));
        if (!mountsVolume) {
            return message.toString();
        }
        try {
            claimEvents(plot).forEach(reason -> message.append("; ").append(reason));
            V1PersistentVolumeClaim claim = claim(plot);
            // The API server fills in the class when the cluster has a default one.
            if (config.storageClass() == null && claim != null && claim.getSpec().getStorageClassName() == null) {
                message.append("; the volume has no StorageClass and the cluster has no default StorageClass: ")
                    .append("set the provider's 'storageClass'");
            }
        } catch (ApiException e) {
            message.append("; the volume's events could not be read: ").append(describe(e));
        }
        return message.toString();
    }

    private static List<String> podReasons(V1Pod pod) {
        List<String> reasons = new ArrayList<>();
        if (pod == null) {
            reasons.add("the pod no longer exists");
            return reasons;
        }
        if (pod.getStatus() == null) {
            return reasons;
        }
        addReason(reasons, "pod " + pod.getStatus().getPhase(), pod.getStatus().getReason(),
            pod.getStatus().getMessage());
        for (V1PodCondition condition : orEmpty(pod.getStatus().getConditions())) {
            if (!"True".equals(condition.getStatus())) {
                addReason(reasons, condition.getType(), condition.getReason(), condition.getMessage());
            }
        }
        // BuildKit is an init container.
        for (V1ContainerStatus container : Stream.concat(
                orEmpty(pod.getStatus().getInitContainerStatuses()).stream(),
                orEmpty(pod.getStatus().getContainerStatuses()).stream()).toList()) {
            if (container.getState() == null) {
                continue;
            }
            V1ContainerStateWaiting waiting = container.getState().getWaiting();
            if (waiting != null) {
                addReason(reasons, "container waiting", waiting.getReason(), waiting.getMessage());
            }
            V1ContainerStateTerminated terminated = container.getState().getTerminated();
            if (terminated != null) {
                addReason(reasons, "container exited " + terminated.getExitCode(), terminated.getReason(),
                    terminated.getMessage());
            }
        }
        return reasons;
    }

    private static void addReason(List<String> reasons, String subject, String reason, String message) {
        if (reason == null && message == null) {
            return;
        }
        reasons.add(subject + ": " + String.join(" - ",
            Stream.of(reason, message).filter(Objects::nonNull).toList()));
    }

    private List<String> claimEvents(PodPlot plot) throws ApiException {
        var events = api.listNamespacedEvent(plot.namespace())
            .fieldSelector("involvedObject.kind=PersistentVolumeClaim,involvedObject.name=" + plot.podName());
        return KubernetesRetry.send(events::execute, true).getItems().stream()
            .map(e -> "volume " + e.getReason() + ": " + e.getMessage())
            .toList();
    }

    private void deletePod(PodRef pod) throws ApiException, InterruptedException {
        delete(() -> api.deleteNamespacedPod(pod.name(), pod.namespace()).execute(),
            () -> read(pod), "Pod " + pod.namespace() + "/" + pod.name());
    }

    /** A pod evicted for its use of the node's disk or memory only drops its execs; the pod says why. */
    private void logEviction(PodRef ref) {
        try {
            V1Pod pod = read(ref);
            if (pod != null && pod.getStatus() != null && "Evicted".equals(pod.getStatus().getReason())) {
                log.error("Pod {}/{} was evicted: {}", ref.namespace(), ref.name(), pod.getStatus().getMessage());
            }
        } catch (ApiException | RuntimeException e) {
            log.warn("Could not read pod {}/{}", ref.namespace(), ref.name(), e);
        }
    }

    /** For the cleanup after a failed plant, which must not hide the failure. */
    private void deleteQuietly(PodRef pod) {
        try {
            deletePod(pod);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Could not delete pod {}/{}", pod.namespace(), pod.name(), e);
        }
    }

    /** Deletes and waits until the object is observed gone; deleting what does not exist succeeds. */
    private void delete(Call<?> delete, Call<?> read, String description)
            throws ApiException, InterruptedException {
        orNull(delete);
        long deadline = System.nanoTime() + DELETE_TIMEOUT.toNanos();
        while (read.execute() != null) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException(
                    description + " still exists " + DELETE_TIMEOUT + " after it was deleted");
            }
            Thread.sleep(POLL_INTERVAL);
        }
    }
}
