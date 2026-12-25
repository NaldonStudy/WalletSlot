package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.notification.entity.PushEndpoint;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 리팩토링하면서 일부러 바꾼 동작을 고정한다. 토큰 만료 테스트를 뺀 나머지는 리팩토링 전 코드에서 실패한다. */
class TransactionSyncChangedBehaviorTest extends TransactionSyncTestSupport {

    @Test
    @DisplayName("새 거래가 여러 건이어도 잔액은 계좌마다 한 번만 조회한다")
    void fetchesBalanceOncePerAccount() {
        Linked linked = createLinkedAccount(1);
        mapMerchant("분식집", food);
        SERVER.setBalance(linked.accountNo(), 777);
        SERVER.setTransactions(linked.accountNo(), List.of(
                withdrawal(101, "분식집", 1), withdrawal(102, "분식집", 2), withdrawal(103, "분식집", 3)));

        transactionService.checkTransactions();

        assertThat(transactionsOf(linked)).hasSize(3);
        assertThat(accountRepository.findById(linked.accountId()).orElseThrow().getBalance()).isEqualTo(777);
        assertThat(SERVER.countRequests(FakeExternalServer.BALANCE)).isEqualTo(1);
    }

    @Test
    @DisplayName("한 계좌에서 같은 가맹점이 여러 번 나와도 GPT에는 한 번만 묻는다")
    void asksGptOncePerMerchant() {
        Linked linked = createLinkedAccount(1);
        SERVER.recommend("처음보는집", "식비");
        SERVER.setTransactions(linked.accountNo(),
                List.of(withdrawal(101, "처음보는집", 1_000), withdrawal(102, "처음보는집", 2_000)));

        transactionService.checkTransactions();

        assertThat(notificationsOf(linked)).hasSize(2)
                .allSatisfy(notification -> assertThat(notification.getTitle()).contains("식비 슬롯에서 차감할까요?"));
        assertThat(slotOf(linked, uncategorized).getSpent()).isEqualTo(3_000);
        assertThat(SERVER.countRequests(FakeExternalServer.GPT)).isEqualTo(1);
    }

    @Test
    @DisplayName("기기가 두 대인 사용자는 거래와 알림을 저장하고 푸시만 생략한다")
    void severalDevices() {
        Linked linked = createLinkedAccount(1);
        User user = userRepository.findById(linked.userId()).orElseThrow();
        pushEndpointRepository.save(PushEndpoint.create(
                user, "second-device", PushEndpoint.Platform.IOS, "second-token", true));
        mapMerchant("분식집", food);
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));

        try {
            transactionService.checkTransactions();
        } catch (RuntimeException e) {
            System.out.println("동기화 전체 실패: " + e);
        }

        assertThat(transactionsOf(linked)).hasSize(1);
        assertThat(notificationsOf(linked)).singleElement()
                .satisfies(notification -> assertThat(notification.getIsDelivered()).isFalse());
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(SERVER.pushes()).isEmpty());
    }

    @Test
    @DisplayName("여러 계좌가 동시에 알림을 보내도 푸시 토큰은 한 번만 발급받아 재사용한다")
    void reusesAccessToken() {
        List<Linked> accounts = createAccountsWithNewTransaction(6);
        SERVER.delay(FakeExternalServer.TOKEN, Duration.ofMillis(200));

        transactionService.checkTransactions();
        for (Linked linked : accounts) {
            SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(102, "분식집", 1_000)));
        }
        transactionService.checkTransactions();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(SERVER.pushes()).hasSize(12));
        assertThat(SERVER.countRequests(FakeExternalServer.TOKEN)).isEqualTo(1);
    }

    @Test
    @DisplayName("만료가 임박한 푸시 토큰은 재사용하지 않고 새로 발급받는다")
    void refreshesExpiringAccessToken() {
        Linked linked = createAccountsWithNewTransaction(1).get(0);
        SERVER.tokenLifetime(Duration.ofSeconds(60));

        transactionService.checkTransactions();
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(102, "분식집", 1_000)));
        transactionService.checkTransactions();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(SERVER.pushes()).hasSize(2));
        assertThat(SERVER.countRequests(FakeExternalServer.TOKEN)).isEqualTo(2);
    }

    private List<Linked> createAccountsWithNewTransaction(int count) {
        mapMerchant("분식집", food);
        List<Linked> accounts = new ArrayList<>();
        for (int no = 1; no <= count; no++) {
            Linked linked = createLinkedAccount(no);
            SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));
            accounts.add(linked);
        }
        return accounts;
    }
}
