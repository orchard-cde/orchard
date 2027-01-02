package org.orchard.nursery.aws;

import org.orchard.nursery.CloudInitTemplate;
import org.orchard.nursery.woodshed.WoodshedCloudInit;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Renders the cloud-init {@code #cloud-config} YAML used to bootstrap an EC2 instance.
 * Pure function — no SDK calls. Loads the YAML body from the classpath template
 * {@code /cloud-init/aws.yaml.tpl} and substitutes its placeholders. The QEMU provider uses a sibling template
 * ({@code qemu.yaml.tpl}) via {@link CloudInitTemplate}.
 */
public final class Ec2UserData {

    private static final String TEMPLATE_PATH = "/cloud-init/aws.yaml.tpl";

    private Ec2UserData() {}

    /**
     * Renders cloud-init YAML for the given SSH public key and pinned
     * {@code @devcontainers/cli} version.
     *
     * @param publicKey          the orchard SSH public key, e.g. {@code ssh-ed25519 AAAA... orchard@host}
     * @param devcontainerCliVersion the npm version of {@code @devcontainers/cli} to install
     * @return raw YAML beginning with {@code #cloud-config\n}
     * @throws IllegalArgumentException if {@code publicKey} or {@code devcontainerCliVersion} is null or blank
     */
    public static String render(String publicKey, String devcontainerCliVersion) {
        return render(publicKey, List.of(), devcontainerCliVersion);
    }

    /**
     * Renders cloud-init YAML with the orchard SSH public key plus the cultivator's
     * registered public keys baked into {@code ssh_authorized_keys}.
     *
     * @param publicKey          the orchard SSH public key, e.g. {@code ssh-ed25519 AAAA... orchard@host}
     * @param registeredKeys     the cultivator's registered public keys, may be null/empty
     * @param devcontainerCliVersion the npm version of {@code @devcontainers/cli} to install
     * @return raw YAML beginning with {@code #cloud-config\n}
     * @throws IllegalArgumentException if {@code publicKey} or {@code devcontainerCliVersion} is null or blank
     */
    public static String render(String publicKey, List<String> registeredKeys,
                                String devcontainerCliVersion) {
        return render(publicKey, registeredKeys, devcontainerCliVersion, null, null);
    }

    /**
     * As {@link #render(String, List, String)}, with the instance's Docker pointed at Woodshed.
     *
     * @param woodshedUrl        null for no Woodshed
     * @param woodshedRegistries the registries pulled through it; both already validated
     */
    static String render(String publicKey, List<String> registeredKeys, String devcontainerCliVersion,
                         String woodshedUrl, String woodshedRegistries) {
        if (publicKey == null || publicKey.isBlank()) {
            throw new IllegalArgumentException("publicKey must not be null or blank");
        }
        if (devcontainerCliVersion == null || devcontainerCliVersion.isBlank()) {
            throw new IllegalArgumentException("devcontainerCliVersion must not be null or blank");
        }
        return CloudInitTemplate.render(TEMPLATE_PATH, Map.of(
            "ssh_authorized_keys_block", buildSshAuthorizedKeysBlock(publicKey, registeredKeys),
            "cli_version", devcontainerCliVersion,
            "woodshed_write_files", WoodshedCloudInit.writeFiles(woodshedUrl, woodshedRegistries),
            "woodshed_boot_check", WoodshedCloudInit.bootCheck(woodshedUrl, woodshedRegistries)
        ));
    }

    /**
     * Renders cloud-init YAML and Base64-encodes it for use as
     * {@link software.amazon.awssdk.services.ec2.model.RunInstancesRequest#userData()}.
     */
    public static String renderBase64(String publicKey, String devcontainerCliVersion) {
        return renderBase64(publicKey, List.of(), devcontainerCliVersion);
    }

    /**
     * Renders cloud-init YAML (with registered keys) and Base64-encodes it for use as
     * {@link software.amazon.awssdk.services.ec2.model.RunInstancesRequest#userData()}.
     */
    public static String renderBase64(String publicKey, List<String> registeredKeys,
                                      String devcontainerCliVersion) {
        return encode(render(publicKey, registeredKeys, devcontainerCliVersion));
    }

    static String encode(String userData) {
        return Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Builds the cloud-init {@code ssh_authorized_keys} block: the shared/orchard key plus
     * the cultivator's registered keys.
     */
    static String buildSshAuthorizedKeysBlock(String publicKey, List<String> registeredKeys) {
        List<String> keys = new ArrayList<>();
        keys.add(publicKey);
        if (registeredKeys != null) {
            registeredKeys.stream()
                .filter(key -> key != null && !key.isBlank())
                .forEach(keys::add);
        }
        StringBuilder block = new StringBuilder("    ssh_authorized_keys:\n");
        for (String key : keys) {
            block.append("      - ").append(key).append('\n');
        }
        return block.toString();
    }
}
