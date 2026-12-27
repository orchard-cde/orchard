package dev.orchard.nursery.aws;

import dev.orchard.nursery.MachineTypes;
import dev.orchard.nursery.ProviderConfiguration;
import dev.orchard.nursery.SshKeyed;
import dev.orchard.nursery.woodshed.Woodshed;
import dev.orchard.nursery.woodshed.WoodshedDefaults;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

/**
 * Configuration for the AWS EC2 seedling provider.
 *
 * @param region              AWS region (e.g., "us-east-1")
 * @param amiId               AMI ID for the base VM image (vanilla Ubuntu LTS recommended; cloud-init does the rest)
 * @param keyPairName         EC2 key pair name for SSH access (must match {@code sshKeyPath})
 * @param securityGroupId     Security group allowing SSH (port 22) and application ports
 * @param subnetId            VPC subnet to launch instances into
 * @param machineTypeMapping  Maps CPU core count to EC2 instance type (e.g., 2 -> "t3.small")
 * @param ipMode              How to select the instance's IP address for SSH
 * @param sshKeyPath          Path to the orchard private SSH key. The matching public key
 *                            ({@code <sshKeyPath>.pub}) is injected into cloud-init.
 *                            May be {@code null}; in that case {@code Ec2GroveProvider.isAvailable()}
 *                            returns false rather than throwing at construction time.
 * @param woodshedUrl         base URL of the Woodshed image cache as the instance reaches it; null leaves it
 *                            to {@link WoodshedDefaults}, and it is off when that is null too
 * @param woodshedRegistries  comma-separated registry hosts to pull through Woodshed; null leaves it to
 *                            {@link WoodshedDefaults}, then to {@link #woodshedRegistriesOrDefault()}
 */
public record Ec2Config(
    String region,
    String amiId,
    String keyPairName,
    String securityGroupId,
    String subnetId,
    Map<Integer, String> machineTypeMapping,
    IpMode ipMode,
    Path sshKeyPath,
    String woodshedUrl,
    String woodshedRegistries
) implements ProviderConfiguration<Ec2GroveProvider>, MachineTypes<String>, SshKeyed {

    static final Map<Integer, String> DEFAULT_MACHINE_TYPES = Map.of(
        2, "t3.small",
        4, "t3.medium",
        8, "t3.xlarge"
    );

    public Ec2Config {
        if (machineTypeMapping == null) {
            machineTypeMapping = DEFAULT_MACHINE_TYPES;
        }
        woodshedUrl = Woodshed.normalizeUrl("woodshedUrl", woodshedUrl);
        woodshedRegistries = Woodshed.validateRegistries("woodshedRegistries", woodshedRegistries);
    }

    /** This configuration with each unset Woodshed value taken from the deployment; not for storing. */
    public Ec2Config withWoodshedDefaults(WoodshedDefaults defaults) {
        return new Ec2Config(region, amiId, keyPairName, securityGroupId, subnetId, machineTypeMapping, ipMode,
            sshKeyPath,
            woodshedUrl != null ? woodshedUrl : defaults.url(),
            woodshedRegistries != null ? woodshedRegistries : defaults.registries());
    }

    public String woodshedRegistriesOrDefault() {
        return Woodshed.registriesOrDefault(woodshedRegistries);
    }

    @Override
    public String defaultMachineType() {
        return DEFAULT_MACHINE_TYPES.get(2);
    }

    /**
     * Selects the IP address used for SSH connections to instances.
     */
    public enum IpMode {
        /** Prefer public IP; fall back to private if no public IP exists. */
        AUTO,
        /** Require a public IP; fail provisioning if none exists. */
        PUBLIC,
        /** Always use the private IP (orchard must run inside the VPC). */
        PRIVATE;

        /**
         * Parses a string into an {@link IpMode}, defaulting to {@link #AUTO} when
         * null or blank. Spring property binding uses this for {@code ip-mode}.
         */
        public static IpMode parse(String value) {
            if (value == null || value.isBlank()) {
                return AUTO;
            }
            try {
                return IpMode.valueOf(value.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                    "Invalid ip-mode '" + value + "'. Valid values: AUTO, PUBLIC, PRIVATE", e);
            }
        }
    }

    @Override
    public Map<String, Object> relocatingFields() {
        return Collections.singletonMap("region", region);
    }
}
