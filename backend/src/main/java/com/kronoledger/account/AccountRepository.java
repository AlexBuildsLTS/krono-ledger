package com.kronoledger.account;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends JpaRepository<AccountEntity, UUID> {

    List<AccountEntity> findByTenantIdOrderByCreatedAtAsc(UUID tenantId);

    Optional<AccountEntity> findByIdAndTenantId(UUID id, UUID tenantId);

    boolean existsByTenantIdAndExternalRef(UUID tenantId, String externalRef);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM AccountEntity a WHERE a.tenantId = :tenantId AND a.id IN :ids ORDER BY a.id ASC")
    List<AccountEntity> findAllForUpdateOrdered(
            @Param("tenantId") UUID tenantId,
            @Param("ids") List<UUID> ids
    );
}
