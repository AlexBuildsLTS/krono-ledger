package com.kronoledger.security;

import java.util.List;
import java.util.UUID;

public record TenantPrincipal(
        UUID tenantId,
        UUID apiKeyId,
        String keyPrefix,
        List<String> scopes
) {}
