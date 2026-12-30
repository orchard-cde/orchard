package dev.orchard.nursery.qemu;

import dev.orchard.nursery.CloudInitTemplate;
import dev.orchard.nursery.DevcontainerCliConfig;
import dev.orchard.nursery.woodshed.WoodshedSettings;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Smoke coverage for the QEMU cloud-init classpath template. Mirrors {@code Ec2UserDataTest}'s
 * style — verifies the rendered YAML contains the runtime-injected ssh key + CLI version
 * and the nodejs / devcontainer install lines that bootstrap each VM plot.
 */
class QemuCloudInitTemplateTest {

    private static final String TEMPLATE_PATH = "/cloud-init/qemu.yaml.tpl";
    private static final String PUBLIC_KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5testkey orchard@host";
    private static final String CLI_VERSION = "0.87.0";
    private static final String SSH_BLOCK = "    ssh_authorized_keys:\n      - " + PUBLIC_KEY + "\n";

    @Test
    void render_installsNodejsAndPinnedDevcontainerCli() {
        String yaml = CloudInitTemplate.render(TEMPLATE_PATH, Map.of(
            "ssh_authorized_keys_block", "    ssh_authorized_keys:\n      - " + PUBLIC_KEY + "\n",
            "cli_version", CLI_VERSION,
            "woodshed_write_files", "",
            "woodshed_boot_check", ""
        ));

        assertThat(yaml)
            .contains("apt-get install -y nodejs")
            .contains("npm install -g @devcontainers/cli@" + CLI_VERSION);
    }

    @Test
    void render_includesInjectedSshPublicKey() {
        String sshBlock = "    ssh_authorized_keys:\n      - " + PUBLIC_KEY + "\n";
        String yaml = CloudInitTemplate.render(TEMPLATE_PATH, Map.of(
            "ssh_authorized_keys_block", sshBlock,
            "cli_version", CLI_VERSION,
            "woodshed_write_files", "",
            "woodshed_boot_check", ""
        ));

        assertThat(yaml)
            .startsWith("#cloud-config\n")
            .contains("ssh_authorized_keys:")
            .contains("- " + PUBLIC_KEY);
    }

    @Test
    void render_omitsSshBlockWhenSubstitutionIsEmpty() {
        String yaml = CloudInitTemplate.render(TEMPLATE_PATH, Map.of(
            "ssh_authorized_keys_block", "",
            "cli_version", CLI_VERSION,
            "woodshed_write_files", "",
            "woodshed_boot_check", ""
        ));

        assertThat(yaml).doesNotContain("ssh_authorized_keys");
        // shell line must flow directly into packages: with no blank line between
        assertThat(yaml).contains("shell: /bin/bash\npackages:");
    }

    @Test
    void render_withoutWoodshedIsUnchanged() {
        assertThat(userData(null, "")).isEqualTo(expectedWithoutWoodshed(""));
        assertThat(userData(null, SSH_BLOCK)).isEqualTo(expectedWithoutWoodshed(SSH_BLOCK));
    }

    @Test
    void render_withWoodshedParsesWithAndWithoutSshKeys() {
        for (String sshBlock : List.of("", SSH_BLOCK)) {
            Map<String, Object> document = new Yaml().load(userData("http://10.0.2.2:5050", sshBlock));

            assertThat(document).containsOnlyKeys("users", "write_files", "packages", "runcmd");
            assertThat((List<?>) document.get("write_files")).hasSize(4);
            assertThat((List<Object>) document.get("packages")).containsExactly("docker.io", "git", "curl");
            List<String> runcmd = (List<String>) document.get("runcmd");
            assertThat(runcmd.getFirst())
                .startsWith("curl -fsS --max-time 5 ")
                .contains("/etc/docker/certs.d/docker.io/hosts.toml",
                    "/etc/docker/certs.d/mcr.microsoft.com/hosts.toml",
                    "/etc/docker/certs.d/ghcr.io/hosts.toml");
            assertThat(runcmd.get(1)).isEqualTo("curl -fsSL https://deb.nodesource.com/setup_20.x | bash -");
        }
    }

    private static String userData(String woodshedUrl, String sshBlock) {
        return new DefaultQemuCommands(QemuConfig.builder().build(), new DevcontainerCliConfig(CLI_VERSION, 0, 0),
            new WoodshedSettings(woodshedUrl, null, null, null)).userData(sshBlock);
    }

    private static String expectedWithoutWoodshed(String sshBlock) {
        return """
            #cloud-config
            users:
              - name: cultivator
                sudo: ALL=(ALL) NOPASSWD:ALL
                shell: /bin/bash
            %spackages:
              - docker.io
              - git
              - curl
            runcmd:
              - curl -fsSL https://deb.nodesource.com/setup_20.x | bash -
              - apt-get install -y nodejs
              - npm install -g @devcontainers/cli@0.87.0
              - systemctl enable docker
              - systemctl start docker
              - usermod -aG docker cultivator
              - mkdir -p /workspace
              - chown cultivator:cultivator /workspace
            """.formatted(sshBlock);
    }
}
