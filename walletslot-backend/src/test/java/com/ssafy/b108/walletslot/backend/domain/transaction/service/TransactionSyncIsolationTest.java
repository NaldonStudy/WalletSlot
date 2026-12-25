package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.FakeExternalServer.BankTransaction;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.FakeExternalServer.Push;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 한 계좌나 사용자의 실패가 다른 계좌의 동기화를 막지 않는지, 동시 호출 수가 상한을 지키는지 본다. */
@TestPropertySource(properties = {
        "transaction-sync.concurrency=4",
        "transaction-sync.bank-timeout=2s"
})
class TransactionSyncIsolationTest extends TransactionSyncTestSupport {

    @BeforeEach
    void mapCommonMerchant() {
        mapMerchant("분식집", food);
    }

    @Test
    @DisplayName("한 계좌의 조회가 실패해도 다른 계좌는 반영하고, 실패한 계좌는 다음에 같은 시작일부터 다시 조회한다")
    void bankFailure() {
        Linked before = createLinkedAccount(1);
        Linked failing = createLinkedAccount(2);
        Linked after = createLinkedAccount(3);
        for (Linked linked : List.of(before, failing, after)) {
            SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));
        }
        SERVER.failHistoryOf(failing.accountNo());

        syncIgnoringFailure();

        assertThat(transactionsOf(before)).hasSize(1);
        assertThat(transactionsOf(failing)).isEmpty();
        assertThat(transactionsOf(after)).hasSize(1);

        SERVER.recoverHistoryOf(failing.accountNo());
        syncIgnoringFailure();
        syncIgnoringFailure();

        assertThat(transactionsOf(failing)).hasSize(1);
        assertThat(SERVER.historyStartDates(failing.accountNo()).subList(0, 2)).containsExactly("20250927", "20250927");
        assertThat(SERVER.historyStartDates(failing.accountNo()).get(2)).isNotEqualTo("20250927");
        assertThat(SERVER.historyStartDates(after.accountNo()).get(1)).isNotEqualTo("20250927");
    }

    @Test
    @DisplayName("푸시 엔드포인트가 없거나 토큰이 비어 있는 사용자가 있어도 모두 반영한다")
    void missingPushEndpoint() {
        User withoutEndpoint = createUser(1);
        Linked noEndpoint = createAccount(withoutEndpoint, "account-1", null);
        User loggedOut = createUser(2);
        createPushEndpoint(loggedOut, null);
        Linked noToken = createAccount(loggedOut, "account-2", null);
        Linked normal = createLinkedAccount(3);
        for (Linked linked : List.of(noEndpoint, noToken, normal)) {
            SERVER.setTransactions(linked.accountNo(), List.of(transaction(101, "입금", "회사", 1_000)));
        }

        syncIgnoringFailure();

        for (Linked linked : List.of(noEndpoint, noToken, normal)) {
            assertThat(transactionsOf(linked)).hasSize(1);
            assertThat(notificationsOf(linked)).hasSize(1);
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(SERVER.pushes()).extracting(Push::token).containsExactly(normal.token()));
        assertThat(notificationsOf(noEndpoint).get(0).getIsDelivered()).isFalse();
    }

    @Test
    @DisplayName("GPT가 실패한 계좌는 아무것도 저장하거나 보내지 않고, 다른 계좌는 반영한다")
    void gptFailure() {
        Linked failing = createLinkedAccount(1);
        Linked normal = createLinkedAccount(2);
        SERVER.setTransactions(failing.accountNo(),
                List.of(withdrawal(101, "분식집", 1_000), withdrawal(102, "추천실패", 2_000)));
        SERVER.setTransactions(normal.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));

        syncIgnoringFailure();

        assertThat(transactionsOf(normal)).hasSize(1);
        assertThat(transactionsOf(failing)).isEmpty();
        assertThat(notificationsOf(failing)).isEmpty();
        assertThat(slotOf(failing, food).getSpent()).isZero();
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(SERVER.pushes()).extracting(Push::token).containsExactly(normal.token()));
    }

    @Test
    @DisplayName("푸시 발송이나 토큰 발급이 실패해도 거래는 저장된 채로 남는다")
    void pushFailure() {
        Linked linked = createLinkedAccount(1);
        SERVER.failPath(FakeExternalServer.TOKEN);
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));

        syncIgnoringFailure();

        assertThat(transactionsOf(linked)).hasSize(1);
        assertThat(notificationsOf(linked)).singleElement()
                .satisfies(notification -> assertThat(notification.getIsDelivered()).isFalse());
    }

    @Test
    @DisplayName("응답이 없는 계좌는 제한 시간 뒤에 포기하고 나머지를 반영한다")
    void hangingBank() {
        Linked hanging = createLinkedAccount(1);
        Linked normal = createLinkedAccount(2);
        SERVER.delayHistoryOf(hanging.accountNo(), Duration.ofSeconds(8));
        SERVER.setTransactions(hanging.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));
        SERVER.setTransactions(normal.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));

        long startedAt = System.nanoTime();
        syncIgnoringFailure();

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(6));
        assertThat(transactionsOf(hanging)).isEmpty();
        assertThat(transactionsOf(normal)).hasSize(1);
    }

    @Test
    @DisplayName("동시에 조회하는 계좌 수는 설정한 상한까지만 늘어난다")
    void boundedConcurrency() {
        for (int no = 1; no <= 12; no++) {
            createLinkedAccount(no);
        }
        SERVER.delay(FakeExternalServer.HISTORY, Duration.ofMillis(200));

        transactionService.checkTransactions();

        assertThat(SERVER.countRequests(FakeExternalServer.HISTORY)).isEqualTo(12);
        assertThat(SERVER.maxHistoryInFlight()).isEqualTo(4);
    }

    @Test
    @DisplayName("금융망, GPT, 푸시 토큰 발급의 응답을 기다리는 동안 DB 커넥션을 붙잡지 않는다")
    void releasesConnectionDuringExternalCalls() {
        Linked linked = createLinkedAccount(1);
        SERVER.recommend("처음보는집", "식비");
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "처음보는집", 1_000)));
        for (String path : List.of(FakeExternalServer.HISTORY, FakeExternalServer.BALANCE,
                FakeExternalServer.GPT, FakeExternalServer.TOKEN)) {
            SERVER.delay(path, Duration.ofSeconds(1));
        }
        MAX_CONNECTION_USAGE_MILLIS.set(0);

        transactionService.checkTransactions();

        assertThat(transactionsOf(linked)).hasSize(1);
        assertThat(MAX_CONNECTION_USAGE_MILLIS.get()).isLessThan(500);
    }

    @Test
    @DisplayName("256KB가 넘는 거래 목록도 받는다")
    void largeHistory() {
        Linked linked = createLinkedAccount(1);
        List<BankTransaction> old = LongStream.rangeClosed(-4_000, 0)
                .mapToObj(uniqueNo -> withdrawal(uniqueNo, "분식집", 1)).toList();
        List<BankTransaction> all = new ArrayList<>(old);
        all.add(withdrawal(101, "분식집", 1_000));
        SERVER.setTransactions(linked.accountNo(), all);

        syncIgnoringFailure();

        assertThat(transactionsOf(linked)).extracting(Transaction::getUniqueNo).containsExactly(101L);
    }

    /** 리팩토링 전 코드는 실패를 밖으로 던졌다. 스케줄러가 그 예외를 로그로 남기고 넘어가는 것과 같게 한다. */
    private void syncIgnoringFailure() {
        try {
            transactionService.checkTransactions();
        } catch (RuntimeException e) {
            System.out.println("동기화 전체 실패: " + e);
        }
    }
}
