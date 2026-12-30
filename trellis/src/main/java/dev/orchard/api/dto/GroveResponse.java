package dev.orchard.api.dto;

import dev.orchard.core.model.FailureReason;
import dev.orchard.core.model.Fruit;
import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

public record GroveResponse(
    UUID id,
    String name,
    String repositoryUrl,
    String branch,
    String commitSha,
    GroveState state,
    String sshConnectionString,
    PlotInfo plot,
    List<FruitInfo> fruits,
    Instant plantedAt,
    Instant lastAccessedAt,
    List<SecretWarning> missingSecrets,
    FailureReason failureReason,
    AcornHealth acorn
) {
    public record FruitInfo(
        UUID id,
        String state,
        String containerId,
        String containerName,
        String serviceName
    ) {}

    /**
     * Returns the primary fruit info (first in the list) for backward compatibility.
     */
    public FruitInfo primaryFruit() {
        return fruits != null && !fruits.isEmpty() ? fruits.getFirst() : null;
    }

    public static GroveResponse fromModel(Grove grove, String sshConnectionString,
                                          Function<UUID, Optional<String>> providerName) {
        return fromModel(grove, sshConnectionString, List.of(), providerName);
    }

    public static GroveResponse fromModel(Grove grove, String sshConnectionString, List<SecretWarning> missingSecrets,
                                          Function<UUID, Optional<String>> providerName) {
        List<FruitInfo> fruitInfos = List.of();
        if (grove.fruits() != null && !grove.fruits().isEmpty()) {
            fruitInfos = grove.fruits().stream()
                .map(f -> new FruitInfo(
                    f.id(),
                    f.state().name(),
                    f.containerId(),
                    f.containerName(),
                    f.serviceName()
                ))
                .toList();
        }

        return new GroveResponse(
            grove.id(),
            grove.name(),
            grove.repositoryUrl(),
            grove.branch(),
            grove.commitSha(),
            grove.state(),
            sshConnectionString,
            grove.plot() == null ? null : PlotInfo.from(grove.plot(), providerName),
            fruitInfos,
            grove.plantedAt(),
            grove.lastAccessedAt(),
            missingSecrets == null ? List.of() : missingSecrets,
            grove.failureReason(),
            null
        );
    }

    public GroveResponse withAcorn(AcornHealth health) {
        return new GroveResponse(id, name, repositoryUrl, branch, commitSha, state, sshConnectionString, plot,
            fruits, plantedAt, lastAccessedAt, missingSecrets, failureReason, health);
    }
}
