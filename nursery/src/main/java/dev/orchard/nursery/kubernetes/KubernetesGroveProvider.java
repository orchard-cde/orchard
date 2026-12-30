package dev.orchard.nursery.kubernetes;

import dev.orchard.nursery.woodshed.WoodshedSettings;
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
import dev.orchard.vine.PodCommandRunner;
import dev.orchard.vine.PodRef;
import dev.orchard.vine.ShellQuote;
import dev.orchard.vine.Vine;
import io.kubernetes.client.openapi.ApiClient;
import io.kubernetes.client.openapi.ApiException;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.models.V1PersistentVolumeClaim;
import io.kubernetes.client.openapi.models.V1Pod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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

/**
 * Grove provider whose substrate is a pod that is itself the dev container, on a volume that holds its
 * whole filesystem. A plant builds the image in a plant pod with the devcontainer CLI, unpacks it onto
 * the volume there, and starts the grove pod on it; the pod's manifest is kept on the volume's claim, so
 * starting a stopped grove needs nothing else. A pod is a {@link PodPlot}; commands reach it over the
 * Kubernetes exec API. All of a grove's pods are in one namespace, whose admission must hold them to the
 * policy of {@value #ADMISSION_POLICY}: nothing is planted where it would admit a privileged pod.
 */
public class KubernetesGroveProvider extends AbstractGroveProvider<PodPlot, PodRef> {

    private static final Logger log = LoggerFactory.getLogger(KubernetesGroveProvider.class);

    private static final String POD_ANNOTATION = "orchard.org/grove-pod";
    private static final String PLANT_SUFFIX = "-plant";
    private static final String SCRIPTS = "/tmp/orchard";
    private static final String INSTALLED = "/v/rootfs/.orchard/";
    private static final String ADMISSION_POLICY = "deploy/kubernetes/grove-admission-policy.yaml";
    private static final String ADMISSION_POLICY_NAME = "orchard-grove-baseline";
    /** The largest devcontainer.json that is parsed. */
    private static final int MAX_CONFIG_BYTES = 1 << 20;

    /** The hooks run once, at plant, in order. */
    private static final List<PodDevcontainer.Hook> PLANT_HOOKS = List.of(PodDevcontainer.Hook.ON_CREATE,
        PodDevcontainer.Hook.UPDATE_CONTENT, PodDevcontainer.Hook.POST_CREATE);

    private static final long FILE_TIMEOUT_SECONDS = 60;

    private final KubernetesConfig config;
    private final WoodshedSettings woodshed;
    private final DevcontainerCliConfig devcontainerCli;
    private final KubernetesCluster cluster;

    /** The provider owns {@code client} and closes it. */
    public KubernetesGroveProvider(UUID id, String name, KubernetesConfig config,
                                   DevcontainerCliConfig devcontainerCli, FruitGrower fruitGrower, ApiClient client,
                                   WoodshedSettings woodshed) {
        super(id, name, PodPlot.class, Executors.newVirtualThreadPerTaskExecutor(), fruitGrower);
        this.config = config;
        this.woodshed = woodshed;
        this.devcontainerCli = devcontainerCli;
        this.cluster = new KubernetesCluster(config, client);
    }

    /** What {@code build.sh} prints. */
    private record Build(String label, List<String> env, String user, List<String> entrypoint,
                         List<String> entrypointAndCmd) {

        PodDevcontainer.ImageConfig image() {
            return new PodDevcontainer.ImageConfig(env, user, entrypointAndCmd);
        }
    }

    /** What {@code unpack.sh} prints. */
    private record Unpacked(List<String> rootDirs) {
    }

    WoodshedSettings woodshed() {
        return woodshed;
    }

    @Override
    public ProviderType type() {
        return ProviderType.KUBERNETES;
    }

    @Override
    public boolean isAvailable() {
        return cluster.canListPods(config.namespace());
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
        return cluster.explainingRefusals(() -> {
            if (!cluster.rejects(GrovePodSpec.privilegedPod(plot, config), ADMISSION_POLICY_NAME)) {
                throw new IllegalStateException("Admission policy " + ADMISSION_POLICY_NAME + " does not guard "
                    + "namespace '" + plot.namespace() + "', so nothing is planted in it: have a cluster admin apply "
                    + ADMISSION_POLICY
                    + " and label the namespace orchard.org/groves=true");
            }
            cluster.createClaim(plot, GrovePodSpec.claim(plot, config.storageClass()));
            cluster.startPod(plot, GrovePodSpec.plantPod(plot, config, mirror(plot)));
            CommandRunner builder = cluster.runner(plantRef(plot));
            runScript(builder, "setup-builder.sh", config.setupTimeoutSeconds(), devcontainerCli.version());
            builder.execute("mkdir -p " + ShellQuote.quote(workspacePathFor(plot)));
            return refOf(plot);
        });
    }

    /**
     * The mirror the plant's BuildKit reads, or null for none: Woodshed is off, or it did not answer the
     * probe. A ConfigMap that the setting names but the namespace lacks fails the plant, since a plant
     * that cannot use the mirror it was asked for should say so.
     */
    private WoodshedBuildKit.Mirror mirror(PodPlot plot) throws ApiException, InterruptedException {
        String url = woodshed.url();
        if (url == null) {
            return null;
        }
        String configMap = woodshed.buildkitConfigMap();
        if (configMap == null) {
            log.warn("Woodshed is configured, but orchard.woodshed.buildkit-config-map is unset, so plant pods "
                + "build without it");
            return null;
        }
        if (!cluster.hasConfigMap(plot.namespace(), configMap)) {
            throw new IllegalStateException("ConfigMap '" + configMap + "' does not exist in namespace '"
                + plot.namespace() + "': create it with a buildkitd config that mirrors the registries through "
                + url + ", or unset orchard.woodshed.buildkit-config-map");
        }
        if (!cluster.runToCompletion(GrovePodSpec.probePod(plot, config, url))) {
            log.warn("Woodshed did not answer at {}; plant {} builds without it", url, plot.podName());
            return null;
        }
        return new WoodshedBuildKit.Mirror(configMap, woodshed.buildkitConfigKey());
    }

    @Override
    protected PodPlot ready(PodPlot plot, PodRef pod) {
        return new PodPlot(plot.id(), plot.groveId(), plot.providerId(), pod.name(), plot.state(),
            plot.plantedAt(), plot.readyAt(), plot.workspacePath(), plot.spec(), plot.remoteUser(),
            plot.namespace(), plot.podName(), plot.diskGb());
    }

    @Override
    protected Vine vineFor(PodPlot plot) {
        return new ContainerVine(plot, cluster.runner(refOf(plot)));
    }

    @Override
    protected CommandRunner hostFor(PodPlot plot) {
        return new PodCommandRunner(() -> cluster.exec(hostPod(plot)));
    }

    @Override
    protected String devcontainerCliRemedy(String expectedVersion) {
        return "check that the builder image can install packages";
    }

    /** The grove pod, or the plant pod while there is no grove pod yet. */
    private PodRef hostPod(PodPlot plot) throws IOException {
        try {
            return cluster.read(refOf(plot)) != null ? refOf(plot) : plantRef(plot);
        } catch (ApiException e) {
            throw new IOException("Cannot look up pod " + plot.namespace() + "/" + plot.podName()
                + ": " + KubernetesCluster.describe(e), e);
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

    /** Deletes the plant pod, which {@link #growFruit} would otherwise have deleted. */
    @Override
    public void abandonPlant(Plot plot) {
        cluster.deleteQuietly(plantRef(narrow(plot)));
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
                return cluster.explainingRefusals(() -> grow(pod, fruit));
            } catch (Exception | StackOverflowError | OutOfMemoryError e) {
                // A repository's config can bring on either error, and its pods must still go.
                log.error("Failed to grow fruit {} on plot {}", fruit.id(), pod.id(), e);
                for (PodRef ref : pods(pod)) {
                    cluster.logEviction(ref);
                    cluster.deleteQuietly(ref);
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
        CommandRunner builder = cluster.runner(plantRef(plot));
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
                prepare(builder, workspace, seed.initializeCommand());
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
        List<String> rootDirs = unpack(builder, devcontainer);
        cluster.deletePod(plantRef(plot));

        V1Pod grovePod = GrovePodSpec.grovePod(plot, config, devcontainer, rootDirs);
        // Kept on the volume's claim, for water.
        cluster.annotateClaim(plot, POD_ANNOTATION, JSON.serialize(grovePod));
        cluster.startPod(plot, grovePod);

        CommandRunner grove = cluster.runner(refOf(plot));
        trustWorkspace(grove, devcontainer.workspaceFolder());
        for (var hook : PLANT_HOOKS) {
            if (!devcontainer.hooks(hook).isEmpty()) {
                grove.execute(runHook(hook), config.buildTimeoutSeconds());
            }
        }
        grove.execute(runHook(PodDevcontainer.Hook.POST_START), config.buildTimeoutSeconds());
        return fruit.withContainerDetails(plot.namespace() + "/" + plot.podName(), List.of())
            .withRemoteEnv(devcontainer.workspaceFolder(), remoteUser)
            .withState(FruitState.RIPE);
    }

    private static void ignoring(PodPlot plot, String what) {
        log.warn("Ignoring {} for plot {}: not supported on Kubernetes groves", what, plot.id());
    }

    /**
     * Packs the workspace as the grove gets it. Run after {@code initializeCommand}, and before the build,
     * whose config may be rewritten in place. Links are packed as links.
     */
    private void pack(CommandRunner builder, String workspace) throws IOException, InterruptedException {
        builder.execute("mkdir -p /out && tar -C " + ShellQuote.quote(workspace) + " -cf /out/workspace.tar .",
            config.buildTimeoutSeconds());
    }

    /** Builds with {@code config}, or with the one the CLI finds in {@code workspace}. */
    private Build build(CommandRunner builder, String workspace, String... config)
            throws IOException, InterruptedException {
        List<String> arguments = new ArrayList<>(List.of(workspace, "/out"));
        arguments.addAll(List.of(config));
        return JsonMapper.shared().readValue(runScript(builder, "build.sh", this.config.buildTimeoutSeconds(),
            arguments.toArray(String[]::new)), Build.class);
    }

    /** Runs {@code preStart} and builds the devfile's image, with a config kept outside the workspace. */
    private Build buildDevfile(CommandRunner builder, String workspace, DevfileSeed seed)
            throws IOException, InterruptedException {
        if (seed.image() == null || seed.image().isBlank()) {
            throw new IllegalArgumentException("the devfile's container component has no image");
        }
        prepare(builder, workspace, seed.preStartCommand());
        return buildImage(builder, workspace, seed.image());
    }

    /** Runs the command that goes before the build, if any, and packs the workspace it leaves. */
    private void prepare(CommandRunner builder, String workspace, LifecycleCommand before)
            throws IOException, InterruptedException {
        if (before != null) {
            initialize(builder, workspace, before);
        }
        pack(builder, workspace);
    }

    /** Builds {@code image} alone, from a config kept outside the workspace. */
    private Build buildImage(CommandRunner builder, String workspace, String image)
            throws IOException, InterruptedException {
        upload(builder, "devcontainer.json", JsonMapper.shared().writeValueAsBytes(Map.of("image", image)));
        return build(builder, workspace, SCRIPTS + "/devcontainer.json");
    }

    /**
     * Builds with the workspace's own config, first rewritten without any {@code build.options} that ask for
     * more than the plant pod gives.
     */
    private Build buildAsConfigured(PodPlot plot, CommandRunner builder, String workspace, DevcontainerSeed seed)
            throws IOException, InterruptedException {
        Set<String> dropped = new LinkedHashSet<>();
        List<String> options = PodDevcontainer.buildOptions(seed.buildOptions(), dropped);
        if (dropped.isEmpty()) {
            return build(builder, workspace);
        }
        dropped.forEach(what -> ignoring(plot, what));
        Config found = findConfig(builder, workspace);
        rewrite(builder, found.path(), new DevcontainerParser().withBuildOptions(found.content(), options));
        return build(builder, workspace, found.path().toString());
    }

    /** A devcontainer.json of the workspace. */
    private record Config(Path path, String content) {
    }

    /** The first devcontainer.json that parses, which is the one Trellis read the seed from. */
    private Config findConfig(CommandRunner builder, String workspace) {
        DevcontainerParser parser = new DevcontainerParser();
        for (String name : List.of(".devcontainer/devcontainer.json", ".devcontainer.json")) {
            Path file = Path.of(workspace, name);
            Optional<String> content = builder.readFile(file.toString());
            if (content.isPresent() && content.get().getBytes(StandardCharsets.UTF_8).length > MAX_CONFIG_BYTES) {
                throw new IllegalArgumentException(file + " is larger than 1 MiB");
            }
            if (content.flatMap(parser::parseJson).isPresent()) {
                return new Config(file, content.get());
            }
        }
        throw new IllegalStateException("cannot read the workspace's devcontainer.json again");
    }

    /**
     * Replaces a file of the plant pod's workspace, which is already packed. A link of the repository is
     * followed, within the plant pod.
     */
    private static void rewrite(CommandRunner builder, Path file, String content)
            throws IOException, InterruptedException {
        builder.execute("cat > " + ShellQuote.quote(file.toString()), content.getBytes(StandardCharsets.UTF_8),
            FILE_TIMEOUT_SECONDS);
    }

    /**
     * Builds the image of the compose service devcontainer.json names, as a single container: the config is
     * rewritten with the service's image or build in place of compose. Empty when compose rejects the
     * project or the service has nothing to run.
     */
    private Optional<Build> buildComposeService(PodPlot plot, CommandRunner builder, String workspace,
                                                DevcontainerSeed seed) throws IOException, InterruptedException {
        Path root = Path.of(workspace);
        Config found = findConfig(builder, workspace);
        Path directory = found.path().getParent();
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

        Map<String, Object> replacement;
        if (build == null) {
            replacement = Map.of("image", service.image());
        } else {
            Path context = Path.of(build.context());
            Path dockerfile = build.dockerfile(context);
            if (build.dockerfileInline() != null) {
                dockerfile = directory.resolve("orchard-inline.Dockerfile");
                rewrite(builder, dockerfile, build.dockerfileInline());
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
        rewrite(builder, found.path(), new DevcontainerParser().withoutCompose(found.content(), replacement));
        return Optional.of(build(builder, workspace, found.path().toString()));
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
        String output = runScript(builder, "compose.sh", config.setupTimeoutSeconds(),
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

    /** Runs {@code initializeCommand} or a devfile's {@code preStart} where the workspace is cloned, as the CLI does on its host. */
    private void initialize(CommandRunner builder, String workspace, LifecycleCommand command)
            throws IOException, InterruptedException {
        StringBuilder script = new StringBuilder("cd ").append(ShellQuote.quote(workspace))
            .append(" || exit\n");
        // A subshell each, so that one step's cd or exit leaves the others alone.
        PodDevcontainer.commandLines(command)
            .forEach(line -> script.append("(\n").append(line).append("\n) || exit\n"));
        String path = upload(builder, "initialize", script.toString().getBytes(StandardCharsets.UTF_8));
        builder.execute(logged(path, ShellQuote.quote(SCRIPTS + "/initialize.log")), config.buildTimeoutSeconds());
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
    private List<String> unpack(CommandRunner builder, PodDevcontainer devcontainer)
            throws IOException, InterruptedException {
        List<String> arguments = new ArrayList<>(List.of(devcontainer.remoteUser(), devcontainer.containerUser()));
        devcontainer.volumeMounts().forEach(mount -> arguments.add(mount.target()));
        Unpacked unpacked = JsonMapper.shared().readValue(runScript(builder, "unpack.sh",
            config.buildTimeoutSeconds(), arguments.toArray(String[]::new)), Unpacked.class);

        write(builder, INSTALLED + "enter", "755", script("enter.sh"));
        write(builder, INSTALLED + "defaults", "644", defaults(devcontainer).getBytes(StandardCharsets.UTF_8));
        // Run from the volume, so that the commands are not arguments of an exec.
        for (var hook : PodDevcontainer.Hook.values()) {
            // ripenFruit runs post-start without knowing whether there are any commands.
            if (hook == PodDevcontainer.Hook.POST_START || !devcontainer.hooks(hook).isEmpty()) {
                write(builder, INSTALLED + fileName(hook), "644",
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
    private String runScript(CommandRunner pod, String name, long timeoutSeconds, String... args)
            throws IOException, InterruptedException {
        upload(pod, name, script(name));
        List<String> command = new ArrayList<>(List.of("sh", SCRIPTS + "/" + name));
        command.addAll(List.of(args));
        return pod.execute(ShellQuote.join(command), timeoutSeconds);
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

    /** Replaces whatever pod is left with the one recorded on the volume. */
    @Override
    public CompletableFuture<Plot> water(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(() -> {
            V1PersistentVolumeClaim claim = cluster.claim(pod);
            String manifest = claim == null || claim.getMetadata().getAnnotations() == null ? null
                : claim.getMetadata().getAnnotations().get(POD_ANNOTATION);
            if (manifest == null) {
                throw new IllegalStateException("plot " + pod.id() + " has no grove pod to start: the volume's "
                    + "PersistentVolumeClaim " + pod.namespace() + "/" + pod.podName()
                    + (claim == null ? " is gone" : " records none"));
            }
            cluster.deletePod(refOf(pod));
            cluster.startPod(pod, V1Pod.fromJson(manifest));
            return pod.withState(PlotState.ROOTED);
        });
    }

    @Override
    public CompletableFuture<Plot> dormant(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(() -> {
            deletePods(pod);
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
        return async(() -> {
            try {
                cluster.runner(refOf(pod))
                    .execute(runHook(PodDevcontainer.Hook.POST_START), config.buildTimeoutSeconds());
            } catch (IOException e) {
                log.warn("Post-start commands of fruit {} failed", fruit.id(), e);
            }
            return fruit.withState(FruitState.RIPE);
        });
    }

    /** DORMANT covers a pod that is not Ready, a plant pod and a pod not yet deleted. */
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
            if (cluster.claim(pod) == null) {
                return pod.withState(PlotState.WITHERED);
            }
            V1Pod found = cluster.read(refOf(pod));
            return pod.withState(found != null && KubernetesCluster.isReady(found)
                ? PlotState.ROOTED : PlotState.DORMANT);
        });
    }

    @Override
    public CompletableFuture<Void> uproot(Plot plot) {
        PodPlot pod = narrow(plot);
        return async(() -> {
            log.info("Uprooting plot {}", pod.id());
            deletePods(pod);
            cluster.deleteClaim(pod);
            return null;
        });
    }

    @Override
    public void close() {
        closeAfterDrain(cluster, Duration.ofSeconds(config.closeDrainTimeoutSeconds()));
    }

    private <T> CompletableFuture<T> async(Callable<T> task) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return cluster.explainingRefusals(task);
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

    private static PodRef refOf(PodPlot plot) {
        return new PodRef(plot.namespace(), plot.podName());
    }

    private static PodRef plantRef(PodPlot plot) {
        return new PodRef(plot.namespace(), plot.podName() + PLANT_SUFFIX);
    }

    /** Every pod a plot can have. */
    private static List<PodRef> pods(PodPlot plot) {
        return List.of(plantRef(plot), refOf(plot));
    }

    private void deletePods(PodPlot plot) throws ApiException, InterruptedException {
        for (PodRef pod : pods(plot)) {
            cluster.deletePod(pod);
        }
    }
}
