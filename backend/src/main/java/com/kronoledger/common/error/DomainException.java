package com.kronoledger.common.error;

import org.springframework.http.HttpStatus;

public sealed abstract class DomainException extends RuntimeException {

    private final HttpStatus status;
    private final String errorCode;

    protected DomainException(HttpStatus status, String errorCode, String message) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public static final class ResourceNotFound extends DomainException {
        public ResourceNotFound(String message) {
            super(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", message);
        }
    }

    public static final class DuplicateResource extends DomainException {
        public DuplicateResource(String message) {
            super(HttpStatus.CONFLICT, "DUPLICATE_RESOURCE", message);
        }
    }

    public static final class InsufficientFunds extends DomainException {
        public InsufficientFunds(String message) {
            super(HttpStatus.UNPROCESSABLE_CONTENT, "INSUFFICIENT_FUNDS", message);
        }
    }

    public static final class CurrencyMismatch extends DomainException {
        public CurrencyMismatch(String message) {
            super(HttpStatus.UNPROCESSABLE_CONTENT, "CURRENCY_MISMATCH", message);
        }
    }

    public static final class InvalidTransfer extends DomainException {
        public InvalidTransfer(String message) {
            super(HttpStatus.BAD_REQUEST, "INVALID_TRANSFER", message);
        }
    }

    public static final class AccountInactive extends DomainException {
        public AccountInactive(String message) {
            super(HttpStatus.UNPROCESSABLE_CONTENT, "ACCOUNT_INACTIVE", message);
        }
    }

    public static final class IdempotencyConflict extends DomainException {
        public IdempotencyConflict(String message) {
            super(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS", message);
        }
    }

    public static final class IdempotencyPayloadMismatch extends DomainException {
        public IdempotencyPayloadMismatch(String message) {
            super(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_PAYLOAD_MISMATCH", message);
        }
    }

    public static final class InvalidWebhookUrl extends DomainException {
        public InvalidWebhookUrl(String message) {
            super(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_URL", message);
        }
    }

    public static final class InvalidState extends DomainException {
        public InvalidState(String message) {
            super(HttpStatus.CONFLICT, "INVALID_STATE", message);
        }
    }
}
