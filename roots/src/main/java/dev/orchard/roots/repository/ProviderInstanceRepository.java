package dev.orchard.roots.repository;

import dev.orchard.core.model.ProviderType;
import dev.orchard.roots.entity.ProviderInstanceEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface ProviderInstanceRepository extends JpaRepository<ProviderInstanceEntity, UUID> {
    boolean existsByName(String name);
    boolean existsByNameAndIdNot(String name, UUID id);
    List<ProviderInstanceEntity> findByType(ProviderType type);
}
