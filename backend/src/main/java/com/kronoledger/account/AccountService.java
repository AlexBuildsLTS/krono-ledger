package com.kronoledger.account;

import com.kronoledger.account.dto.AccountResponse;
import com.kronoledger.account.dto.CreateAccountRequest;
import com.kronoledger.common.error.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accountRepository;

    public AccountService(AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
    }

    @Transactional
    public AccountResponse createAccount(UUID tenantId, CreateAccountRequest request) {
        String normalizedRef = request.externalRef().trim();
        if (accountRepository.existsByTenantIdAndExternalRef(tenantId, normalizedRef)) {
            throw new DomainException.DuplicateResource(
                    "Account with externalRef '" + normalizedRef + "' already exists"
            );
        }

        AccountEntity entity = new AccountEntity(
                UUID.randomUUID(),
                tenantId,
                normalizedRef,
                request.name().trim(),
                request.accountType(),
                request.currency(),
                request.allowNegative(),
                Instant.now()
        );

        return AccountResponse.from(accountRepository.save(entity));
    }

    @Transactional(readOnly = true)
    public List<AccountResponse> listAccounts(UUID tenantId) {
        return accountRepository.findByTenantIdOrderByCreatedAtAsc(tenantId)
                .stream()
                .map(AccountResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public AccountResponse getAccount(UUID tenantId, UUID accountId) {
        return accountRepository.findByIdAndTenantId(accountId, tenantId)
                .map(AccountResponse::from)
                .orElseThrow(() -> new DomainException.ResourceNotFound(
                        "Account not found: " + accountId
                ));
    }

    @Transactional
    public AccountResponse updateStatus(UUID tenantId, UUID accountId, AccountStatus newStatus) {
        AccountEntity entity = accountRepository.findByIdAndTenantId(accountId, tenantId)
                .orElseThrow(() -> new DomainException.ResourceNotFound(
                        "Account not found: " + accountId
                ));
        entity.setStatus(newStatus);
        return AccountResponse.from(accountRepository.save(entity));
    }
}
