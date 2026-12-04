package dev.orchard.roots.repository;

import dev.orchard.roots.entity.ProviderInstanceEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ProviderInstanceRepository extends JpaRepository<ProviderInstanceEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ProviderInstanceEntity p where p.id = :id")
    Optional<ProviderInstanceEntity> findForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ProviderInstanceEntity p order by p.id")
    List<ProviderInstanceEntity> findAllForUpdate();

    @Query("select p.id from ProviderInstanceEntity p where p.isDefault = true")
    List<UUID> findDefaultIds();

    @Modifying(clearAutomatically = true)
    @Query("update ProviderInstanceEntity p set p.isDefault = false, p.version = p.version + 1 where p.isDefault = true")
    int demoteDefault();
}
