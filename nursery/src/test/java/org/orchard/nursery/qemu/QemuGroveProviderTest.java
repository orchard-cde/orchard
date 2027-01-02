package org.orchard.nursery.qemu;

import org.orchard.core.model.ContainerPlot;
import org.orchard.core.model.EngineContainerPlot;
import org.orchard.core.model.ContainerRuntime;
import org.orchard.core.model.ContainerSpec;
import org.orchard.core.model.Plot;
import org.orchard.core.model.SeedlingSpec;
import org.orchard.core.model.PlotState;
import org.orchard.core.model.VmEndpoint;
import org.orchard.core.model.Host;
import org.orchard.core.model.ProviderHandle;
import org.orchard.core.model.ProviderType;
import org.orchard.core.model.VmPlot;
import org.orchard.core.model.VmSpec;
import org.orchard.nursery.DevcontainerCliConfig;
import org.orchard.nursery.FruitGrower;
import org.orchard.nursery.woodshed.WoodshedSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QemuGroveProviderTest {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(QemuGroveProviderTest.class);

    @TempDir
    Path tempDir;

    private QemuGroveProvider provider;
    private final List<Process> spawnedProcesses = new ArrayList<>();

    @BeforeEach
    void setUp() {
        QemuConfig config = QemuConfig.builder()
            .vmStoragePath(tempDir)
            .qemuBinary(Path.of("/usr/bin/qemu-system-x86_64"))
            .qemuImgBinary(Path.of("/usr/bin/qemu-img"))
            .baseImagePath(tempDir.resolve("base.qcow2"))
            .cloudInitTemplatePath(tempDir.resolve("cloud-init"))
            .sshPortRangeStart(49152)
            .sshPortRangeEnd(49999)
            .sshKeyPath(tempDir.resolve("orchard_ed25519"))
            .build();

        DevcontainerCliConfig cliConfig = new DevcontainerCliConfig("0.75.0", 600, 60);
        provider = new QemuGroveProvider(UUID.randomUUID(), "test", config, cliConfig, new FruitGrower(), new WoodshedSettings(null, null, null, null));
    }

    @AfterEach
    void tearDown() {
        for (Process p : spawnedProcesses) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
    }

    /**
     * Spawns a long-lived process whose own command line embeds {@code tag}, standing in for a
     * QEMU VM that {@link QemuGroveProvider#isOurQemuVm} can positively identify. The two
     * statements keep the shell from exec-replacing itself with {@code sleep}, so {@code tag}
     * stays visible in the process's argv.
     */
    private Process startAliveProcessTaggedWith(String tag) throws IOException {
        Process p = new ProcessBuilder("sh", "-c", "marker=" + tag + "; sleep 300").start();
        spawnedProcesses.add(p);
        return p;
    }

    @Test
    void type_isQemuLocal() {
        assertThat(provider.type()).isEqualTo(ProviderType.QEMU_LOCAL);
    }

    @Test
    void reattachSurvivingVms_noStorageDir_isNoop() {
        QemuConfig config = QemuConfig.builder()
            .vmStoragePath(tempDir.resolve("nonexistent"))
            .qemuBinary(Path.of("/usr/bin/qemu-system-x86_64"))
            .qemuImgBinary(Path.of("/usr/bin/qemu-img"))
            .baseImagePath(tempDir.resolve("base.qcow2"))
            .cloudInitTemplatePath(tempDir.resolve("cloud-init"))
            .sshPortRangeStart(49152)
            .sshPortRangeEnd(49999)
            .sshKeyPath(tempDir.resolve("orchard_ed25519"))
            .build();
        QemuGroveProvider p = new QemuGroveProvider(
            UUID.randomUUID(), "test", config, new DevcontainerCliConfig("0.75.0", 600, 60), new FruitGrower(), new WoodshedSettings(null, null, null, null));

        p.reattachSurvivingVms(); // must not throw
    }

    @Test
    void runtime_vmPlot_isDocker() {
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));

        assertThat(provider.execTarget(plot).runtime()).isEqualTo(ContainerRuntime.DOCKER);
    }

    @Test
    void reattachSurvivingVms_alivePidMatchingVm_seedlingBecomesInspectable() throws IOException {
        // Directory must be named after plot.id(), matching what plantSubstrate() writes
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        // A live process whose command line identifies it as this plot's VM (as QEMU's would,
        // via the disk path that embeds the plot id).
        Process vm = startAliveProcessTaggedWith(plot.id().toString());
        Files.writeString(vmDir.resolve("qemu.pid"), String.valueOf(vm.pid()));

        provider.reattachSurvivingVms();

        Plot result = provider.inspect(plot.withEndpoint(new VmEndpoint(new ProviderHandle(plot.id().toString()), new Host("127.0.0.1"), plot.sshPort()))).join();
        assertThat(result.state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void reattachSurvivingVms_aliveButUnrelatedPid_isNotAdopted() throws IOException {
        // PID reuse: the recorded PID is alive but now belongs to an unrelated process, not this
        // plot's QEMU VM. It must NOT be adopted — otherwise inspect()/uproot() would act on,
        // and uproot() would destroyForcibly(), a process that isn't ours.
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        Process unrelated = startAliveProcessTaggedWith("some-other-unrelated-process");
        Files.writeString(vmDir.resolve("qemu.pid"), String.valueOf(unrelated.pid()));

        provider.reattachSurvivingVms();

        Plot result = provider.inspect(plot.withEndpoint(new VmEndpoint(new ProviderHandle(plot.id().toString()), new Host("127.0.0.1"), plot.sshPort()))).join();
        assertThat(result.state()).isEqualTo(PlotState.WITHERED);
    }

    @Test
    void reattachSurvivingVms_deadPid_seedlingRemainsWithered() throws IOException, InterruptedException {
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);

        // Spawn a process and wait for it to exit so we get a guaranteed dead PID
        Process dead = new ProcessBuilder("true").start();
        long deadPid = dead.pid();
        dead.waitFor();
        Files.writeString(vmDir.resolve("qemu.pid"), String.valueOf(deadPid));

        provider.reattachSurvivingVms();

        Plot result = provider.inspect(plot.withEndpoint(new VmEndpoint(new ProviderHandle(plot.id().toString()), new Host("127.0.0.1"), plot.sshPort()))).join();
        assertThat(result.state()).isEqualTo(PlotState.WITHERED);
    }

    @Test
    void reattachSurvivingVms_malformedPidFile_skipsEntry() throws IOException {
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        Files.writeString(vmDir.resolve("qemu.pid"), "not-a-number");

        provider.reattachSurvivingVms(); // must not throw

        Plot result = provider.inspect(plot.withEndpoint(new VmEndpoint(new ProviderHandle(plot.id().toString()), new Host("127.0.0.1"), plot.sshPort()))).join();
        assertThat(result.state()).isEqualTo(PlotState.WITHERED);
    }

    @Test
    void reattachSurvivingVms_dirWithoutPidFile_skipsEntry() throws IOException {
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        Files.createDirectories(tempDir.resolve(plot.id().toString()));

        provider.reattachSurvivingVms(); // must not throw

        Plot result = provider.inspect(plot.withEndpoint(new VmEndpoint(new ProviderHandle(plot.id().toString()), new Host("127.0.0.1"), plot.sshPort()))).join();
        assertThat(result.state()).isEqualTo(PlotState.WITHERED);
    }

    @Test
    void reattachSurvivingVms_multipleVms_reattachesOnlyAlive() throws IOException, InterruptedException {
        VmPlot alivePlot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        VmPlot deadPlot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));

        Path aliveDir = tempDir.resolve(alivePlot.id().toString());
        Path deadDir = tempDir.resolve(deadPlot.id().toString());
        Files.createDirectories(aliveDir);
        Files.createDirectories(deadDir);

        Process aliveVm = startAliveProcessTaggedWith(alivePlot.id().toString());
        Files.writeString(aliveDir.resolve("qemu.pid"), String.valueOf(aliveVm.pid()));

        Process dead = new ProcessBuilder("true").start();
        long deadPid = dead.pid();
        dead.waitFor();
        Files.writeString(deadDir.resolve("qemu.pid"), String.valueOf(deadPid));

        provider.reattachSurvivingVms();

        assertThat(provider.inspect(alivePlot.withEndpoint(new VmEndpoint(new ProviderHandle(alivePlot.id().toString()), new Host("127.0.0.1"), alivePlot.sshPort()))).join().state())
            .isEqualTo(PlotState.ROOTED);
        assertThat(provider.inspect(deadPlot.withEndpoint(new VmEndpoint(new ProviderHandle(deadPlot.id().toString()), new Host("127.0.0.1"), deadPlot.sshPort()))).join().state())
            .isEqualTo(PlotState.WITHERED);
    }


    @Test
    void inspect_noEntryInMap_returnsWithered() {
        VmPlot germinated = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        VmPlot plot = germinated.withEndpoint(
            new VmEndpoint(new ProviderHandle("some-id"), new Host("127.0.0.1"), germinated.sshPort()));

        Plot result = provider.inspect(plot).join();

        assertThat(result.state()).isEqualTo(PlotState.WITHERED);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"water", "dormant", "uproot", "inspect"})
    void ownedMethod_containerPlot_isRefusedOnTheCallingThread(String method) {
        ContainerPlot container = new EngineContainerPlot(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            "c-1", PlotState.ROOTED, Instant.now(), null, Path.of("/tmp/ws"),
            ContainerRuntime.DOCKER, new ContainerSpec(2, 2048), null);
        Runnable call = switch (method) {
            case "water" -> () -> provider.water(container);
            case "dormant" -> () -> provider.dormant(container);
            case "uproot" -> () -> provider.uproot(container);
            case "inspect" -> () -> provider.inspect(container);
            default -> throw new IllegalArgumentException(method);
        };

        assertThatThrownBy(call::run)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(provider.name())
            .hasMessageContaining(container.id().toString());
    }


    private class StubCommands implements QemuCommands {
        final List<String> calls = new ArrayList<>();
        Process lastProcess;
        Path startDiskArg;
        int startPortArg;
        int port = 2299;
        boolean poweroffKillsProcess;
        Process poweroffTarget;
        IOException reachFailure;
        java.util.function.Supplier<Process> processFactory = () -> {
            try {
                return startAliveProcessTaggedWith("stub-vm");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        };

        @Override
        public void createDiskImage(Path image, int diskGb) throws IOException {
            calls.add("createDiskImage");
            Files.createFile(image);
        }

        @Override
        public void createCloudInitIso(Path iso, VmPlot plot) throws IOException {
            calls.add("createCloudInitIso");
            Files.createFile(iso);
        }

        @Override
        public int allocateSshPort() {
            calls.add("allocateSshPort");
            return port;
        }

        @Override
        public Process startQemu(VmPlot plot, Path diskImage, Path cloudInitIso, int sshPort) {
            calls.add("startQemu");
            startDiskArg = diskImage;
            startPortArg = sshPort;
            lastProcess = processFactory.get();
            return lastProcess;
        }

        @Override
        public void awaitReachable(String host, int sshPort) throws IOException {
            calls.add("awaitReachable");
            if (reachFailure != null) {
                throw reachFailure;
            }
        }

        @Override
        public void requestPoweroff(VmPlot plot) {
            calls.add("requestPoweroff");
            if (poweroffTarget != null) {
                poweroffTarget.destroyForcibly();
            }
            if (poweroffKillsProcess) {
                lastProcess.destroyForcibly();
            }
        }
    }

    private QemuGroveProvider providerWith(QemuCommands commands, Duration poweroffTimeout) {
        QemuConfig config = QemuConfig.builder().vmStoragePath(tempDir).build();
        return new QemuGroveProvider(UUID.randomUUID(), "test", config, new DevcontainerCliConfig("0.75.0", 600, 60),
            new FruitGrower(), commands, poweroffTimeout, new CountingInitializer());
    }

    private static class CountingInitializer extends QemuEnvironmentInitializer {
        final AtomicInteger runs = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        volatile RuntimeException failure;

        @Override
        public void initialize(QemuConfig config) {
            runs.incrementAndGet();
            try {
                release.await(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    private QemuGroveProvider providerWith(QemuConfig config, QemuCommands commands, QemuEnvironmentInitializer init) {
        return new QemuGroveProvider(UUID.randomUUID(), "test", config, new DevcontainerCliConfig("0.75.0", 600, 60),
            new FruitGrower(), commands, Duration.ofSeconds(5), init);
    }

    private Process startFakeQemu(UUID plotId, boolean carryPlotId) throws IOException, InterruptedException {
        Path vmDir = tempDir.resolve(plotId.toString());
        Files.createDirectories(vmDir);
        Path fake = (carryPlotId ? vmDir : tempDir).resolve("qemu-system-fake");
        if (!Files.exists(fake)) {
            Files.writeString(fake, "#!/bin/sh\nsleep \"$1\"\n");
            assertThat(fake.toFile().setExecutable(true)).isTrue();
        }
        Path log = vmDir.resolve("fixture.log");
        Process p = new ProcessBuilder(fake.toString(), "30")
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
        spawnedProcesses.add(p);
        awaitExec(p, carryPlotId ? plotId.toString() : "qemu-system-fake", log);
        Files.writeString(vmDir.resolve("qemu.pid"), String.valueOf(p.pid()));
        Files.createFile(vmDir.resolve("disk.qcow2"));
        return p;
    }

    private static void awaitExec(Process p, String expected, Path log) throws InterruptedException {
        boolean linux = System.getProperty("os.name").toLowerCase().contains("linux");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean previousMatched = false;
        while (System.nanoTime() < deadline) {
            boolean matched = commandLineContains(p.toHandle(), expected)
                || commandLineContains(ProcessHandle.of(p.pid()).orElse(null), expected);
            boolean settled = !linux || readProc(p.pid(), "status", 5).contains("State:\tS");
            if (matched && previousMatched && settled) {
                LOG.info("fake QEMU settled; {}", describeProcess(p));
                return;
            }
            previousMatched = matched;
            Thread.sleep(50);
        }
        throw new AssertionError("fake QEMU never settled: expected its command line to contain " + expected
            + "; " + describeProcess(p) + "; fixture.log=[" + readLog(log) + "]");
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (Exception e) {
            return "unreadable: " + e;
        }
    }

    private static boolean commandLineContains(ProcessHandle handle, String expected) {
        return handle != null && handle.info().commandLine().map(c -> c.contains(expected)).orElse(false);
    }

    private static String describeProcess(Process p) {
        ProcessHandle viaPid = ProcessHandle.of(p.pid()).orElse(null);
        StringBuilder sb = new StringBuilder("pid=").append(p.pid())
            .append(" isAlive=").append(p.isAlive())
            .append(" exitValue=").append(p.isAlive() ? "n/a" : String.valueOf(p.exitValue()))
            .append(" toHandle.info{").append(describeInfo(p.toHandle().info())).append('}')
            .append(" ProcessHandle.of.info{")
            .append(viaPid == null ? "no such process" : describeInfo(viaPid.info())).append('}')
            .append(" java.version=").append(System.getProperty("java.version"))
            .append(" java.vendor=").append(System.getProperty("java.vendor"))
            .append(" os.name=").append(System.getProperty("os.name"));
        if (System.getProperty("os.name").toLowerCase().contains("linux")) {
            sb.append(" /proc/cmdline=[").append(readProc(p.pid(), "cmdline", -1).replace('\0', ' ')).append(']')
                .append(" /proc/status=[").append(readProc(p.pid(), "status", 3)).append(']');
        }
        return sb.toString();
    }

    private static String describeInfo(ProcessHandle.Info info) {
        return "command=" + info.command().orElse(null)
            + " commandLine=" + info.commandLine().orElse(null)
            + " arguments=" + info.arguments().map(java.util.Arrays::asList).orElse(null)
            + " user=" + info.user().orElse(null)
            + " startInstant=" + info.startInstant().orElse(null);
    }

    private static String readProc(long pid, String name, int maxLines) {
        Path path = Path.of("/proc/" + pid + "/" + name);
        try {
            if (maxLines < 0) {
                return new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.ISO_8859_1);
            }
            try (Stream<String> lines = Files.lines(path)) {
                return String.join(" | ", lines.limit(maxLines).toList());
            }
        } catch (Exception e) {
            return "unreadable: " + e;
        }
    }

    @Test
    void constructor_doesNotRunTheEnvironmentInitializer() {
        CountingInitializer init = new CountingInitializer();
        providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(), new StubCommands(), init);

        assertThat(init.runs).hasValue(0);
    }

    @Test
    void firstLaunch_runsTheInitializerOnce_concurrentLaunchesShareIt() throws Exception {
        CountingInitializer init = new CountingInitializer();
        StubCommands stub = new StubCommands();
        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(), stub, init);

        CompletableFuture<?> a = p.plantSubstrate(newPlot());
        CompletableFuture<?> b = p.plantSubstrate(newPlot());
        a.join();
        b.join();

        assertThat(stub.calls).filteredOn("startQemu"::equals).hasSize(2);
        assertThat(init.runs).hasValue(1);
    }

    @Test
    void launch_withAutoProvisionFalse_stillRunsTheInitializerOnce() {
        CountingInitializer init = new CountingInitializer();
        QemuGroveProvider p = providerWith(
            QemuConfig.builder().vmStoragePath(tempDir).autoProvision(false).build(), new StubCommands(), init);

        p.plantSubstrate(newPlot()).join();
        p.plantSubstrate(newPlot()).join();

        assertThat(init.runs).hasValue(1);
    }

    @Test
    void firstLaunch_whenTheInitializerThrows_failsThatLaunch_andTheNextLaunchRetries() {
        CountingInitializer init = new CountingInitializer();
        init.failure = new IllegalStateException("no qemu");
        StubCommands stub = new StubCommands();
        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(), stub, init);

        Plot first = p.plantSubstrate(newPlot()).join();

        assertThat(first.state()).isEqualTo(PlotState.BLIGHTED);
        assertThat(stub.calls).doesNotContain("startQemu");

        init.failure = null;
        Plot second = p.plantSubstrate(newPlot()).join();

        assertThat(second.state()).isNotEqualTo(PlotState.BLIGHTED);
        assertThat(init.runs).hasValue(2);
    }

    @Test
    void inspect_adoptsRunningVmFromPidFile_whenCommandLineCarriesThePlotId() throws Exception {
        VmPlot plot = newPlot();
        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(),
            new StubCommands(), new CountingInitializer());
        assertThat(startFakeQemu(plot.id(), true).isAlive()).isTrue();

        assertThat(p.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void constructor_reattachesAProvenVmAlreadyOnDisk() throws Exception {
        VmPlot plot = newPlot();
        assertThat(startFakeQemu(plot.id(), true).isAlive()).isTrue();

        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(),
            new StubCommands(), new CountingInitializer());

        assertThat(p.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void inspect_doesNotAdoptAQemuNamedProcessWithoutThePlotId() throws Exception {
        VmPlot plot = newPlot();
        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(),
            new StubCommands(), new CountingInitializer());
        Process fake = startFakeQemu(plot.id(), false);
        assertThat(fake.isAlive()).isTrue();

        assertThat(p.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
        assertThat(fake.isAlive()).isTrue();
    }

    @Test
    void provenToBe_acceptsACommandLineCarryingThePlotId() {
        UUID id = UUID.randomUUID();
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(info.commandLine()).thenReturn(Optional.of("/usr/bin/qemu-system-x86_64 -drive file=/vms/" + id + "/disk.qcow2"));

        assertThat(QemuGroveProvider.provenToBe(info, id)).isTrue();
    }

    @Test
    void provenToBe_rejectsACommandLineWithoutThePlotId() {
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(info.commandLine()).thenReturn(Optional.of("/usr/bin/qemu-system-x86_64 -drive file=/vms/other/disk.qcow2"));

        assertThat(QemuGroveProvider.provenToBe(info, UUID.randomUUID())).isFalse();
    }

    @Test
    void provenToBe_rejectsAQemuNamedCommandWhenTheCommandLineIsUnreadable() {
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(info.commandLine()).thenReturn(Optional.empty());
        when(info.command()).thenReturn(Optional.of("/usr/bin/qemu-system-aarch64"));

        assertThat(QemuGroveProvider.provenToBe(info, UUID.randomUUID())).isFalse();
    }

    @Test
    void uproot_neverKillsAnUnprovenProcess() throws Exception {
        VmPlot plot = newPlot();
        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(),
            new StubCommands(), new CountingInitializer());
        Process fake = startFakeQemu(plot.id(), false);
        assertThat(fake.isAlive()).isTrue();

        p.uproot(plot).join();

        assertThat(fake.isAlive()).isTrue();
        assertThat(tempDir.resolve(plot.id().toString())).doesNotExist();
    }

    @Test
    void uproot_killsAProvenVmAdoptedFromItsPidFile() throws Exception {
        VmPlot plot = newPlot();
        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(),
            new StubCommands(), new CountingInitializer());
        Process fake = startFakeQemu(plot.id(), true);
        assertThat(fake.isAlive()).isTrue();

        p.uproot(plot).join();

        assertThat(fake.isAlive()).isFalse();
    }

    @Test
    void dormant_adoptsAndPowersOffAProvenVm() throws Exception {
        VmPlot plot = newPlot();
        StubCommands stub = new StubCommands();
        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(),
            stub, new CountingInitializer());
        Process fake = startFakeQemu(plot.id(), true);
        stub.poweroffTarget = fake;
        assertThat(fake.isAlive()).isTrue();

        Plot result = p.dormant(plot).get(10, TimeUnit.SECONDS);

        assertThat(stub.calls).contains("requestPoweroff");
        assertThat(result.state()).isEqualTo(PlotState.DORMANT);
        assertThat(fake.isAlive()).isFalse();
        assertThat(tempDir.resolve(plot.id().toString()).resolve("qemu.pid")).doesNotExist();
    }

    @Test
    void dormant_leavesAnUnprovenProcessAlone() throws Exception {
        VmPlot plot = newPlot();
        StubCommands stub = new StubCommands();
        QemuGroveProvider p = providerWith(QemuConfig.builder().vmStoragePath(tempDir).build(),
            stub, new CountingInitializer());
        Process fake = startFakeQemu(plot.id(), false);
        stub.poweroffTarget = fake;
        assertThat(fake.isAlive()).isTrue();

        Plot result = p.dormant(plot).get(10, TimeUnit.SECONDS);

        assertThat(fake.isAlive()).isTrue();
        assertThat(result.state()).isEqualTo(PlotState.DORMANT);
    }

    private static VmPlot newPlot() {
        return VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
    }

    /** A one-minute poweroff timeout makes the forced-kill fallback unable to finish within the bound. */
    @Test
    void dormant_poweroffExits_returnsDormant_keepsDirectory_removesPidFile() throws Exception {
        StubCommands stub = new StubCommands();
        stub.poweroffKillsProcess = true;
        QemuGroveProvider p = providerWith(stub, Duration.ofMinutes(1));
        VmPlot plot = newPlot();
        p.plantSubstrate(plot).join();
        Path vmDir = tempDir.resolve(plot.id().toString());
        assertThat(vmDir.resolve("qemu.pid")).exists();

        Plot result = p.dormant(plot.withState(PlotState.WILTING)).get(5, TimeUnit.SECONDS);

        assertThat(stub.calls).contains("requestPoweroff");
        assertThat(result.state()).isEqualTo(PlotState.DORMANT);
        assertThat(vmDir.resolve("disk.qcow2")).exists();
        assertThat(vmDir.resolve("qemu.pid")).doesNotExist();
        assertThat(stub.lastProcess.isAlive()).isFalse();
    }

    @Test
    void dormant_deadHandle_neverRequestsPoweroff() throws Exception {
        StubCommands stub = new StubCommands();
        QemuGroveProvider p = providerWith(stub, Duration.ofSeconds(10));
        VmPlot plot = newPlot();
        p.plantSubstrate(plot).join();
        stub.lastProcess.destroyForcibly().waitFor();
        Path vmDir = tempDir.resolve(plot.id().toString());

        Plot result = p.dormant(plot.withState(PlotState.WILTING)).join();

        assertThat(stub.calls).doesNotContain("requestPoweroff");
        assertThat(result.state()).isEqualTo(PlotState.DORMANT);
        assertThat(vmDir.resolve("qemu.pid")).doesNotExist();
        assertThat(vmDir.resolve("disk.qcow2")).exists();
    }

    @Test
    void dormant_poweroffTimesOut_forceKills_returnsDormant() {
        StubCommands stub = new StubCommands();
        QemuGroveProvider p = providerWith(stub, Duration.ofMillis(200));
        VmPlot plot = newPlot();
        p.plantSubstrate(plot).join();

        Plot result = p.dormant(plot.withState(PlotState.WILTING)).join();

        assertThat(result.state()).isEqualTo(PlotState.DORMANT);
        assertThat(stub.lastProcess.isAlive()).isFalse();
        assertThat(tempDir.resolve(plot.id().toString()).resolve("disk.qcow2")).exists();
    }

    @Test
    void dormant_forceKillFails_completesExceptionally() {
        StubCommands stub = new StubCommands();
        stub.processFactory = NeverExitsProcess::new;
        QemuGroveProvider p = providerWith(stub, Duration.ofMillis(200));
        VmPlot plot = newPlot();
        p.plantSubstrate(plot).join();

        assertThatThrownBy(() -> p.dormant(plot.withState(PlotState.WILTING)).join())
            .isInstanceOf(CompletionException.class)
            .hasMessageContaining(String.valueOf(NeverExitsProcess.PID));
    }

    @Test
    void water_relaunchesSameDisk_newPort_returnsRooted() throws IOException {
        StubCommands stub = new StubCommands();
        QemuGroveProvider p = providerWith(stub, Duration.ofSeconds(10));
        VmPlot plot = newPlot();
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        Path disk = Files.createFile(vmDir.resolve("disk.qcow2"));
        Files.createFile(vmDir.resolve("cloud-init.iso"));

        Plot result = p.water(plot.withState(PlotState.DORMANT)).join();

        assertThat(stub.calls).doesNotContain("createDiskImage", "createCloudInitIso");
        assertThat(stub.startDiskArg).isEqualTo(disk);
        assertThat(stub.startPortArg).isEqualTo(2299);
        assertThat(result.state()).isEqualTo(PlotState.ROOTED);
        assertThat(((VmPlot) result).sshPort()).isEqualTo(2299);
        assertThat(Files.readString(vmDir.resolve("qemu.pid")))
            .isEqualTo(String.valueOf(stub.lastProcess.pid()));
        assertThat(p.inspect(result).join().state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void water_liveHandleAlreadyTracked_throwsIllegalState() {
        StubCommands stub = new StubCommands();
        QemuGroveProvider p = providerWith(stub, Duration.ofSeconds(10));
        VmPlot plot = newPlot();
        p.plantSubstrate(plot).join();
        Process running = stub.lastProcess;

        assertThatThrownBy(() -> p.water(plot.withState(PlotState.DORMANT)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(plot.id().toString());
        assertThat(stub.calls).containsOnlyOnce("startQemu");
        assertThat(stub.lastProcess).isSameAs(running);
        assertThat(p.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void water_unreachable_processSurvivesKill_staysTrackedWithPidFile() throws IOException {
        StubCommands stub = new StubCommands();
        stub.processFactory = NeverExitsProcess::new;
        stub.reachFailure = new IOException("ssh never came up");
        QemuGroveProvider p = providerWith(stub, Duration.ofSeconds(10));
        VmPlot plot = newPlot();
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        Files.createFile(vmDir.resolve("disk.qcow2"));

        assertThatThrownBy(() -> p.water(plot.withState(PlotState.DORMANT)).join())
            .isInstanceOf(CompletionException.class)
            .hasMessageContaining("ssh never came up");
        assertThat(vmDir.resolve("qemu.pid")).exists();
        assertThat(p.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void water_unreachable_killsProcess_removesPidFile() throws IOException {
        StubCommands stub = new StubCommands();
        stub.reachFailure = new IOException("ssh never came up");
        QemuGroveProvider p = providerWith(stub, Duration.ofSeconds(10));
        VmPlot plot = newPlot();
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        Files.createFile(vmDir.resolve("disk.qcow2"));

        assertThatThrownBy(() -> p.water(plot.withState(PlotState.DORMANT)).join())
            .isInstanceOf(CompletionException.class);
        assertThat(stub.lastProcess.isAlive()).isFalse();
        assertThat(vmDir.resolve("qemu.pid")).doesNotExist();
        assertThat(p.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void inspect_dirWithDiskNoPidFile_isDormant() throws IOException {
        VmPlot plot = newPlot();
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        Files.createFile(vmDir.resolve("disk.qcow2"));

        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void inspect_crashedVmWithStalePidFile_isDormant() throws IOException, InterruptedException {
        VmPlot plot = newPlot();
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        Files.createFile(vmDir.resolve("disk.qcow2"));
        Process dead = new ProcessBuilder("true").start();
        dead.waitFor();
        Files.writeString(vmDir.resolve("qemu.pid"), String.valueOf(dead.pid()));
        provider.reattachSurvivingVms();

        assertThat(provider.inspect(plot).join().state()).isEqualTo(PlotState.DORMANT);
    }

    @Test
    void inspect_noDirectory_isWithered() {
        assertThat(provider.inspect(newPlot()).join().state()).isEqualTo(PlotState.WITHERED);
    }

    @Test
    void inspect_aliveProcess_isRooted() {
        QemuGroveProvider p = providerWith(new StubCommands(), Duration.ofSeconds(10));
        VmPlot plot = newPlot();
        p.plantSubstrate(plot).join();

        assertThat(p.inspect(plot).join().state()).isEqualTo(PlotState.ROOTED);
    }

    @Test
    void uproot_dormantPlot_deletesDirectory() throws IOException {
        VmPlot plot = newPlot();
        Path vmDir = tempDir.resolve(plot.id().toString());
        Files.createDirectories(vmDir);
        Files.createFile(vmDir.resolve("disk.qcow2"));

        provider.uproot(plot.withState(PlotState.DORMANT)).join();

        assertThat(vmDir).doesNotExist();
    }

    /**
     * A missing handle is the already-gone case and must stay a success path, so uproot remains
     * idempotent for the DELETE-on-ORPHANED retry flow.
     */
    @Test
    void uproot_noHandleRecorded_completesSuccessfully() {
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));

        assertThatCode(() -> provider.uproot(plot).join()).doesNotThrowAnyException();
    }

    /**
     * A handle still alive after destroyForcibly() must make uproot's future complete
     * exceptionally, not report success while the VM keeps running.
     */
    @Test
    void uproot_handleStillAliveAfterDestroyForcibly_completesExceptionally() {
        QemuCommands neverExits = new QemuCommands() {
            @Override
            public void createDiskImage(Path image, int diskGb) throws IOException {
                Files.createFile(image);
            }

            @Override
            public void createCloudInitIso(Path iso, VmPlot plot) throws IOException {
                Files.createFile(iso);
            }

            @Override
            public int allocateSshPort() {
                return 2222;
            }

            @Override
            public Process startQemu(VmPlot s, Path diskImage, Path cloudInitIso, int sshPort) {
                return new NeverExitsProcess();
            }

            @Override
            public void awaitReachable(String host, int sshPort) {
            }

            @Override
            public void requestPoweroff(VmPlot plot) {
            }
        };
        QemuConfig config = QemuConfig.builder().vmStoragePath(tempDir).build();
        QemuGroveProvider p = new QemuGroveProvider(
            UUID.randomUUID(), "test", config, new DevcontainerCliConfig("0.75.0", 600, 60), new FruitGrower(),
            neverExits, Duration.ofSeconds(60), new CountingInitializer());
        VmPlot plot = VmPlot.germinate(UUID.randomUUID(), UUID.randomUUID(), SeedlingSpec.from(VmSpec.small()));
        p.plantSubstrate(plot).join();

        CompletableFuture<Void> result = p.uproot(plot);

        assertThatThrownBy(result::join)
            .isInstanceOf(CompletionException.class)
            .hasMessageContaining(String.valueOf(NeverExitsProcess.PID));
    }

    /**
     * Stands in for a QEMU process that SIGKILL cannot dislodge: {@link #toHandle()} returns a
     * handle reporting {@code isAlive() == true} forever, whose {@code onExit()} never completes.
     * Overriding {@code toHandle()} is the documented extension point; the other abstract members
     * just satisfy the compiler.
     */
    private static class NeverExitsProcess extends Process {
        static final long PID = 999_999_999L;
        private final ProcessHandle handle = new NeverExitsProcessHandle();

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() {
            throw new UnsupportedOperationException("not exercised by uproot");
        }

        @Override
        public int exitValue() {
            throw new IllegalThreadStateException("process has not exited");
        }

        @Override
        public void destroy() {
        }

        @Override
        public long pid() {
            return PID;
        }

        @Override
        public ProcessHandle toHandle() {
            return handle;
        }
    }

    private static class NeverExitsProcessHandle implements ProcessHandle {
        @Override
        public long pid() {
            return NeverExitsProcess.PID;
        }

        @Override
        public Optional<ProcessHandle> parent() {
            return Optional.empty();
        }

        @Override
        public Stream<ProcessHandle> children() {
            return Stream.empty();
        }

        @Override
        public Stream<ProcessHandle> descendants() {
            return Stream.empty();
        }

        @Override
        public Info info() {
            return new Info() {
                @Override
                public Optional<String> command() {
                    return Optional.empty();
                }

                @Override
                public Optional<String> commandLine() {
                    return Optional.empty();
                }

                @Override
                public Optional<String[]> arguments() {
                    return Optional.empty();
                }

                @Override
                public Optional<Instant> startInstant() {
                    return Optional.empty();
                }

                @Override
                public Optional<Duration> totalCpuDuration() {
                    return Optional.empty();
                }

                @Override
                public Optional<String> user() {
                    return Optional.empty();
                }
            };
        }

        @Override
        public CompletableFuture<ProcessHandle> onExit() {
            return new CompletableFuture<>(); // never completes — the process never exits
        }

        @Override
        public boolean supportsNormalTermination() {
            return false;
        }

        @Override
        public boolean destroy() {
            return false;
        }

        @Override
        public boolean destroyForcibly() {
            return true; // signal "sent" but has no effect, as if the process ignored SIGKILL
        }

        @Override
        public boolean isAlive() {
            return true;
        }

        @Override
        public int compareTo(ProcessHandle o) {
            return Long.compare(pid(), o.pid());
        }
    }
}
