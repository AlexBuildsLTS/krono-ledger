package com.kronoledger.account;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

/** JPA repository for account metadata queries and lifecycle updates. */
public interface AccountRepository extends JpaRepository<AccountEntity, UUID> {

    List<AccountEntity> findByTenantIdOrderByCreatedAtAsc(UUID tenantId);

    Optional<AccountEntity> findByIdAndTenantId(UUID id, UUID tenantId);

    boolean existsByTenantIdAndExternalRef(UUID tenantId, String externalRef);
}
