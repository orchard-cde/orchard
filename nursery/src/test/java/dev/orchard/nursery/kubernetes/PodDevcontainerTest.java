package dev.orchard.nursery.kubernetes;

import dev.orchard.core.model.DevcontainerSeed;
import dev.orchard.core.model.DevfileSeed;
import dev.orchard.core.model.LifecycleCommand;
import dev.orchard.core.model.Seed;
import dev.orchard.nursery.kubernetes.PodDevcontainer.Hook;
import dev.orchard.nursery.kubernetes.PodDevcontainer.ImageConfig;
import dev.orchard.nursery.kubernetes.PodDevcontainer.VolumeMount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PodDevcontainerTest {

    private static final ImageConfig IMAGE = new ImageConfig(List.of("PATH=/usr/bin", "LANG=C"), "", List.of("/bin/sh"));
    private static final String FOLDER = "/workspaces/plot-1";

    /** Labels and image config recorded from {@code devcontainer build} 0.93.0. */
    private static String resource(String name) throws IOException {
        try (InputStream in = PodDevcontainerTest.class.getResourceAsStream("/kubernetes/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static ImageConfig recordedImage() throws IOException {
        JsonNode config = JsonMapper.shared().readTree(resource("image-config-alpine.json"));
        List<String> command = new ArrayList<>();
        config.path("Entrypoint").forEach(part -> command.add(part.asString()));
        config.path("Cmd").forEach(part -> command.add(part.asString()));
        List<String> env = new ArrayList<>();
        config.path("Env").forEach(entry -> env.add(entry.asString()));
        return new ImageConfig(env, config.path("User").asString(), command);
    }

    private static List<String> targets(PodDevcontainer resolved) {
        return resolved.volumeMounts().stream().map(VolumeMount::target).toList();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "src=v,dst=/a                 | false",
        "src=v,dst=/a,readonly        | true",
        "src=v,dst=/a,ro              | true",
        "src=v,dst=/a,readonly=true   | true",
        "src=v,dst=/a,ro=1            | true",
        "src=v,dst=/a,readonly=false  | false",
        "src=v,dst=/a,ro=0            | false",
    })
    void aVolumeMountKeepsItsReadOnlyFlag(String mount, boolean readOnly) {
        PodDevcontainer resolved = resolve("[{\"mounts\":[\"" + mount + "\"]}]");

        assertEquals(List.of(new VolumeMount("/a", readOnly)), resolved.volumeMounts());
    }

    @Test
    void theObjectFormOfAMountKeepsItsReadOnlyFlag() {
        PodDevcontainer resolved = resolve("[{\"mounts\":[{\"target\":\"/a\",\"readonly\":true}]}]");

        assertEquals(List.of(new VolumeMount("/a", true)), resolved.volumeMounts());
    }

    private static DevcontainerSeed.Builder seed() {
        return DevcontainerSeed.devcontainer();
    }

    private static PodDevcontainer resolve(String label) {
        return PodDevcontainer.resolve(label, IMAGE, seed().build(), "id1", FOLDER);
    }

    private static String rejection(String label, DevcontainerSeed seed) {
        return assertThrows(UnsupportedDevcontainerException.class,
            () -> PodDevcontainer.resolve(label, IMAGE, seed, "id1", FOLDER)).getMessage();
    }

    @Test
    void readsARecordedLabel() throws IOException {
        PodDevcontainer resolved = PodDevcontainer.resolve(
            resource("metadata-features.json"), recordedImage(), seed().build(), "id1", FOLDER);

        assertEquals("vscode", resolved.remoteUser());
        assertEquals("root", resolved.containerUser());
        assertEquals(FOLDER + "/tool", resolved.env().get("TOOL_HOME"));
        assertEquals(Map.of("PATH", "'" + resolved.env().get("PATH") + ":/opt/tool/bin'"), resolved.remoteEnv());
        assertEquals(FOLDER, resolved.workspaceFolder());
        assertEquals(List.of("/usr/local/share/tool-init.sh"), resolved.entrypoints());
        assertTrue(resolved.overrideCommand());
        assertTrue(resolved.init());
        assertEquals(List.of(List.of("echo feature-created"), List.of("echo created")), resolved.hooks(Hook.ON_CREATE));
        assertEquals(List.of(List.of("'echo' 'hello world'")), resolved.hooks(Hook.UPDATE_CONTENT));
        assertEquals(List.of(List.of("echo a", "'echo' 'b b'")), resolved.hooks(Hook.POST_CREATE));
        assertEquals(List.of(List.of("echo started")), resolved.hooks(Hook.POST_START));
        assertEquals(List.of("/var/lib/tool", "/var/cache/app"), targets(resolved));
        assertEquals(recordedImage().entrypointAndCmd(), resolved.imageCommand());
        assertEquals(List.of("/scratch"), resolved.tmpfsMounts());
        assertNull(resolved.shmSizeBytes());
    }

    /** The resolved config of a plant that had to ignore something. */
    private static PodDevcontainer ignoring(String label, DevcontainerSeed seed) {
        return PodDevcontainer.resolve(label, IMAGE, seed, "id1", FOLDER);
    }

    private static List<String> ignored(String label, DevcontainerSeed seed) {
        return ignoring(label, seed).ignored();
    }

    @Test
    void namesTheFeatureThatAsksForPrivileged() throws IOException {
        List<String> ignored = ignored(resource("metadata-privileged-feature.json"), seed().build());

        assertTrue(ignored.stream().anyMatch(i -> i.startsWith("privileged") && i.contains("./dind")),
            ignored.toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "privileged  | {\"privileged\":true}",
        "capAdd      | {\"capAdd\":[\"SYS_PTRACE\"]}",
        "securityOpt | {\"securityOpt\":[\"seccomp=unconfined\"]}",
        "mounts      | {\"mounts\":[\"type=bind,source=/var/run/docker.sock,target=/var/run/docker.sock\"]}",
        "mounts      | {\"mounts\":[{\"type\":\"bind\",\"source\":\"/a\",\"target\":\"/b\"}]}",
        "mounts      | {\"mounts\":[\"type=volume,source=a\"]}",
    })
    void ignoresByPropertyName(String property, String entry) {
        PodDevcontainer resolved = ignoring("[" + entry + "]", seed().build());

        assertEquals(1, resolved.ignored().size(), resolved.ignored().toString());
        assertTrue(resolved.ignored().getFirst().startsWith(property), resolved.ignored().toString());
        assertFalse(resolved.ignored().getFirst().contains("feature"));
        assertTrue(resolved.volumeMounts().isEmpty());
    }

    @Test
    void namesTheFeatureThatAsksForABindMountAndKeepsItsVolumes() {
        PodDevcontainer resolved = ignoring(
            "[{\"id\":\"f:1\",\"mounts\":[\"type=bind,source=/a,target=/b\",\"target=/c\"]}]", seed().build());

        assertEquals(List.of("mounts (type bind) (asked for by feature f:1)"), resolved.ignored());
        assertEquals(List.of("/c"), targets(resolved));
    }

    /** The label's last entry repeats devcontainer.json, which must not be reported twice. */
    @Test
    void namesEachThingOnce() {
        String bind = "type=bind,source=/,target=/h";
        List<String> ignored = ignored(
            "[{\"privileged\":true,\"mounts\":[\"" + bind + "\"]}]",
            seed().privileged(true).mounts(List.of(bind)).build());

        assertEquals(List.of("privileged", "mounts (type bind)"), ignored);
    }

    @Test
    void ignoresAWorkspaceMountAndAWorkspaceAtTheRoot() {
        PodDevcontainer resolved = ignoring("[]",
            seed().workspaceMount("source=/a,target=/b,type=bind").workspaceFolder("/").build());

        assertEquals(FOLDER, resolved.workspaceFolder());
        assertEquals(List.of("workspaceFolder /", "workspaceMount"), resolved.ignored());
    }

    @Test
    void acceptsCompose() {
        assertTrue(ignored("[]", seed().dockerComposeFiles(List.of("compose.yml")).service("app").build()).isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "--network=host        | runArgs --network",
        "--network host        | runArgs --network",
        "--privileged          | runArgs --privileged",
        "--env=ONLY_A_NAME     | runArgs --env ONLY_A_NAME without a value",
        "--shm-size=lots       | runArgs --shm-size lots",
        "-e                    | runArgs -e without a value",
        "--env=A.B=1           | runArgs --env (name 'A.B')",
        "-e1A=1                | runArgs -e (name '1A')",
    })
    void ignoresRunArgs(String args, String name) {
        DevcontainerSeed seed = seed().runArgs(List.of(args.split(" "))).build();

        PodDevcontainer resolved = ignoring("[]", seed);

        assertEquals(List.of(name), resolved.ignored());
        assertEquals(Map.of("PATH", "/usr/bin", "LANG", "C"), resolved.env());
    }

    @Test
    void keepsTheRunArgsAroundAnIgnoredOne() {
        PodDevcontainer resolved = ignoring("[]", seed().runArgs(List.of(
            "--cap-add", "SYS_PTRACE", "--env", "A=1", "--init", "-v", "/a:/b", "--shm-size=1k")).build());

        assertEquals("1", resolved.env().get("A"));
        assertEquals(1024L, resolved.shmSizeBytes());
        assertEquals(List.of("runArgs --cap-add", "runArgs --init", "runArgs -v"), resolved.ignored());
    }

    @Test
    void takesEnvAndShmSizeFromRunArgs() {
        DevcontainerSeed seed = seed().runArgs(List.of(
            "--env", "A=1", "-e", "B=${devcontainerId}", "--env=LANG=en", "-eD=4", "--shm-size", "1g")).build();

        PodDevcontainer resolved = PodDevcontainer.resolve(
            "[{\"containerEnv\":{\"A\":\"0\"}}]", IMAGE, seed, "id1", FOLDER);

        assertEquals(Map.of("PATH", "/usr/bin", "LANG", "en", "A", "1", "B", "id1", "D", "4"), resolved.env());
        assertEquals(1L << 30, resolved.shmSizeBytes());
    }

    @ParameterizedTest
    @CsvSource({"--shm-size=512, 512", "--shm-size=64m, 67108864", "--shm-size=2GB, 2147483648", "--shm-size=1.5k, 1536"})
    void readsShmSizes(String arg, long bytes) {
        PodDevcontainer resolved = PodDevcontainer.resolve(
            "[]", IMAGE, seed().runArgs(List.of(arg)).build(), "id1", FOLDER);

        assertEquals(bytes, resolved.shmSizeBytes());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"[]", "{}"})
    void anEmptyLabelLeavesTheImageAsItIs(String label) {
        PodDevcontainer resolved = resolve(label);

        assertEquals("root", resolved.containerUser());
        assertEquals("root", resolved.remoteUser());
        assertEquals(Map.of("PATH", "/usr/bin", "LANG", "C"), resolved.env());
        assertTrue(resolved.remoteEnv().isEmpty());
        assertEquals(FOLDER, resolved.workspaceFolder());
        assertTrue(resolved.overrideCommand());
        assertFalse(resolved.init());
        assertTrue(resolved.entrypoints().isEmpty());
        assertTrue(resolved.hooks(Hook.ON_CREATE).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "1000", "1000:1000"})
    void keepsTheImageUserAsWritten(String user) {
        PodDevcontainer resolved = PodDevcontainer.resolve(
            "[]", new ImageConfig(List.of(), user, List.of()), seed().build(), "id1", FOLDER);

        assertEquals(user, resolved.containerUser());
        assertEquals(user, resolved.remoteUser());
    }

    @Test
    void theLastEntryWinsForUsersAndOverrideCommand() {
        PodDevcontainer resolved = resolve("""
            [{"containerUser":"a","remoteUser":"b","overrideCommand":true,"init":true},
             {"containerUser":"c","remoteUser":"d","overrideCommand":false,"init":false},
             {}]""");

        assertEquals("c", resolved.containerUser());
        assertEquals("d", resolved.remoteUser());
        assertFalse(resolved.overrideCommand());
        assertTrue(resolved.init());
    }

    @Test
    void mergesEnvMapsAndConcatenatesEntrypoints() {
        PodDevcontainer resolved = resolve("""
            [{"entrypoint":"one","containerEnv":{"A":"1","B":"1"},"remoteEnv":{"X":"1","Y":"1"}},
             {"entrypoint":"two","containerEnv":{"B":"2"},"remoteEnv":{"X":null}}]""");

        assertEquals(List.of("one", "two"), resolved.entrypoints());
        assertEquals("1", resolved.env().get("A"));
        assertEquals("2", resolved.env().get("B"));
        assertEquals(Map.of("Y", "'1'"), resolved.remoteEnv());
        assertEquals(List.of("X"), resolved.unsetEnv());
    }

    @Test
    void acceptsASingleObjectLabel() {
        assertEquals("dev", resolve("{\"remoteUser\":\"dev\"}").remoteUser());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "3", "[3]", "[{\"privileged\":\"maybe\"}]"})
    void rejectsAnUnreadableLabel(String label) {
        String message = rejection(label, seed().build());

        assertTrue(message.startsWith("devcontainer.metadata"), message);
    }

    @Test
    void substitutesVariables() {
        PodDevcontainer resolved = PodDevcontainer.resolve("""
            [{"containerEnv":{"PATH":"${containerEnv:PATH}:/x","ID":"${devcontainerId}",
                              "HOST":"${localEnv:NOPE}-${localEnv:NOPE:fallback}"},
              "remoteEnv":{"P":"${containerEnv:PATH}","D":"${containerEnv:NOPE:dflt}","E":"${containerEnv:NOPE}",
                           "W":"${containerWorkspaceFolder} ${containerWorkspaceFolderBasename}"},
              "onCreateCommand":"echo ${containerWorkspaceFolder} ${HOME:-none}"}]""",
            IMAGE, seed().workspaceFolder("/src/${localWorkspaceFolderBasename}").build(), "id1", FOLDER);

        assertEquals("/src/plot-1", resolved.workspaceFolder());
        assertEquals("/usr/bin:/x", resolved.env().get("PATH"));
        assertEquals("id1", resolved.env().get("ID"));
        assertEquals("-fallback", resolved.env().get("HOST"));
        assertEquals(Map.of("P", "'/usr/bin:/x'", "D", "\"${NOPE-dflt}\"", "E", "\"${NOPE-}\"", "W", "'/src/plot-1 plot-1'"),
            resolved.remoteEnv());
        assertEquals(List.of(List.of("echo /src/plot-1 ${HOME:-none}")), resolved.hooks(Hook.ON_CREATE));
    }

    @Test
    void theLastMountOfATargetWins() {
        PodDevcontainer resolved = resolve("""
            [{"mounts":["type=bind,source=/a,target=/data","source=v,dst=/cache"]},
             {"mounts":[{"type":"tmpfs","target":"/data"}]}]""");

        assertEquals(List.of("/cache"), targets(resolved));
        assertEquals(List.of("/data"), resolved.tmpfsMounts());
    }

    @Test
    void anOverriddenMountMovesToTheLaterPosition() {
        PodDevcontainer resolved = resolve("[{\"mounts\":[\"target=/a\",\"target=/b\"]},{\"mounts\":[\"target=/a\"]}]");

        assertEquals(List.of("/b", "/a"), targets(resolved));
    }

    @Test
    void checksTheSeedAsWellAsTheLabel() {
        Map<String, DevcontainerSeed> seeds = Map.of(
            "privileged", seed().privileged(true).build(),
            "capAdd", seed().capAdd(List.of("SYS_ADMIN")).build(),
            "securityOpt", seed().securityOpt(List.of("seccomp=unconfined")).build(),
            "mounts", seed().mounts(List.of("type=bind,source=/,target=/h")).build());

        seeds.forEach((property, seed) -> assertTrue(ignored("[]", seed).getFirst().startsWith(property), property));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "privileged  | {\"privileged\":\"false\"}",
        "privileged  | {\"privileged\":0}",
        "capAdd      | {\"capAdd\":\"SYS_ADMIN\"}",
        "capAdd      | {\"capAdd\":{}}",
        "securityOpt | {\"securityOpt\":\"seccomp=unconfined\"}",
        "securityOpt | {\"securityOpt\":true}",
        "mounts      | {\"mounts\":\"type=bind,source=/,target=/h\"}",
        "mounts      | {\"mounts\":{\"type\":\"bind\",\"source\":\"/\",\"target\":\"/h\"}}",
        "mounts      | {\"mounts\":[3]}",
    })
    void ignoresWrongShapes(String property, String entry) {
        PodDevcontainer resolved = ignoring("[" + entry + "]", seed().build());

        assertEquals(1, resolved.ignored().size(), resolved.ignored().toString());
        assertTrue(resolved.ignored().getFirst().startsWith(property), resolved.ignored().toString());
        assertTrue(resolved.volumeMounts().isEmpty());
    }

    @Test
    void acceptsTheHarmlessSpellingsOfNothing() {
        resolve("[{\"privileged\":false,\"capAdd\":[],\"securityOpt\":null,\"mounts\":null}]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"TYPE=bind,source=/,target=/h\"",
        "{\"Type\":\"bind\",\"source\":\"/\",\"target\":\"/h\"}",
        "\"\\\"type=bind\\\",source=/,target=/h\"",
        "{\"type\":\"bind\",\"source\":\"/,type=volume\",\"target\":\"/h\"}",
        "{\"type\":\"volume\",\"source\":\"/,type=bind\",\"target\":\"/h\"}",
        "\"type=bind,type=volume,target=/h\"",
        "\"target=/a,dst=/b\"",
        "\"target=/a,destination=/b\"",
        "\"source=a,src=/,target=/h\"",
        "\"target=/h,bind\"",
        "\"target=/h,\"",
        "\"target=/h,bind-propagation=shared\"",
        "{\"target\":\"/h\",\"dst\":\"/i\"}",
    })
    void ignoresAMountItCannotReadForCertain(String mount) {
        PodDevcontainer resolved = ignoring("[{\"mounts\":[" + mount + "]}]", seed().build());

        assertTrue(resolved.ignored().getFirst().startsWith("mounts"), resolved.ignored().toString());
        assertTrue(resolved.volumeMounts().isEmpty());
    }

    @Test
    void acceptsReadonlyFlags() {
        PodDevcontainer resolved = resolve("[{\"mounts\":[\"src=v,dst=/a,readonly\",\"source=w,target=/b,ro\"]}]");

        assertEquals(List.of("/a", "/b"), targets(resolved));
    }

    @Test
    void quotesAOneElementArrayCommand() {
        PodDevcontainer resolved = resolve("""
            [{"onCreateCommand":["/opt/My Tool/setup"]},
             {"onCreateCommand":{"a":["/opt/My Tool/b"],"c":"echo $HOME"}}]""");

        assertEquals(List.of(List.of("'/opt/My Tool/setup'"), List.of("'/opt/My Tool/b'", "echo $HOME")),
            resolved.hooks(Hook.ON_CREATE));
    }

    /** What a shell makes of a remoteEnv value, written as enter writes it. */
    private static String expand(String word, String... environment) throws Exception {
        ProcessBuilder shell = new ProcessBuilder("sh", "-uc", "export V=" + word + "; printf %s \"$V\"");
        shell.environment().clear();
        for (int i = 0; i < environment.length; i += 2) {
            shell.environment().put(environment[i], environment[i + 1]);
        }
        Process process = shell.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), word);
        return output;
    }

    @Test
    void leavesUnknownContainerVariablesForTheShell() throws Exception {
        Map<String, String> remoteEnv = resolve("""
            [{"remoteEnv":{"A":"${containerEnv:HOME}/bin:${containerEnv:PATH}",
                           "B":"it's $(echo no) `echo no` ${containerEnv:HOSTNAME}",
                           "C":"${containerEnv:NOPE:a $(x) \\"q\\" 'r' \\\\ `y`}",
                           "D":""}}]""").remoteEnv();

        assertEquals("/h o/bin:/usr/bin", expand(remoteEnv.get("A"), "HOME", "/h o"));
        assertEquals("it's $(echo no) `echo no` box", expand(remoteEnv.get("B"), "HOSTNAME", "box"));
        assertEquals("a $(x) \"q\" 'r' \\ `y`", expand(remoteEnv.get("C")));
        assertEquals("set", expand(remoteEnv.get("C"), "NOPE", "set"));
        assertEquals("", expand(remoteEnv.get("D")));
        assertEquals("/bin:/usr/bin", expand(remoteEnv.get("A")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "containerEnv | {\"containerEnv\":{\"A;id\":\"1\",\"OK\":\"1\"}}",
        "remoteEnv    | {\"remoteEnv\":{\"$(id)\":\"1\"}}",
        "remoteEnv    | {\"remoteEnv\":{\"a b\":null}}",
        "remoteEnv    | {\"remoteEnv\":{\"A\":\"${containerEnv:x;id}\"}}",
    })
    void ignoresNamesAShellCannotHold(String property, String entry) {
        PodDevcontainer resolved = ignoring("[" + entry + "]", seed().build());

        assertTrue(resolved.ignored().getFirst().startsWith(property), resolved.ignored().toString());
        assertTrue(resolved.remoteEnv().isEmpty() && resolved.unsetEnv().isEmpty());
        assertFalse(resolved.env().containsKey("A;id"));
    }

    private static PodDevcontainer devfile(String user, List<String> entrypoint, DevfileSeed seed) {
        return PodDevcontainer.devfile(new ImageConfig(List.of("PATH=/usr/bin", "A=image"), user, List.of()),
            entrypoint, seed);
    }

    @Test
    void aDevfileRunsItsImageInProjectsAsContainerGrovesDo() {
        PodDevcontainer resolved = devfile("dev", List.of(), Seed.devfile().image("i")
            .containerEnv(Map.of("A", "${literal}", "B", "2"))
            .preStartCommand(new LifecycleCommand.Sequential(List.of("before")))
            .postStartCommand(new LifecycleCommand.Sequential(List.of("make serve && echo up")))
            .build());

        assertEquals("/projects", resolved.workspaceFolder());
        assertEquals("dev", resolved.containerUser());
        assertEquals("dev", resolved.remoteUser());
        assertEquals(Map.of("PATH", "/usr/bin", "A", "${literal}", "B", "2"), resolved.env());
        assertEquals(List.of(List.of("make serve && echo up")), resolved.hooks(Hook.POST_START));
        assertTrue(resolved.hooks(Hook.ON_CREATE).isEmpty());
        assertTrue(resolved.overrideCommand());
        assertTrue(resolved.ignored().isEmpty());
    }

    /** As {@code docker run <image> sleep infinity}. */
    @Test
    void aDevfileImagesEntrypointRuns() {
        PodDevcontainer resolved = devfile("", List.of("/entry.sh"), Seed.devfile().image("i").build());

        assertEquals("root", resolved.containerUser());
        assertFalse(resolved.overrideCommand());
        assertEquals(List.of("/entry.sh", "sleep", "infinity"), resolved.imageCommand());
    }

    @Test
    void aDevfilesLimitsAndUnusableNamesAreIgnored() {
        PodDevcontainer resolved = devfile("", List.of(), Seed.devfile().image("i")
            .memoryLimit("1Gi").cpuLimit("1").containerEnv(Map.of("a.b", "1")).build());

        assertEquals(List.of("containerEnv (name 'a.b')", "memoryLimit", "cpuLimit"), resolved.ignored());
        assertFalse(resolved.env().containsKey("a.b"));
    }
}
