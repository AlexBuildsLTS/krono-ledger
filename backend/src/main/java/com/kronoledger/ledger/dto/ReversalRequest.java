package com.kronoledger.ledger.dto;

import jakarta.validation.constraints.Size;

public record ReversalRequest(
        @Size(max = 255) String reason
) {}
