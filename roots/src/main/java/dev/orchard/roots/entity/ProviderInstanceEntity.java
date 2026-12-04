package dev.orchard.roots.entity;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import dev.orchard.harvest.ProviderConfigSerializer;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "provider_instances")
public class ProviderInstanceEntity {

    private static final ProviderConfigSerializer configSerializer = new ProviderConfigSerializer();

    @Id
    private UUID id;

    @Column(nullable = false, unique = true)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ProviderType type;

    @Column(name = "config_json", columnDefinition = "TEXT", nullable = false)
    private String configJson;

    @Column(name = "is_default", nullable = false)
    private boolean isDefault;

    @Version
    private long version;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected ProviderInstanceEntity() {}

    public static ProviderInstanceEntity fromModel(ProviderInstance instance) {
        ProviderInstanceEntity entity = new ProviderInstanceEntity();
        entity.id = instance.id();
        entity.name = instance.name();
        entity.type = instance.type();
        entity.configJson = configSerializer.serialize(instance.config());
        entity.isDefault = instance.isDefault();
        entity.version = instance.version();
        entity.createdAt = instance.createdAt();
        entity.updatedAt = instance.updatedAt();
        return entity;
    }

    public ProviderInstance toModel() {
        return new ProviderInstance(id, name, type, configSerializer.deserialize(configJson),
            isDefault, version, createdAt, updatedAt);
    }

    public void reconfigure(String name, Map<String, Object> config, Instant updatedAt) {
        this.name = name;
        this.configJson = configSerializer.serialize(config);
        this.updatedAt = updatedAt;
    }

    public void markDefault() {
        this.isDefault = true;
    }

    public UUID getId() { return id; }
    public String getName() { return name; }
    public ProviderType getType() { return type; }
    public boolean isDefault() { return isDefault; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
