package com.kronoledger.account;

import com.kronoledger.account.dto.AccountResponse;
import com.kronoledger.account.dto.CreateAccountRequest;
import com.kronoledger.account.dto.UpdateAccountStatusRequest;
import com.kronoledger.security.TenantPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/accounts")
@Tag(name = "Accounts", description = "Multi-currency ledger account management")
public class AccountController {

    private final AccountService accountService;

    public AccountController(AccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping
    @Operation(summary = "Create a ledger account")
    public ResponseEntity<AccountResponse> createAccount(
            @AuthenticationPrincipal TenantPrincipal principal,
            @Valid @RequestBody CreateAccountRequest request
    ) {
        AccountResponse created = accountService.createAccount(principal.tenantId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping
    @Operation(summary = "List tenant accounts")
    public List<AccountResponse> listAccounts(@AuthenticationPrincipal TenantPrincipal principal) {
        return accountService.listAccounts(principal.tenantId());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get account by ID")
    public AccountResponse getAccount(
            @AuthenticationPrincipal TenantPrincipal principal,
            @PathVariable UUID id
    ) {
        return accountService.getAccount(principal.tenantId(), id);
    }

    @PatchMapping("/{id}/status")
    @Operation(summary = "Update account status (ACTIVE, FROZEN, CLOSED)")
    public AccountResponse updateStatus(
            @AuthenticationPrincipal TenantPrincipal principal,
            @PathVariable UUID id,
            @Valid @RequestBody UpdateAccountStatusRequest request
    ) {
        return accountService.updateStatus(principal.tenantId(), id, request.status());
    }
}
