package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 동기화 한 번(checkTransactions 호출부터 반환까지)에 걸리는 시간을 잰다.
 * ./gradlew syncBenchmark 로 돌리고, 조건은 -Pbench.users=20 처럼 바꾼다.
 * 푸시 전송 완료는 기다리지 않으므로 시간에 들어가지 않는다(토큰 발급은 들어간다).
 */
@Tag("benchmark")
class TransactionSyncBenchmark extends TransactionSyncTestSupport {

    private static final int USERS = Integer.getInteger("bench.users", 20);
    private static final int ACCOUNTS_PER_USER = Integer.getInteger("bench.accountsPerUser", 2);
    private static final int REPEAT = Integer.getInteger("bench.repeat", 10);
    private static final int WARMUP = Integer.getInteger("bench.warmup", 2);
    private static final long BANK_MS = Long.getLong("bench.bankMs", 100);
    private static final long GPT_MS = Long.getLong("bench.gptMs", 1000);
    private static final long PUSH_MS = Long.getLong("bench.pushMs", 100);

    @Test
    void noNewTransactions() throws InterruptedException {
        List<Linked> accounts = createAccounts();
        measure("새 거래 없음", accounts, 0);
    }

    /** 모든 계좌에 매번 새 거래 2건(매핑된 가맹점 1건, 모르는 가맹점 1건)이 들어온다. */
    @Test
    void twoNewTransactionsPerAccount() throws InterruptedException {
        List<Linked> accounts = createAccounts();
        mapMerchant("분식집", food);
        SERVER.recommend("처음보는집", "식비");
        measure("계좌마다 새 거래 2건", accounts, 2);
    }

    /** 동시 실행 수. 1로 두면 병렬화만 뺀 대조군이 된다. */
    @DynamicPropertySource
    static void concurrency(DynamicPropertyRegistry registry) {
        registry.add("transaction-sync.concurrency", () -> Integer.getInteger("bench.concurrency", 8));
    }

    /** 두 클라이언트로 같은 요청을 하나씩 보내 실제 왕복 시간을 본다. 가짜 서버가 한쪽에만 불리하지 않은지 확인하는 용도다. */
    @Test
    void roundTripPerClient() {
        RestTemplate restTemplate = new RestTemplate();
        WebClient webClient = WebClient.create();
        String url = SERVER.url() + FakeExternalServer.HISTORY;
        Map<String, String> body = Map.of("accountNo", "none");
        for (long delay : new long[]{0, BANK_MS}) {
            SERVER.delay(FakeExternalServer.HISTORY, Duration.ofMillis(delay));
            printRoundTrip("RestTemplate", delay, () -> restTemplate.postForObject(url, body, String.class));
            printRoundTrip("WebClient", delay, () -> webClient.post().uri(url).bodyValue(body)
                    .retrieve().bodyToMono(String.class).block());
        }
    }

    private static void printRoundTrip(String client, long delay, Runnable request) {
        double[] millis = new double[40];
        for (int i = -10; i < millis.length; i++) {
            long startedAt = System.nanoTime();
            request.run();
            if (i >= 0) {
                millis[i] = (System.nanoTime() - startedAt) / 1_000_000.0;
            }
        }
        Arrays.sort(millis);
        System.out.printf(Locale.ROOT, "[BENCH] 왕복 %s | 지연 설정 %dms | 중앙값 %.1fms, 최소 %.1fms, 최대 %.1fms%n",
                client, delay, millis[millis.length / 2], millis[0], millis[millis.length - 1]);
    }

    private List<Linked> createAccounts() {
        List<Linked> accounts = new ArrayList<>();
        for (int no = 1; no <= USERS; no++) {
            Linked first = createLinkedAccount(no);
            accounts.add(first);
            User user = userRepository.findById(first.userId()).orElseThrow();
            for (int extra = 1; extra < ACCOUNTS_PER_USER; extra++) {
                Linked linked = createAccount(user, first.accountNo() + "-" + extra, first.token());
                addSlot(linked.accountId(), food, 100_000L);
                accounts.add(linked);
            }
        }
        return accounts;
    }

    private void measure(String scenario, List<Linked> accounts, int newPerAccount) throws InterruptedException {
        SERVER.delay(FakeExternalServer.HISTORY, Duration.ofMillis(BANK_MS));
        SERVER.delay(FakeExternalServer.BALANCE, Duration.ofMillis(BANK_MS));
        SERVER.delay(FakeExternalServer.GPT, Duration.ofMillis(GPT_MS));
        SERVER.delay(FakeExternalServer.TOKEN, Duration.ofMillis(PUSH_MS));
        SERVER.delay(FakeExternalServer.FCM, Duration.ofMillis(PUSH_MS));

        double[] millis = new double[REPEAT];
        for (int round = 0; round < WARMUP + REPEAT; round++) {
            if (newPerAccount > 0) {
                long uniqueNo = 1_000L + round * 10L;
                for (Linked linked : accounts) {
                    SERVER.setTransactions(linked.accountNo(), List.of(
                            withdrawal(uniqueNo, "분식집", 10), withdrawal(uniqueNo + 1, "처음보는집", 10)));
                }
            }
            // 앞 회차의 푸시 응답 처리가 다음 회차 측정에 섞이지 않게 한다
            Thread.sleep(PUSH_MS + 400);
            SERVER.clearRequests();
            MAX_CONNECTION_USAGE_MILLIS.set(0);

            long startedAt = System.nanoTime();
            transactionService.checkTransactions();
            double elapsed = (System.nanoTime() - startedAt) / 1_000_000.0;

            assertThat(SERVER.countRequests(FakeExternalServer.HISTORY)).isEqualTo(accounts.size());
            assertThat(transactionRepository.count()).isEqualTo((long) accounts.size() * newPerAccount * (round + 1));
            if (round >= WARMUP) {
                millis[round - WARMUP] = elapsed;
            }
        }

        double[] sorted = millis.clone();
        Arrays.sort(sorted);
        double median = (sorted[(REPEAT - 1) / 2] + sorted[REPEAT / 2]) / 2;
        System.out.printf(Locale.ROOT,
                "[BENCH] %s | 사용자 %d, 계좌 %d | 지연 금융망 %dms, GPT %dms, 푸시/토큰 %dms | 준비 %d회, 측정 %d회%n",
                scenario, USERS, accounts.size(), BANK_MS, GPT_MS, PUSH_MS, WARMUP, REPEAT);
        System.out.printf(Locale.ROOT,
                "[BENCH] 중앙값 %.0fms, 최소 %.0fms, 최대 %.0fms | 동시 조회 최대 %d | 커넥션 최장 점유 %dms%n",
                median, sorted[0], sorted[REPEAT - 1], SERVER.maxHistoryInFlight(), MAX_CONNECTION_USAGE_MILLIS.get());
        System.out.printf(Locale.ROOT, "[BENCH] 회차 호출 수: 거래내역 %d, 잔액 %d, GPT %d, 토큰 %d%n",
                SERVER.countRequests(FakeExternalServer.HISTORY), SERVER.countRequests(FakeExternalServer.BALANCE),
                SERVER.countRequests(FakeExternalServer.GPT), SERVER.countRequests(FakeExternalServer.TOKEN));
        System.out.println("[BENCH] 회차별(ms): " + Arrays.toString(Arrays.stream(millis).mapToLong(Math::round).toArray()));
    }
}
