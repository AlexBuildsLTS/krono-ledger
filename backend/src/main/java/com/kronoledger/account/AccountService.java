package com.kronoledger.account;

import com.kronoledger.account.dto.AccountResponse;
import com.kronoledger.account.dto.CreateAccountRequest;
import com.kronoledger.common.error.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Manages tenant-scoped ledger accounts and enforces account lifecycle invariants. */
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
                request.currency().trim(),
                request.allowNegative(),
                Instant.now()
        );

        try {
            return AccountResponse.from(accountRepository.saveAndFlush(entity));
        } catch (DataIntegrityViolationException ex) {
            // Handles races where two concurrent creates pass the existence check simultaneously.
            throw new DomainException.DuplicateResource(
                    "Account with externalRef '" + normalizedRef + "' already exists"
            );
        }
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

        if (entity.getStatus() == AccountStatus.CLOSED && newStatus != AccountStatus.CLOSED) {
            throw new DomainException.InvalidState("Closed accounts cannot be reopened");
        }
        if (newStatus == AccountStatus.CLOSED && entity.getBalanceMinor() != 0L) {
            throw new DomainException.InvalidState(
                    "Account balance must be zero before closing; current balance is " + entity.getBalanceMinor()
            );
        }

        entity.setStatus(newStatus);
        return AccountResponse.from(accountRepository.save(entity));
    }
}
