package dev.orchard.nursery;

import java.nio.file.Path;

/** A provider configuration that reaches its VMs over SSH with a private key whose public half sits beside it. */
public interface SshKeyed {

    Path sshKeyPath();

    default Path publicKeyPath() {
        return Path.of(sshKeyPath() + ".pub");
    }
}
