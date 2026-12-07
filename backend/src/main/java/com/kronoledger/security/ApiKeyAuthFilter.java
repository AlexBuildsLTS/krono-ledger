package com.kronoledger.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates requests carrying {@code X-Api-Key} in {@code <prefix>.<secret>} format.
 * Looks up active keys by prefix and compares SHA-256 secret hashes in constant time.
 */
@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-Api-Key";

    private final JdbcClient jdbcClient;

    public ApiKeyAuthFilter(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String rawKey = request.getHeader(API_KEY_HEADER);
        if (rawKey != null && !rawKey.isBlank()) {
            authenticate(rawKey.trim()).ifPresent(auth ->
                    SecurityContextHolder.getContext().setAuthentication(auth)
            );
        }
        filterChain.doFilter(request, response);
    }

    private Optional<UsernamePasswordAuthenticationToken> authenticate(String rawKey) {
        int dotIndex = rawKey.indexOf('.');
        if (dotIndex <= 0 || dotIndex == rawKey.length() - 1) {
            return Optional.empty();
        }

        String prefix = rawKey.substring(0, dotIndex);
        String secret = rawKey.substring(dotIndex + 1);

        Optional<ApiKeyRow> match = jdbcClient.sql("""
                SELECT ak.id, ak.tenant_id, ak.key_prefix, ak.secret_hash, array_to_string(ak.scopes, ',') AS scopes_csv
                FROM api_keys ak
                JOIN tenants t ON t.id = ak.tenant_id
                WHERE ak.key_prefix = :prefix
                  AND ak.is_active = TRUE
                  AND t.status = 'ACTIVE'
                """)
                .param("prefix", prefix)
                .query((rs, rowNum) -> new ApiKeyRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("key_prefix"),
                        rs.getString("secret_hash"),
                        rs.getString("scopes_csv")
                ))
                .optional();

        if (match.isEmpty()) {
            return Optional.empty();
        }

        ApiKeyRow row = match.get();
        byte[] computed = sha256Hex(secret).getBytes(StandardCharsets.UTF_8);
        byte[] expected = row.secretHash().trim().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(computed, expected)) {
            return Optional.empty();
        }

        List<String> scopes = (row.scopesCsv() == null || row.scopesCsv().isBlank())
                ? List.of()
                : Arrays.stream(row.scopesCsv().split(",")).map(String::trim).toList();

        List<SimpleGrantedAuthority> authorities = scopes.stream()
                .map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope))
                .toList();

        TenantPrincipal principal = new TenantPrincipal(row.tenantId(), row.id(), row.keyPrefix(), scopes);
        return Optional.of(new UsernamePasswordAuthenticationToken(principal, null, authorities));
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private record ApiKeyRow(UUID id, UUID tenantId, String keyPrefix, String secretHash, String scopesCsv) {}
}
