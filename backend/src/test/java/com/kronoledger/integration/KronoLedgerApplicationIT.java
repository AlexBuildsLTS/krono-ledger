package com.kronoledger.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

class KronoLedgerApplicationIT extends AbstractIntegrationTest {

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void contextLoadsAndFlywaySeedsBalancedGenesisLedger() {
        Integer seededAccountCount = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM accounts
                WHERE external_ref IN ('EXT-CLEARING-SEK', 'MERCHANT-ALPHA', 'MERCHANT-BETA', 'ESCROW-POOL')
                """)
                .query(Integer.class)
                .single();
        assertThat(seededAccountCount).isEqualTo(4);

        Long netBalance = jdbcClient.sql("SELECT COALESCE(SUM(balance_minor), 0) FROM accounts")
                .query(Long.class)
                .single();
        assertThat(netBalance).isZero();

        Long genesisDebitSum = jdbcClient.sql("""
                SELECT COALESCE(SUM(amount_minor), 0)
                FROM ledger_lines
                WHERE direction = 'DEBIT'
                  AND journal_entry_id IN (
                      '00000000-0000-4000-8000-000000000201',
                      '00000000-0000-4000-8000-000000000202'
                  )
                """)
                .query(Long.class)
                .single();
        Long genesisCreditSum = jdbcClient.sql("""
                SELECT COALESCE(SUM(amount_minor), 0)
                FROM ledger_lines
                WHERE direction = 'CREDIT'
                  AND journal_entry_id IN (
                      '00000000-0000-4000-8000-000000000201',
                      '00000000-0000-4000-8000-000000000202'
                  )
                """)
                .query(Long.class)
                .single();
        assertThat(genesisDebitSum).isEqualTo(genesisCreditSum).isEqualTo(25_000_000L);

        Long totalDebits = jdbcClient.sql("SELECT COALESCE(SUM(amount_minor), 0) FROM ledger_lines WHERE direction = 'DEBIT'")
                .query(Long.class)
                .single();
        Long totalCredits = jdbcClient.sql("SELECT COALESCE(SUM(amount_minor), 0) FROM ledger_lines WHERE direction = 'CREDIT'")
                .query(Long.class)
                .single();
        assertThat(totalDebits).isEqualTo(totalCredits);
    }

    @Test
    void databaseTriggerBlocksMutationOfPostedLedgerLines() {
        assertThatThrownBy(() -> jdbcClient
                .sql("UPDATE ledger_lines SET amount_minor = 1 WHERE id = '00000000-0000-4000-8000-000000000301'")
                .update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("strictly immutable");

        assertThatThrownBy(() -> jdbcClient
                .sql("DELETE FROM journal_entries WHERE id = '00000000-0000-4000-8000-000000000201'")
                .update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("strictly immutable");
    }
}
