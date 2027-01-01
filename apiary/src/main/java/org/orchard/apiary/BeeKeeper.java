package org.orchard.apiary;

import org.orchard.core.model.Bee;
import org.orchard.core.model.BeeHealth;
import org.orchard.core.model.BeeSpec;
import org.orchard.core.model.BeeType;
import org.orchard.vine.CommandRunner;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Extension point managing Bees (devcontainer runtimes).
 * Implementations handle lifecycle operations specific to a {@link BeeType}.
 */
public interface BeeKeeper {

    BeeType getBeeType();

    CompletableFuture<Bee> install(Bee bee, BeeSpec spec, CommandRunner runner, String workspaceRoot);

    CompletableFuture<Bee> release(Bee bee, CommandRunner runner, String workspaceRoot);

    CompletableFuture<Bee> smoke(Bee bee, CommandRunner runner);

    CompletableFuture<BeeHealth> inspect(Bee bee, CommandRunner runner);

    Map<String, String> prerequisites();

    default boolean launchedByCultivator() {
        return false;
    }
}
