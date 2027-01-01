package org.orchard.roots.entity;

import org.orchard.core.model.Fruit;
import org.orchard.core.model.Seed;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FruitEntityTest {

    @Test
    void roundTrip_preservesComposeProjectName() {
        Seed seed = Seed.devcontainer().image("ubuntu").build();
        Fruit fruit = Fruit.bud(UUID.randomUUID(), UUID.randomUUID(), seed).withComposeProjectName("p1");

        assertThat(FruitEntity.fromModel(fruit).toModel().composeProjectName()).isEqualTo("p1");
    }

    @Test
    void roundTrip_preservesWorkspaceFolderAndRemoteUser() {
        Seed seed = Seed.devcontainer().image("ubuntu").build();
        Fruit fruit = Fruit.bud(UUID.randomUUID(), UUID.randomUUID(), seed).withRemoteEnv("/workspaces/repo", "vscode");

        Fruit restored = FruitEntity.fromModel(fruit).toModel();

        assertThat(restored.workspaceFolder()).isEqualTo("/workspaces/repo");
        assertThat(restored.remoteUser()).isEqualTo("vscode");
    }
}
