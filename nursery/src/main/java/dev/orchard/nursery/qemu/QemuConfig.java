package dev.orchard.nursery.qemu;

import dev.orchard.core.model.PlotResources;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.nursery.MachineTypes;
import dev.orchard.nursery.ProviderConfiguration;
import dev.orchard.nursery.SshKeyed;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Configuration for the QEMU seedling provider.
 *
 */
public record QemuConfig(
    Path qemuBinary,
    Path qemuImgBinary,
    Path baseImagePath,
    Path vmStoragePath,
    Path cloudInitTemplatePath,
    int sshPortRangeStart,
    int sshPortRangeEnd,
    int vncPortRangeStart,
    Map<Integer, QemuConfig.MachineShape> machineTypeMapping,
    boolean enableKvm,
    String sshPublicKey,
    String serialOutput,
    boolean autoProvision,
    Path sshKeyPath
) implements ProviderConfiguration<QemuGroveProvider>, SshKeyed, MachineTypes<QemuConfig.MachineShape> {

    public record MachineShape(int memoryMb, int diskGb) {
    }

    private static final Map<Integer, MachineShape> DEFAULT_MACHINE_TYPES =
        Stream.of(PlotSizes.DEFAULT.small(), PlotSizes.DEFAULT.medium(), PlotSizes.DEFAULT.large())
            .collect(Collectors.toUnmodifiableMap(PlotResources::cpuCores,
                r -> new MachineShape(r.memoryMb(), r.diskGb())));

    public QemuConfig {
        if (machineTypeMapping == null) {
            machineTypeMapping = DEFAULT_MACHINE_TYPES;
        }
    }

    @Override
    public MachineShape defaultMachineType() {
        return DEFAULT_MACHINE_TYPES.get(PlotSizes.DEFAULT.small().cpuCores());
    }

    public static QemuConfig platformDefaults() {
        return new QemuConfig(
            QemuPlatformDefaults.defaultQemuBinary(),
            QemuPlatformDefaults.defaultQemuImgBinary(),
            QemuPlatformDefaults.defaultBaseImagePath(),
            QemuPlatformDefaults.defaultVmStoragePath(),
            Path.of("/tmp/orchard/cloud-init"),
            49152,
            49999,
            5900,
            DEFAULT_MACHINE_TYPES,
            QemuPlatformDefaults.defaultEnableKvm(),
            "",
            QemuPlatformDefaults.defaultSerialOutput(),
            true,
            QemuPlatformDefaults.defaultSshKeyPath()
        );
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private Path qemuBinary = Path.of("/usr/bin/qemu-system-x86_64");
        private Path qemuImgBinary = Path.of("/usr/bin/qemu-img");
        private Path baseImagePath = Path.of("/var/lib/orchard/images/base.qcow2");
        private Path vmStoragePath = Path.of("/var/lib/orchard/vms");
        private Path cloudInitTemplatePath = Path.of("/etc/orchard/cloud-init");
        private int sshPortRangeStart = 10022;
        private int sshPortRangeEnd = 10122;
        private int vncPortRangeStart = 5900;
        private Map<Integer, MachineShape> machineTypeMapping = DEFAULT_MACHINE_TYPES;
        private boolean enableKvm = true;
        private String sshPublicKey = "";
        private String serialOutput = "stdio";
        private boolean autoProvision = true;
        private Path sshKeyPath = QemuPlatformDefaults.defaultSshKeyPath();

        public Builder qemuBinary(Path path) { this.qemuBinary = path; return this; }
        public Builder qemuImgBinary(Path path) { this.qemuImgBinary = path; return this; }
        public Builder baseImagePath(Path path) { this.baseImagePath = path; return this; }
        public Builder vmStoragePath(Path path) { this.vmStoragePath = path; return this; }
        public Builder cloudInitTemplatePath(Path path) { this.cloudInitTemplatePath = path; return this; }
        public Builder sshPortRangeStart(int port) { this.sshPortRangeStart = port; return this; }
        public Builder sshPortRangeEnd(int port) { this.sshPortRangeEnd = port; return this; }
        public Builder vncPortRangeStart(int port) { this.vncPortRangeStart = port; return this; }
        public Builder machineTypeMapping(Map<Integer, MachineShape> mapping) { this.machineTypeMapping = mapping; return this; }
        public Builder enableKvm(boolean enable) { this.enableKvm = enable; return this; }
        public Builder sshPublicKey(String key) { this.sshPublicKey = key; return this; }
        public Builder serialOutput(String serialOutput) { this.serialOutput = serialOutput; return this; }
        public Builder autoProvision(boolean autoProvision) { this.autoProvision = autoProvision; return this; }
        public Builder sshKeyPath(Path sshKeyPath) { this.sshKeyPath = sshKeyPath; return this; }

        public QemuConfig build() {
            return new QemuConfig(qemuBinary, qemuImgBinary, baseImagePath, vmStoragePath,
                cloudInitTemplatePath, sshPortRangeStart, sshPortRangeEnd, vncPortRangeStart, machineTypeMapping, enableKvm,
                sshPublicKey, serialOutput, autoProvision, sshKeyPath);
        }
    }

    @Override
    public Map<String, Object> relocatingFields() {
        return Collections.singletonMap("vmStoragePath", vmStoragePath);
    }
}
