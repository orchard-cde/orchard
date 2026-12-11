package dev.orchard.api.dto;

import jakarta.validation.constraints.NotBlank;

public record CreateGroveRequest(
    @NotBlank(message = "Repository URL is required")
    String repositoryUrl,

    String branch,

    String name,

    String machineSize,

    String serialOutput,

    String spec,

    /** A provider instance name or id; null or blank plants on the default instance. */
    String provider
) {
    /** Backward-compatible constructor for callers that predate {@code spec} (defaults it to {@code null} → AUTO). */
    public CreateGroveRequest(String repositoryUrl, String branch, String name, String machineSize, String serialOutput) {
        this(repositoryUrl, branch, name, machineSize, serialOutput, null, null);
    }

    public CreateGroveRequest(String repositoryUrl, String branch, String name, String machineSize,
                              String serialOutput, String spec) {
        this(repositoryUrl, branch, name, machineSize, serialOutput, spec, null);
    }

    public String branch() {
        return branch != null ? branch : "main";
    }

    public String machineSize() {
        return machineSize != null ? machineSize : "small";
    }
}
