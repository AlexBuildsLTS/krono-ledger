package com.kronoledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.kronoledger.account.AccountType;
import com.kronoledger.account.dto.AccountResponse;
import com.kronoledger.account.dto.CreateAccountRequest;
import com.kronoledger.ledger.dto.JournalEntryResponse;
import com.kronoledger.ledger.dto.ReconciliationReportResponse;
import com.kronoledger.ledger.dto.TransferRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class TransferConcurrencyIT extends AbstractIntegrationTest {

    private static final String DEMO_API_KEY =
            "kl_live_sandbox00000001.demo_secret_for_sandbox_testing_only_32ch";

    @LocalServerPort
    private int port;

    private RestClient client;

    @BeforeEach
    void setUp() {
        this.client = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .requestFactory(new JdkClientHttpRequestFactory())
                .build();
    }

    @Test
    void handles50ParallelTransfersWithExactBalancesAndZeroDrift() throws Exception {
        AccountResponse clearing = createAccount("CLR-RACE-" + shortId(), AccountType.EXTERNAL_CLEARING, true);
        AccountResponse source = createAccount("SRC-RACE-" + shortId(), AccountType.LIABILITY, false);
        AccountResponse dest = createAccount("DST-RACE-" + shortId(), AccountType.LIABILITY, false);

        postTransfer(clearing.id(), source.id(), 5_000L, "FUND-" + shortId(), "fund-" + UUID.randomUUID());

        int threads = 50;
        List<Integer> statuses = runConcurrently(threads, i -> postTransferStatus(
                source.id(), dest.id(), 100L, "RACE-" + i, "race-" + UUID.randomUUID()
        ));

        assertThat(statuses).hasSize(50).allMatch(code -> code == 201);
        assertThat(getAccount(source.id()).balanceMinor()).isZero();
        assertThat(getAccount(dest.id()).balanceMinor()).isEqualTo(5_000L);
        assertZeroDrift();
    }

    @Test
    void preventsDeadlocksUnder50SimultaneousBidirectionalTransfers() throws Exception {
        AccountResponse clearing = createAccount("CLR-DL-" + shortId(), AccountType.EXTERNAL_CLEARING, true);
        AccountResponse accountA = createAccount("DL-A-" + shortId(), AccountType.LIABILITY, false);
        AccountResponse accountB = createAccount("DL-B-" + shortId(), AccountType.LIABILITY, false);

        postTransfer(clearing.id(), accountA.id(), 10_000L, "FUND-A", "fund-a-" + UUID.randomUUID());
        postTransfer(clearing.id(), accountB.id(), 10_000L, "FUND-B", "fund-b-" + UUID.randomUUID());

        int threads = 50; // 25 A->B and 25 B->A firing at the exact same instant
        List<Integer> statuses = runConcurrently(threads, i -> {
            UUID from = (i % 2 == 0) ? accountA.id() : accountB.id();
            UUID to = (i % 2 == 0) ? accountB.id() : accountA.id();
            return postTransferStatus(from, to, 200L, "BIDIR-" + i, "bidir-" + UUID.randomUUID());
        });

        assertThat(statuses).hasSize(50).allMatch(code -> code == 201);
        assertThat(getAccount(accountA.id()).balanceMinor()).isEqualTo(10_000L);
        assertThat(getAccount(accountB.id()).balanceMinor()).isEqualTo(10_000L);
        assertZeroDrift();
    }

    @Test
    void preventsDoubleSpendOverdraftUnder20ParallelWithdrawals() throws Exception {
        AccountResponse clearing = createAccount("CLR-OD-" + shortId(), AccountType.EXTERNAL_CLEARING, true);
        AccountResponse victim = createAccount("OD-SRC-" + shortId(), AccountType.LIABILITY, false);
        AccountResponse merchant = createAccount("OD-DST-" + shortId(), AccountType.LIABILITY, false);

        postTransfer(clearing.id(), victim.id(), 1_000L, "FUND-OD", "fund-od-" + UUID.randomUUID());

        List<Integer> statuses = runConcurrently(20, i -> postTransferStatus(
                victim.id(), merchant.id(), 600L, "OD-" + i, "od-" + UUID.randomUUID()
        ));

        long succeeded = statuses.stream().filter(s -> s == 201).count();
        long rejected = statuses.stream().filter(s -> s == 422).count();

        assertThat(succeeded).isEqualTo(1);
        assertThat(rejected).isEqualTo(19);
        assertThat(getAccount(victim.id()).balanceMinor()).isEqualTo(400L);
        assertThat(getAccount(merchant.id()).balanceMinor()).isEqualTo(600L);
        assertZeroDrift();
    }

    private List<Integer> runConcurrently(int count, java.util.function.IntFunction<Integer> task) throws Exception {
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(count)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                final int idx = i;
                Callable<Integer> c = () -> {
                    ready.countDown();
                    go.await();
                    return task.apply(idx);
                };
                futures.add(pool.submit(c));
            }
            ready.await();
            go.countDown();
            List<Integer> results = new ArrayList<>(count);
            for (Future<Integer> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }

    private AccountResponse createAccount(String ref, AccountType type, boolean allowNegative) {
        return client.post()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CreateAccountRequest(ref, ref, type, "SEK", allowNegative))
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

    private int postTransferStatus(UUID from, UUID to, long amount, String ref, String key) {
        return client.post()
                .uri("/api/v1/transfers")
                .header("X-Api-Key", DEMO_API_KEY)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TransferRequest(from, to, amount, "SEK", ref, "Concurrent transfer", Map.of()))
                .exchange((req, res) -> res.getStatusCode().value());
    }

    private void assertZeroDrift() {
        ReconciliationReportResponse report = client.get()
                .uri("/api/v1/reconciliation/verify")
                .header("X-Api-Key", DEMO_API_KEY)
                .retrieve()
                .body(ReconciliationReportResponse.class);
        assertThat(report).isNotNull();
        assertThat(report.balanced()).isTrue();
        assertThat(report.totalDriftMinor()).isZero();
        assertThat(report.globalAccountBalanceSumMinor()).isZero();
        assertThat(report.totalDebitsMinor()).isEqualTo(report.totalCreditsMinor());
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
