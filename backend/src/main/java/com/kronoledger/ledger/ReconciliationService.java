package com.kronoledger.ledger;

import com.kronoledger.ledger.dto.ReconciliationReportResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Verifies global debit/credit equality, zero-sum balances, and cached-vs-computed account balances. */
@Service
public class ReconciliationService {

    private final JdbcClient jdbcClient;

    public ReconciliationService(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Transactional(readOnly = true)
    public ReconciliationReportResponse verifyTenantLedger(UUID tenantId) {
        Long totalDebits = jdbcClient.sql("""
                SELECT COALESCE(SUM(ll.amount_minor), 0)
                FROM ledger_lines ll
                JOIN journal_entries je ON je.id = ll.journal_entry_id
                WHERE je.tenant_id = :tenantId AND ll.direction = 'DEBIT'
                """)
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();

        Long totalCredits = jdbcClient.sql("""
                SELECT COALESCE(SUM(ll.amount_minor), 0)
                FROM ledger_lines ll
                JOIN journal_entries je ON je.id = ll.journal_entry_id
                WHERE je.tenant_id = :tenantId AND ll.direction = 'CREDIT'
                """)
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();

        Long globalBalanceSum = jdbcClient.sql("""
                SELECT COALESCE(SUM(balance_minor), 0)
                FROM accounts
                WHERE tenant_id = :tenantId
                """)
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();

        List<AccountBalanceCheck> checks = jdbcClient.sql("""
                SELECT a.id,
                       a.external_ref,
                       a.balance_minor AS cached_balance,
                       COALESCE(SUM(CASE WHEN ll.direction = 'CREDIT' THEN ll.amount_minor ELSE -ll.amount_minor END), 0) AS computed_balance
                FROM accounts a
                LEFT JOIN ledger_lines ll ON ll.account_id = a.id
                WHERE a.tenant_id = :tenantId
                GROUP BY a.id, a.external_ref, a.balance_minor
                ORDER BY a.created_at ASC
                """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> new AccountBalanceCheck(
                        rs.getObject("id", UUID.class),
                        rs.getString("external_ref"),
                        rs.getLong("cached_balance"),
                        rs.getLong("computed_balance")
                ))
                .list();

        List<ReconciliationReportResponse.AccountDrift> drifts = checks.stream()
                .filter(c -> c.cachedBalance() != c.computedBalance())
                .map(c -> new ReconciliationReportResponse.AccountDrift(
                        c.accountId(),
                        c.externalRef(),
                        c.cachedBalance(),
                        c.computedBalance(),
                        c.cachedBalance() - c.computedBalance()
                ))
                .toList();

        long totalDrift = drifts.stream().mapToLong(d -> Math.abs(d.driftMinor())).sum()
                + Math.abs(totalDebits - totalCredits)
                + Math.abs(globalBalanceSum);

        boolean balanced = totalDrift == 0L && drifts.isEmpty();
        return new ReconciliationReportResponse(
                balanced,
                totalDebits,
                totalCredits,
                globalBalanceSum,
                totalDrift,
                checks.size(),
                drifts,
                Instant.now()
        );
    }

    private record AccountBalanceCheck(UUID accountId, String externalRef, long cachedBalance, long computedBalance) {}
}
