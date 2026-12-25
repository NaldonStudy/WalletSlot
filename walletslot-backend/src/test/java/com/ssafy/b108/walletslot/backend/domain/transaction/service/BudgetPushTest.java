package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.PushEndpoint;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.service.SlotService;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.AddSplitTransactionsRequestDto.SplitTransactionDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 예산을 넘기는 변경은 푸시를 보낼 기기가 없거나 하나로 정해지지 않아도 저장되어야 한다.
 * 거래 동기화와 같이 알림은 남기고 푸시만 생략한다.
 */
@Import(SlotService.class)
class BudgetPushTest extends TransactionSyncTestSupport {

    @Autowired SlotService slotService;

    @BeforeEach
    void prepareHistoryTable() {
        jdbcTemplate.execute("ALTER TABLE slot_history ALTER COLUMN changed_at SET DEFAULT CURRENT_TIMESTAMP");
    }

    @Test
    @DisplayName("기기가 두 대면 변경과 알림을 저장하고 푸시만 생략한다")
    void twoDevices() {
        User user = createUser(1);
        createPushEndpoint(user, "phone-token");
        pushEndpointRepository.save(PushEndpoint.create(user, "tablet", PushEndpoint.Platform.ANDROID, "tablet-token", true));

        assertChangesAreSavedWithoutPush(user);
    }

    @Test
    @DisplayName("기기가 없으면 변경과 알림을 저장하고 푸시만 생략한다")
    void noDevice() {
        assertChangesAreSavedWithoutPush(createUser(1));
    }

    @Test
    @DisplayName("푸시 토큰이 비어 있으면 변경과 알림을 저장하고 푸시만 생략한다")
    void emptyToken() {
        User user = createUser(1);
        createPushEndpoint(user, null);

        assertChangesAreSavedWithoutPush(user);
    }

    @Test
    @DisplayName("기기가 활성 상태가 아니면 변경과 알림을 저장하고 푸시만 생략한다")
    void inactiveDevice() {
        User user = createUser(1);
        PushEndpoint endpoint = PushEndpoint.create(user, "phone", PushEndpoint.Platform.ANDROID, "phone-token", true);
        endpoint.changeStatus(PushEndpoint.Status.ACCOUNT_LOCKED);
        pushEndpointRepository.save(endpoint);

        assertChangesAreSavedWithoutPush(user);
    }

    /** 예산을 넘기는 네 작업을 차례로 해 본다. 작업마다 새 계좌를 쓴다. */
    private void assertChangesAreSavedWithoutPush(User user) {
        Map<String, Change> changes = new LinkedHashMap<>();
        changes.put("거래 이동", (linked, accountUuid, transaction) ->
                transactionService.modifyTransaction(user.getId(), accountUuid, transaction, slotOf(linked, cafe).getUuid()));
        changes.put("거래 나누기", (linked, accountUuid, transaction) ->
                transactionService.addSplitTransactions(user.getId(), accountUuid, transaction,
                        List.of(new SplitTransactionDto(slotOf(linked, cafe).getUuid(), 1_000L))));
        changes.put("더치페이", (linked, accountUuid, transaction) -> {
            // 이미 예산을 넘었는데 표시되지 않은 슬롯이라, 더치페이 뒤에도 넘어서 알림이 생긴다
            jdbcTemplate.update("UPDATE account_slot SET current_budget = 10 WHERE uuid = ?", slotOf(linked, food).getUuid());
            transactionService.addDutchPayTransactions(user.getId(), accountUuid, transaction, 2);
        });
        changes.put("예산 수정", (linked, accountUuid, transaction) ->
                slotService.modifyAccountSlot(user.getId(), accountUuid, slotOf(linked, food).getUuid(), new ModifyAccountSlotRequestDto(null, 10L)));

        SoftAssertions softly = new SoftAssertions();
        int no = 0;
        for (Map.Entry<String, Change> change : changes.entrySet()) {
            Linked linked = createAccount(user, "account-" + ++no, null);
            addSlot(linked.accountId(), food, 100_000L);
            addSlot(linked.accountId(), cafe, 100L);
            String transaction = saveTransaction(linked, food, 1_000);
            String accountUuid = accountRepository.findById(linked.accountId()).orElseThrow().getUuid();

            softly.assertThatCode(() -> change.getValue().apply(linked, accountUuid, transaction))
                    .as(change.getKey()).doesNotThrowAnyException();
            softly.assertThat(notificationsOf(linked)).as(change.getKey()).hasSize(no)
                    .extracting(Notification::getIsDelivered).containsOnly(false);
            softly.assertThat(accountSlotRepository.findByAccount(accountRepository.getReferenceById(linked.accountId())))
                    .as(change.getKey()).anyMatch(AccountSlot::isBudgetExceeded);
        }
        softly.assertAll();
        assertNoPush();
    }

    private void assertNoPush() {
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(SERVER.pushes()).isEmpty());
    }

    private interface Change {
        void apply(Linked linked, String accountUuid, String transactionUuid);
    }

    private String saveTransaction(Linked linked, Slot slot, long amount) {
        AccountSlot accountSlot = slotOf(linked, slot);
        accountSlot.increaseSpent(amount);
        accountSlotRepository.save(accountSlot);
        return transactionRepository.save(Transaction.builder()
                .account(accountRepository.getReferenceById(linked.accountId()))
                .accountSlot(accountSlot)
                .uniqueNo(1L).type("출금").summary("테스트").amount(amount).balance(0L)
                .transactionAt(LocalDateTime.of(2025, 10, 1, 0, 0))
                .build()).getUuid();
    }
}
