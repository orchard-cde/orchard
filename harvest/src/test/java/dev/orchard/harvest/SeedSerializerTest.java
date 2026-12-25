package dev.orchard.harvest;

import dev.orchard.core.model.DevcontainerSeed;
import dev.orchard.core.model.LifecycleCommand;
import dev.orchard.core.model.Seed;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SeedSerializerTest {

    private final SeedSerializer serializer = new SeedSerializer();

    @Test
    void roundTrip_writesAtTypeAndDeserializesToDevcontainerSeed() {
        DevcontainerSeed original = DevcontainerSeed.devcontainer()
            .name("test")
            .image("ubuntu:22.04")
            .build();

        String json = serializer.serialize(original);
        assertThat(json).contains("\"@type\"");
        assertThat(json).contains("devcontainer");

        assertThat(json).contains("\"name\"");

        Seed deserialized = serializer.deserialize(json);
        assertThat(deserialized).isInstanceOf(DevcontainerSeed.class);
        assertThat(deserialized.name()).isEqualTo("test");
        assertThat(deserialized.image()).isEqualTo("ubuntu:22.04");
    }

    @Test
    void deserialize_legacyRowWithoutAtType_fallsBackToDevcontainerSeed() {
        // Rows persisted before the @type discriminator was added have no @type field
        String legacyJson = """
                {
                  "name": "old-workspace",
                  "image": "mcr.microsoft.com/devcontainers/base:ubuntu",
                  "forwardPorts": ["8080"],
                  "containerEnv": {}
                }""";

        Seed deserialized = serializer.deserialize(legacyJson);
        assertThat(deserialized).isInstanceOf(DevcontainerSeed.class);
        assertThat(deserialized.name()).isEqualTo("old-workspace");
        assertThat(deserialized.image()).isEqualTo("mcr.microsoft.com/devcontainers/base:ubuntu");
    }

    @Test
    void roundTrip_preservesSequentialLifecycleCommand() {
        DevcontainerSeed original = DevcontainerSeed.devcontainer()
            .name("ws")
            .image("ubuntu:22.04")
            .postCreateCommand(new LifecycleCommand.Sequential(List.of("npm install")))
            .build();

        Seed deserialized = serializer.deserialize(serializer.serialize(original));
        assertThat(deserialized).isInstanceOf(DevcontainerSeed.class);
        assertThat(((DevcontainerSeed) deserialized).postCreateCommand())
            .isEqualTo(new LifecycleCommand.Sequential(List.of("npm install")));
    }

    /** The shape 0.8.0 stored. */
    @Test
    void deserialize_storedCommands() {
        DevcontainerSeed seed = (DevcontainerSeed) serializer.deserialize("""
            {"@type":"devcontainer",
             "onCreateCommand":{"@type":"sequential","args":["npm install"]},
             "postStartCommand":{"@type":"parallel","steps":{"server":["npm","start"]}}}""");

        assertThat(seed.onCreateCommand()).isEqualTo(new LifecycleCommand.Sequential(List.of("npm install")));
        assertThat(seed.postStartCommand())
            .isEqualTo(new LifecycleCommand.Parallel(Map.of("server", List.of("npm", "start"))));
    }

    @Test
    void roundTrip_preservesParallelLifecycleCommand() {
        DevcontainerSeed original = DevcontainerSeed.devcontainer()
            .name("ws")
            .image("ubuntu:22.04")
            .postStartCommand(new LifecycleCommand.Parallel(
                Map.of("server", List.of("npm", "run", "dev"))))
            .build();

        Seed deserialized = serializer.deserialize(serializer.serialize(original));
        assertThat(((DevcontainerSeed) deserialized).postStartCommand())
            .isEqualTo(new LifecycleCommand.Parallel(
                Map.of("server", List.of("npm", "run", "dev"))));
    }
}
