package dev.orchard.roots.repository;

import dev.orchard.roots.entity.ProviderInstanceEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface ProviderInstanceRepository extends JpaRepository<ProviderInstanceEntity, UUID> {
}
