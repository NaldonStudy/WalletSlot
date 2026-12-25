package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.common.util.LocalDateTimeFormatter;
import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.FakeExternalServer.Push;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 거래 동기화가 DB에 쓰는 내용과 보내는 알림을 고정한다. 리팩토링 전 코드에서도 통과한 테스트다. */
class TransactionSyncBehaviorTest extends TransactionSyncTestSupport {

    @Test
    @DisplayName("매핑된 가맹점의 새 거래는 그 슬롯에서 차감하고 지출 알림을 저장하고 보낸다")
    void knownMerchant() {
        Linked linked = createLinkedAccount(1);
        mapMerchant("분식집", food);
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분식집", 8_000)));
        SERVER.setBalance(linked.accountNo(), 892_000);

        transactionService.checkTransactions();

        assertThat(slotOf(linked, food).getSpent()).isEqualTo(8_000);
        assertThat(slotOf(linked, food).isBudgetExceeded()).isFalse();
        assertThat(slotOf(linked, uncategorized).getSpent()).isZero();

        Account account = accountRepository.findById(linked.accountId()).orElseThrow();
        assertThat(account.getBalance()).isEqualTo(892_000);
        assertThat(account.getLastSyncedTransactionUniqueNo()).isEqualTo(101);

        List<Transaction> transactions = transactionsOf(linked);
        assertThat(transactions).hasSize(1);
        Transaction saved = transactions.get(0);
        assertThat(saved.getAccountSlot().getId()).isEqualTo(slotOf(linked, food).getId());
        assertThat(saved.getType()).isEqualTo("출금");
        assertThat(saved.getSummary()).isEqualTo("분식집");
        assertThat(saved.getAmount()).isEqualTo(8_000);
        assertThat(saved.getBalance()).isEqualTo(900_000);
        assertThat(saved.getTransactionAt()).isEqualTo(LocalDateTime.of(2025, 10, 1, 12, 34, 56));

        String title = "[💸지출알림] 분식집에서 결제한 8000원을 식비 슬롯에서 차감했어요!🚀";
        String body = "(식비 슬롯 현재잔액: 92000원)";
        assertNotifications(linked, new Expected(Notification.Type.SLOT, title, body));
        assertPushes(new Push(linked.token(), title, body));
        assertThat(SERVER.countRequests(FakeExternalServer.GPT)).isZero();
    }

    @Test
    @DisplayName("슬롯에 사용자가 붙인 이름이 있으면 알림에 그 이름을 쓴다")
    void customSlotName() {
        Linked linked = createLinkedAccount(1);
        jdbcTemplate.update("UPDATE account_slot SET is_custom = TRUE, custom_name = '밥값' WHERE id = ?",
                slotOf(linked, food).getId());
        mapMerchant("분식집", food);
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분식집", 8_000)));

        transactionService.checkTransactions();

        assertNotifications(linked, new Expected(Notification.Type.SLOT,
                "[💸지출알림] 분식집에서 결제한 8000원을 밥값 슬롯에서 차감했어요!🚀", "(밥값 슬롯 현재잔액: 92000원)"));
    }

    @Test
    @DisplayName("예산을 넘기면 예산초과 알림과 지출 알림을 둘 다 저장하고 보낸다")
    void budgetExceeded() {
        Linked linked = createLinkedAccount(1);
        mapMerchant("분식집", food);
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분식집", 130_000)));

        transactionService.checkTransactions();

        assertThat(slotOf(linked, food).getSpent()).isEqualTo(130_000);
        assertThat(slotOf(linked, food).isBudgetExceeded()).isTrue();

        String exceededTitle = "[⚠️예산초과] 식비슬롯의 예산이 초과됐어요!";
        String exceededBody = "(초과금액: 30000원)";
        String spentTitle = "[💸지출알림] 분식집에서 결제한 130000원을 식비 슬롯에서 차감했어요!🚀";
        String spentBody = "(⚠️식비 슬롯 초과금액: 30000원)";
        assertNotifications(linked,
                new Expected(Notification.Type.BUDGET, exceededTitle, exceededBody),
                new Expected(Notification.Type.SLOT, spentTitle, spentBody));
        assertPushes(
                new Push(linked.token(), exceededTitle, exceededBody),
                new Push(linked.token(), spentTitle, spentBody));
    }

    @Test
    @DisplayName("모르는 가맹점은 GPT 추천을 받아 미분류에 반영하고 AI추천 알림을 보낸다")
    void unknownMerchantRecommended() {
        Linked linked = createLinkedAccount(1);
        SERVER.recommend("처음보는집", "식비");
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "처음보는집", 5_000)));

        transactionService.checkTransactions();

        assertThat(slotOf(linked, food).getSpent()).isZero();
        assertThat(slotOf(linked, uncategorized).getSpent()).isEqualTo(5_000);
        assertThat(transactionsOf(linked)).singleElement()
                .satisfies(transaction -> assertThat(transaction.getAccountSlot().getId())
                        .isEqualTo(slotOf(linked, uncategorized).getId()));
        String title = "[🤖AI추천] 처음보는집에서 결제한 5000원을 식비 슬롯에서 차감할까요?";
        String body = "(미분류 누적금액: 5000원)";
        assertNotifications(linked, new Expected(Notification.Type.UNCATEGORIZED, title, body));
        assertPushes(new Push(linked.token(), title, body));
        assertThat(SERVER.countRequests(FakeExternalServer.GPT)).isEqualTo(1);
    }

    @Test
    @DisplayName("매핑된 슬롯이 계좌에 없으면 GPT 추천으로 넘어간다")
    void mappedSlotNotOpened() {
        Linked linked = createLinkedAccount(1);
        mapMerchant("커피집", cafe);
        SERVER.recommend("커피집", "식비");
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "커피집", 4_500)));

        transactionService.checkTransactions();

        assertThat(slotOf(linked, uncategorized).getSpent()).isEqualTo(4_500);
        assertNotifications(linked, new Expected(Notification.Type.UNCATEGORIZED,
                "[🤖AI추천] 커피집에서 결제한 4500원을 식비 슬롯에서 차감할까요?", "(미분류 누적금액: 4500원)"));
    }

    @Test
    @DisplayName("미분류로 매핑된 가맹점은 추천을 받지 않고 미분류 슬롯의 지출로 처리한다")
    void mappedToUncategorized() {
        Linked linked = createLinkedAccount(1);
        mapMerchant("분류안함", uncategorized);
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분류안함", 700)));

        transactionService.checkTransactions();

        assertThat(slotOf(linked, uncategorized).getSpent()).isEqualTo(700);
        assertNotifications(linked,
                new Expected(Notification.Type.BUDGET,
                        "[⚠️예산초과] 미분류슬롯의 예산이 초과됐어요!", "(초과금액: 700원)"),
                new Expected(Notification.Type.SLOT,
                        "[💸지출알림] 분류안함에서 결제한 700원을 미분류 슬롯에서 차감했어요!🚀", "(⚠️미분류 슬롯 초과금액: 700원)"));
        assertThat(SERVER.countRequests(FakeExternalServer.GPT)).isZero();
    }

    @Test
    @DisplayName("추천받은 슬롯이 계좌에 없거나 없는 이름이면 미분류 지출 알림을 보낸다")
    void recommendationNotUsable() {
        Linked linked = createLinkedAccount(1);
        SERVER.recommend("커피집", "카페");
        SERVER.recommend("이상한집", "없는슬롯");
        SERVER.setTransactions(linked.accountNo(),
                List.of(withdrawal(101, "커피집", 4_500), withdrawal(102, "이상한집", 500)));

        transactionService.checkTransactions();

        assertThat(slotOf(linked, uncategorized).getSpent()).isEqualTo(5_000);
        assertNotifications(linked,
                new Expected(Notification.Type.UNCATEGORIZED,
                        "[🚀미분류 지출발생] 커피집에서 결제한 4500원을 슬롯에 분배해주세요!", "(미분류 누적금액: 4500원)"),
                new Expected(Notification.Type.UNCATEGORIZED,
                        "[🚀미분류 지출발생] 이상한집에서 결제한 500원을 슬롯에 분배해주세요!", "(미분류 누적금액: 5000원)"));
    }

    @Test
    @DisplayName("입금과 이체는 GPT를 부르지 않고 미분류에 순서대로 누적한다")
    void depositsAndTransfers() {
        Linked linked = createLinkedAccount(1);
        SERVER.setTransactions(linked.accountNo(), List.of(
                transaction(101, "입금", "회사", 1_000),
                transaction(102, "입금(이체)", "친구", 2_000),
                transaction(103, "출금(이체)", "친구", 3_000)));

        transactionService.checkTransactions();

        assertThat(slotOf(linked, uncategorized).getSpent()).isEqualTo(6_000);
        assertThat(transactionsOf(linked)).extracting(Transaction::getUniqueNo).containsExactly(101L, 102L, 103L);
        assertNotifications(linked,
                new Expected(Notification.Type.UNCATEGORIZED,
                        "[✉️입금알림] 회사님이 입금하신 1000원을 미분류 금액으로 증액했어요!", "(미분류 누적금액: 1000원)"),
                new Expected(Notification.Type.UNCATEGORIZED,
                        "[✉️입금알림] 친구님이 입금하신 2000원을 미분류 금액으로 증액했어요!", "(미분류 누적금액: 3000원)"),
                new Expected(Notification.Type.UNCATEGORIZED,
                        "[🚀미분류 지출발생] 친구님에게 입금한 3000원을 슬롯에 분배해주세요!", "(미분류 누적금액: 6000원)"));
        assertThat(SERVER.countRequests(FakeExternalServer.GPT)).isZero();
    }

    @Test
    @DisplayName("이미 반영한 거래는 다시 반영하지 않는다")
    void alreadySynced() {
        Linked linked = createLinkedAccount(1);
        mapMerchant("분식집", food);
        SERVER.setTransactions(linked.accountNo(),
                List.of(withdrawal(100, "분식집", 9_999), withdrawal(101, "분식집", 8_000)));

        transactionService.checkTransactions();
        transactionService.checkTransactions();

        assertThat(slotOf(linked, food).getSpent()).isEqualTo(8_000);
        assertThat(transactionsOf(linked)).extracting(Transaction::getUniqueNo).containsExactly(101L);
        assertThat(notificationsOf(linked)).hasSize(1);
    }

    @Test
    @DisplayName("거래 목록의 순서가 뒤섞이면 앞에서 반영한 번호보다 큰 거래만 새 거래로 본다")
    void unorderedHistory() {
        Linked linked = createLinkedAccount(1);
        mapMerchant("분식집", food);
        SERVER.setTransactions(linked.accountNo(), List.of(
                withdrawal(102, "분식집", 200),
                withdrawal(101, "추천이필요한집", 100), // 물어보면 실패하는 가맹점이지만 건너뛰므로 묻지 않는다
                withdrawal(104, "분식집", 400),
                withdrawal(103, "분식집", 300)));

        transactionService.checkTransactions();

        assertThat(transactionsOf(linked)).extracting(Transaction::getUniqueNo).containsExactly(102L, 104L);
        assertThat(slotOf(linked, food).getSpent()).isEqualTo(600);
        assertThat(accountRepository.findById(linked.accountId()).orElseThrow().getLastSyncedTransactionUniqueNo())
                .isEqualTo(104);
        assertThat(SERVER.countRequests(FakeExternalServer.GPT)).isZero();
    }

    @Test
    @DisplayName("한 사용자의 여러 계좌와 여러 사용자를 각각 반영한다")
    void severalAccounts() {
        Linked first = createLinkedAccount(1);
        Linked second = createAccount(userRepository.findById(first.userId()).orElseThrow(), "account-1b", first.token());
        Linked third = createLinkedAccount(2);
        mapMerchant("분식집", food);
        SERVER.setTransactions(first.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));
        SERVER.setTransactions(second.accountNo(), List.of(transaction(102, "입금", "회사", 2_000)));
        SERVER.setTransactions(third.accountNo(), List.of(withdrawal(103, "분식집", 3_000)));

        transactionService.checkTransactions();

        assertThat(slotOf(first, food).getSpent()).isEqualTo(1_000);
        assertThat(slotOf(second, uncategorized).getSpent()).isEqualTo(2_000);
        assertThat(slotOf(third, food).getSpent()).isEqualTo(3_000);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(SERVER.pushes())
                .extracting(Push::token)
                .containsExactlyInAnyOrder(first.token(), first.token(), third.token()));
    }

    @Test
    @DisplayName("푸시가 성공한 알림은 발송됨으로 저장한다")
    void marksDelivered() {
        Linked linked = createLinkedAccount(1);
        // 리팩토링 전에는 전체 커밋 전에 푸시 응답이 와야 저장됐다. 뒤쪽 계좌를 느리게 해서 그 조건을 맞춘다.
        Linked slow = createLinkedAccount(2);
        SERVER.delayHistoryOf(slow.accountNo(), Duration.ofSeconds(1));
        mapMerchant("분식집", food);
        SERVER.setTransactions(linked.accountNo(), List.of(withdrawal(101, "분식집", 1_000)));

        transactionService.checkTransactions();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(notificationsOf(linked)).singleElement()
                .satisfies(notification -> {
                    assertThat(notification.getIsDelivered()).isTrue();
                    assertThat(notification.getDeliveredAt()).isNotNull();
                }));
    }

    @Test
    @DisplayName("처음에는 정해 둔 시작일부터, 성공한 뒤에는 오늘부터 조회한다")
    void startDateAdvances() {
        Linked linked = createLinkedAccount(1);

        transactionService.checkTransactions();
        transactionService.checkTransactions();

        assertThat(SERVER.historyStartDates(linked.accountNo()))
                .containsExactly("20250927", LocalDateTimeFormatter.formatter().get("date"));
    }

    private record Expected(Notification.Type type, String title, String body) {
    }

    private void assertNotifications(Linked linked, Expected... expected) {
        assertThat(notificationsOf(linked))
                .extracting(notification ->
                        new Expected(notification.getType(), notification.getTitle(), notification.getBody()))
                .containsExactly(expected);
    }

    private void assertPushes(Push... expected) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(SERVER.pushes()).containsExactlyInAnyOrder(expected));
    }
}
