package dev.orchard.nursery.qemu;

import dev.orchard.core.model.PlotResources;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.nursery.MachineTypes;
import dev.orchard.nursery.ProviderConfiguration;
import dev.orchard.nursery.SshKeyed;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Configuration for the QEMU seedling provider.
 *
 * @param woodshedUrl        base URL of the Woodshed image cache as the VM reaches it; null leaves it to
 *                           {@link WoodshedDefaults}, and it is off when that is null too
 * @param woodshedRegistries comma-separated registry hosts to pull through Woodshed; null leaves it to
 *                           {@link WoodshedDefaults}, then to {@link #woodshedRegistriesOrDefault()}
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
    Path sshKeyPath,
    String woodshedUrl,
    String woodshedRegistries
) implements ProviderConfiguration<QemuGroveProvider>, SshKeyed, MachineTypes<QemuConfig.MachineShape> {

    public record MachineShape(int memoryMb, int diskGb) {
    }

    private static final Map<Integer, MachineShape> DEFAULT_MACHINE_TYPES =
        Stream.of(PlotSizes.DEFAULT.small(), PlotSizes.DEFAULT.medium(), PlotSizes.DEFAULT.large())
            .collect(Collectors.toUnmodifiableMap(PlotResources::cpuCores,
                r -> new MachineShape(r.memoryMb(), r.diskGb())));

    private static final String DEFAULT_WOODSHED_REGISTRIES = "docker.io,mcr.microsoft.com,ghcr.io";

    // Both values end up in cloud-init YAML, shell arguments and path segments, so matching is strict:
    // no registry label may be empty, "..", or start with a hyphen.
    private static final String LABEL = "[a-z0-9]++(?:-++[a-z0-9]++)*+";
    private static final String PORT = "(?::(?<port>[0-9]{1,5}))?";
    private static final Pattern WOODSHED_URL = Pattern.compile("https?://[A-Za-z0-9.\\-]+" + PORT + "/?");
    private static final Pattern REGISTRY = Pattern.compile(LABEL + "(?:\\." + LABEL + ")*+" + PORT);

    public QemuConfig {
        if (machineTypeMapping == null) {
            machineTypeMapping = DEFAULT_MACHINE_TYPES;
        }
        woodshedUrl = normalizeWoodshedUrl("woodshedUrl", woodshedUrl);
        woodshedRegistries = validateWoodshedRegistries("woodshedRegistries", woodshedRegistries);
    }

    static String normalizeWoodshedUrl(String name, String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        if (!matchesWithValidPort(WOODSHED_URL, url)) {
            throw new IllegalArgumentException(name + " must be http(s)://host[:port] without a path, port 1-65535");
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    static String validateWoodshedRegistries(String name, String registries) {
        if (registries == null) {
            return null;
        }
        for (String registry : registries.split(",", -1)) {
            if (!matchesWithValidPort(REGISTRY, registry)) {
                throw new IllegalArgumentException(
                    name + " must be a comma-separated list of lowercase host[:port] without spaces, port 1-65535");
            }
        }
        return registries;
    }

    private static boolean matchesWithValidPort(Pattern pattern, String value) {
        Matcher matcher = pattern.matcher(value);
        if (!matcher.matches()) {
            return false;
        }
        String port = matcher.group("port");
        if (port == null) {
            return true;
        }
        int number = Integer.parseInt(port);
        return number >= 1 && number <= 65535;
    }

    /** This configuration with each unset Woodshed value taken from the deployment; not for storing. */
    public QemuConfig withWoodshedDefaults(WoodshedDefaults defaults) {
        return new QemuConfig(qemuBinary, qemuImgBinary, baseImagePath, vmStoragePath,
            cloudInitTemplatePath, sshPortRangeStart, sshPortRangeEnd, vncPortRangeStart, machineTypeMapping, enableKvm,
            sshPublicKey, serialOutput, autoProvision, sshKeyPath,
            woodshedUrl != null ? woodshedUrl : defaults.url(),
            woodshedRegistries != null ? woodshedRegistries : defaults.registries());
    }

    public String woodshedRegistriesOrDefault() {
        return woodshedRegistries != null ? woodshedRegistries : DEFAULT_WOODSHED_REGISTRIES;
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
            QemuPlatformDefaults.defaultSshKeyPath(),
            null,
            null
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
        private String woodshedUrl;
        private String woodshedRegistries;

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
        public Builder woodshedUrl(String woodshedUrl) { this.woodshedUrl = woodshedUrl; return this; }
        public Builder woodshedRegistries(String registries) { this.woodshedRegistries = registries; return this; }

        public QemuConfig build() {
            return new QemuConfig(qemuBinary, qemuImgBinary, baseImagePath, vmStoragePath,
                cloudInitTemplatePath, sshPortRangeStart, sshPortRangeEnd, vncPortRangeStart, machineTypeMapping, enableKvm,
                sshPublicKey, serialOutput, autoProvision, sshKeyPath, woodshedUrl, woodshedRegistries);
        }
    }

    @Override
    public Map<String, Object> relocatingFields() {
        return Collections.singletonMap("vmStoragePath", vmStoragePath);
    }
}
