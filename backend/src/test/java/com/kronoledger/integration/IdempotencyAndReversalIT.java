package com.kronoledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.kronoledger.account.AccountStatus;
import com.kronoledger.account.AccountType;
import com.kronoledger.account.dto.AccountResponse;
import com.kronoledger.account.dto.CreateAccountRequest;
import com.kronoledger.account.dto.UpdateAccountStatusRequest;
import com.kronoledger.ledger.EntryType;
import com.kronoledger.ledger.dto.JournalEntryResponse;
import com.kronoledger.ledger.dto.LedgerLineResponse;
import com.kronoledger.ledger.dto.ReversalRequest;
import com.kronoledger.ledger.dto.TransferRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

class IdempotencyAndReversalIT extends AbstractIntegrationTest {

    private static final String DEMO_API_KEY =
            "kl_live_sandbox00000001.demo_secret_for_sandbox_testing_only_32ch";

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcClient jdbcClient;

    private RestClient client;

    @BeforeEach
    void setUp() {
        this.client = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .requestFactory(new JdkClientHttpRequestFactory())
                .build();
    }

    @Test
    void replaysIdenticalResponseAcross10ConcurrentRetriesAndRejectsMutatedPayload() throws Exception {
        AccountResponse clearing = createAccount("CLR-IDEM-" + shortId(), AccountType.EXTERNAL_CLEARING, "SEK", true);
        AccountResponse source = createAccount("SRC-IDEM-" + shortId(), AccountType.LIABILITY, "SEK", false);
        AccountResponse dest = createAccount("DST-IDEM-" + shortId(), AccountType.LIABILITY, "SEK", false);

        postTransfer(clearing.id(), source.id(), 5_000L, "FUND-IDEM", "fund-idem-" + UUID.randomUUID());

        String sharedKey = "idem-storm-" + UUID.randomUUID();
        TransferRequest req = new TransferRequest(
                source.id(), dest.id(), 1_250L, "SEK", "INV-9001", "Idempotent invoice", Map.of("invoice", "9001")
        );

        int threads = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<JournalEntryResponse> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<JournalEntryResponse>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return client.post()
                            .uri("/api/v1/transfers")
                            .header("X-Api-Key", DEMO_API_KEY)
                            .header("Idempotency-Key", sharedKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(req)
                            .retrieve()
                            .body(JournalEntryResponse.class);
                }));
            }
            ready.await();
            go.countDown();
            for (Future<JournalEntryResponse> f : futures) {
                responses.add(f.get());
            }
        }

        Set<UUID> entryIds = responses.stream().map(JournalEntryResponse::id).collect(Collectors.toSet());
        assertThat(entryIds).hasSize(1);
        assertThat(getAccount(source.id()).balanceMinor()).isEqualTo(3_750L);
        assertThat(getAccount(dest.id()).balanceMinor()).isEqualTo(1_250L);

        // Same Idempotency-Key with mutated amount must fail with 422
        TransferRequest mutated = new TransferRequest(
                source.id(), dest.id(), 9_999L, "SEK", "INV-9001", "Idempotent invoice", Map.of("invoice", "9001")
        );
        int mismatchStatus = client.post()
                .uri("/api/v1/transfers")
                .header("X-Api-Key", DEMO_API_KEY)
                .header("Idempotency-Key", sharedKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(mutated)
                .exchange((r, res) -> res.getStatusCode().value());

        assertThat(mismatchStatus).isEqualTo(422);
    }

    @Test
    void postsImmutableReversalWritesOutboxEventAndBlocksSecondReversal() {
        AccountResponse clearing = createAccount("CLR-REV-" + shortId(), AccountType.EXTERNAL_CLEARING, "SEK", true);
        AccountResponse source = createAccount("SRC-REV-" + shortId(), AccountType.LIABILITY, "SEK", false);
        AccountResponse dest = createAccount("DST-REV-" + shortId(), AccountType.LIABILITY, "SEK", false);

        postTransfer(clearing.id(), source.id(), 4_000L, "FUND-REV", "fund-rev-" + UUID.randomUUID());
        JournalEntryResponse original = postTransfer(
                source.id(), dest.id(), 1_500L, "ORD-REV-1", "tx-rev-" + UUID.randomUUID()
        );

        assertThat(getAccount(source.id()).balanceMinor()).isEqualTo(2_500L);
        assertThat(getAccount(dest.id()).balanceMinor()).isEqualTo(1_500L);

        JournalEntryResponse reversal = client.post()
                .uri("/api/v1/transfers/{id}/reverse", original.id())
                .header("X-Api-Key", DEMO_API_KEY)
                .header("Idempotency-Key", "rev-key-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ReversalRequest("Customer refund"))
                .retrieve()
                .body(JournalEntryResponse.class);

        assertThat(reversal).isNotNull();
        assertThat(reversal.entryType()).isEqualTo(EntryType.REVERSAL);
        assertThat(reversal.reversesEntryId()).isEqualTo(original.id());
        assertThat(getAccount(source.id()).balanceMinor()).isEqualTo(4_000L);
        assertThat(getAccount(dest.id()).balanceMinor()).isZero();

        Integer outboxCount = jdbcClient.sql(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = :id AND event_type = 'transfer.reversed'"
        )
                .param("id", reversal.id())
                .query(Integer.class)
                .single();
        assertThat(outboxCount).isEqualTo(1);

        List<LedgerLineResponse> lines = client.get()
                .uri("/api/v1/accounts/{id}/ledger", dest.id())
                .header("X-Api-Key", DEMO_API_KEY)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
        assertThat(lines).hasSize(2);

        // Second reversal with a different Idempotency-Key must be rejected with 409
        int secondReverseStatus = client.post()
                .uri("/api/v1/transfers/{id}/reverse", original.id())
                .header("X-Api-Key", DEMO_API_KEY)
                .header("Idempotency-Key", "rev-key-2-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ReversalRequest("Duplicate refund attempt"))
                .exchange((r, res) -> res.getStatusCode().value());
        assertThat(secondReverseStatus).isEqualTo(409);
    }

    @Test
    void enforcesCurrencyMatchAndActiveAccountStatus() {
        AccountResponse sekAcc = createAccount("CCY-SEK-" + shortId(), AccountType.LIABILITY, "SEK", false);
        AccountResponse eurAcc = createAccount("CCY-EUR-" + shortId(), AccountType.LIABILITY, "EUR", false);

        int ccyStatus = client.post()
                .uri("/api/v1/transfers")
                .header("X-Api-Key", DEMO_API_KEY)
                .header("Idempotency-Key", "ccy-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TransferRequest(sekAcc.id(), eurAcc.id(), 100L, "SEK", "CCY-BAD", null, Map.of()))
                .exchange((r, res) -> res.getStatusCode().value());
        assertThat(ccyStatus).isEqualTo(422);

        AccountResponse sekDest = createAccount("FRZ-DST-" + shortId(), AccountType.LIABILITY, "SEK", false);
        client.patch()
                .uri("/api/v1/accounts/{id}/status", sekDest.id())
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new UpdateAccountStatusRequest(AccountStatus.FROZEN))
                .retrieve()
                .body(AccountResponse.class);

        int frozenStatus = client.post()
                .uri("/api/v1/transfers")
                .header("X-Api-Key", DEMO_API_KEY)
                .header("Idempotency-Key", "frz-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TransferRequest(sekAcc.id(), sekDest.id(), 100L, "SEK", "FRZ-BAD", null, Map.of()))
                .exchange((r, res) -> res.getStatusCode().value());
        assertThat(frozenStatus).isEqualTo(422);
    }

    private AccountResponse createAccount(String ref, AccountType type, String ccy, boolean allowNegative) {
        return client.post()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CreateAccountRequest(ref, ref, type, ccy, allowNegative))
                .retrieve()
                .body(AccountResponse.class);
    }

    private AccountResponse getAccount(UUID id) {
        return client.get()
                .uri("/api/v1/accounts/{id}", id)
                .header("X-Api-Key", DEMO_API_KEY)
                .retrieve()
                .body(AccountResponse.class);
    }

    private JournalEntryResponse postTransfer(UUID from, UUID to, long amount, String ref, String key) {
        return client.post()
                .uri("/api/v1/transfers")
                .header("X-Api-Key", DEMO_API_KEY)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TransferRequest(from, to, amount, "SEK", ref, "Test transfer", Map.of()))
                .retrieve()
                .body(JournalEntryResponse.class);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
