package com.kronoledger.idempotency;

import com.kronoledger.common.error.DomainException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Provides atomic per-tenant idempotency locking and response replay backed by PostgreSQL.
 * Concurrent retries on the same key serialize on the unique index insert until the first
 * transaction commits and records the completed response.
 */
@Service
public class IdempotencyService {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    public IdempotencyService(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
    }

    public String normalizeKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank() || rawKey.trim().length() > 128) {
            throw new DomainException.InvalidTransfer("Idempotency-Key header must be 1 to 128 characters");
        }
        return rawKey.trim();
    }

    public <T> Optional<T> acquireOrReplay(
            UUID tenantId,
            String idempotencyKey,
            String requestPath,
            String requestHash,
            Class<T> responseType
    ) {
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        OffsetDateTime lockedUntil = now.plusSeconds(30);

        int inserted = jdbcClient.sql("""
                INSERT INTO idempotency_keys (
                    id, tenant_id, idempotency_key, request_path, request_hash, status, locked_until, created_at
                )
                VALUES (
                    :id, :tenantId, :key, :path, :hash, 'IN_PROGRESS', :lockedUntil, :now
                )
                ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("key", idempotencyKey)
                .param("path", requestPath)
                .param("hash", requestHash)
                .param("lockedUntil", lockedUntil)
                .param("now", now)
                .update();

        if (inserted == 1) {
            return Optional.empty();
        }

        ExistingRecord existing = jdbcClient.sql("""
                SELECT request_path, request_hash, status, response_body::text AS response_body_text
                FROM idempotency_keys
                WHERE tenant_id = :tenantId AND idempotency_key = :key
                """)
                .param("tenantId", tenantId)
                .param("key", idempotencyKey)
                .query((rs, rowNum) -> new ExistingRecord(
                        rs.getString("request_path"),
                        rs.getString("request_hash").trim(),
                        rs.getString("status"),
                        rs.getString("response_body_text")
                ))
                .single();

        if (!existing.requestPath().equals(requestPath) || !existing.requestHash().equals(requestHash)) {
            throw new DomainException.IdempotencyPayloadMismatch(
                    "Idempotency-Key was already used with a different request payload or endpoint"
            );
        }

        if ("COMPLETED".equals(existing.status()) && existing.responseBodyText() != null) {
            return Optional.of(objectMapper.readValue(existing.responseBodyText(), responseType));
        }

        throw new DomainException.IdempotencyConflict(
                "A request with this Idempotency-Key is currently in progress; retry shortly"
        );
    }

    public void markCompleted(UUID tenantId, String idempotencyKey, int statusCode, Object responseBody) {
        String json = objectMapper.writeValueAsString(responseBody);
        jdbcClient.sql("""
                UPDATE idempotency_keys
                SET status = 'COMPLETED',
                    response_status = :statusCode,
                    response_body = CAST(:responseBody AS jsonb)
                WHERE tenant_id = :tenantId AND idempotency_key = :key
                """)
                .param("statusCode", statusCode)
                .param("responseBody", json)
                .param("tenantId", tenantId)
                .param("key", idempotencyKey)
                .update();
    }

    private record ExistingRecord(
            String requestPath,
            String requestHash,
            String status,
            String responseBodyText
    ) {}
}
