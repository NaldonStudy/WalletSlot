package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.service.SlotService;
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** 슬롯을 지우거나 예산을 0원으로 바꾸면 예산, 지출금액, 거래를 미분류로 옮긴다. */
@Import(SlotService.class)
@TestPropertySource(properties =
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.ssafy.b108.walletslot.backend.domain.transaction.service.SqlProbe")
class RemoveSlotTest extends TransactionSyncTestSupport {

    @Autowired SlotService slotService;

    private Linked linked;
    private String accountUuid;

    @BeforeEach
    void prepareAccount() {
        linked = createLinkedAccount(1);
        accountUuid = accountRepository.findById(linked.accountId()).orElseThrow().getUuid();
    }

    @Test
    @DisplayName("예산을 0원으로 바꾸면 슬롯이 사라지고 예산, 지출금액, 거래가 미분류로 옮겨진다")
    void removeByZeroBudget() {
        String transaction = saveTransaction(1_000);

        slotService.modifyAccountSlot(linked.userId(), accountUuid, slotOf(linked, food).getUuid(), new ModifyAccountSlotRequestDto(null, 0L));

        assertMovedToUncategorized(transaction);
    }

    @Test
    @DisplayName("슬롯을 삭제해도 예산, 지출금액, 거래가 미분류로 옮겨진다")
    void removeByDelete() {
        String transaction = saveTransaction(1_000);

        slotService.removeAccountSlot(linked.userId(), accountUuid, slotOf(linked, food).getUuid());

        assertMovedToUncategorized(transaction);
    }

    @Test
    @DisplayName("미분류 슬롯은 예산을 0원으로 바꾸거나 삭제해서 지울 수 없다")
    void keepUncategorizedSlot() {
        String uncategorizedUuid = slotOf(linked, uncategorized).getUuid();

        Throwable zeroBudget = catchThrowable(() -> slotService.modifyAccountSlot(
                linked.userId(), accountUuid, uncategorizedUuid, new ModifyAccountSlotRequestDto(null, 0L)));
        Throwable delete = catchThrowable(() -> slotService.removeAccountSlot(linked.userId(), accountUuid, uncategorizedUuid));

        assertThat(accountSlotRepository.findAll()).hasSize(2);
        assertThat(List.of(zeroBudget, delete)).allSatisfy(thrown ->
                assertThat(thrown).isInstanceOfSatisfying(AppException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.BAD_REQUEST)));
    }

    @Test
    @DisplayName("옮겨 받은 미분류 슬롯의 예산 초과 표시를 다시 계산한다")
    void recalculateBudgetExceeded() {
        saveTransaction(1_500);
        jdbcTemplate.update("UPDATE account_slot SET current_budget = 1000 WHERE uuid = ?", slotOf(linked, food).getUuid());

        slotService.removeAccountSlot(linked.userId(), accountUuid, slotOf(linked, food).getUuid());

        assertThat(slotOf(linked, uncategorized)).satisfies(slot -> {
            assertThat(slot.getSpent()).isEqualTo(1_500);
            assertThat(slot.getCurrentBudget()).isEqualTo(1_000);
            assertThat(slot.isBudgetExceeded()).isTrue();
        });

        // 초과 상태인 미분류에 예산이 넉넉한 슬롯이 합쳐지면 초과가 풀린다
        addSlot(linked.accountId(), cafe, 10_000L);
        slotService.removeAccountSlot(linked.userId(), accountUuid, slotOf(linked, cafe).getUuid());
        assertThat(slotOf(linked, uncategorized).isBudgetExceeded()).isFalse();
    }

    @Test
    @DisplayName("거래가 여러 건이어도 UPDATE 한 번으로 옮긴다")
    void moveTransactionsAtOnce() {
        for (int i = 0; i < 5; i++) {
            saveTransaction(1_000);
        }
        String foodUuid = slotOf(linked, food).getUuid();

        List<String> statements = SqlProbe.record(() -> slotService.removeAccountSlot(linked.userId(), accountUuid, foodUuid));

        assertThat(statements).filteredOn(sql -> sql.startsWith("update transaction ")).hasSize(1);
        assertThat(statements).noneMatch(sql -> sql.startsWith("select ") && sql.contains(" from transaction "));
        Long uncategorizedId = slotOf(linked, uncategorized).getId();
        assertThat(transactionsOf(linked)).hasSize(5)
                .allSatisfy(transaction -> assertThat(transaction.getAccountSlot().getId()).isEqualTo(uncategorizedId));
    }

    private void assertMovedToUncategorized(String transactionUuid) {
        AccountSlot remaining = slotOf(linked, uncategorized);
        assertThat(accountSlotRepository.findAll()).extracting(AccountSlot::getId).containsExactly(remaining.getId());
        assertThat(remaining.getCurrentBudget()).isEqualTo(100_000);
        assertThat(remaining.getSpent()).isEqualTo(1_000);
        assertThat(transactionsOf(linked)).singleElement().satisfies(transaction ->
                assertThat(transaction.getAccountSlot().getId()).isEqualTo(remaining.getId()));
        assertThat(slotRepository.findById(food.getId()).orElseThrow().getRank()).isEqualTo(food.getRank() - 1);

        // 그 거래를 다시 다른 슬롯으로 옮겨도 미분류 지출이 음수가 되지 않는다
        addSlot(linked.accountId(), cafe, 10_000L);
        transactionService.modifyTransaction(linked.userId(), accountUuid, transactionUuid, slotOf(linked, cafe).getUuid());
        assertThat(slotOf(linked, uncategorized).getSpent()).isZero();
    }

    /** 지출이 반영된 거래 한 건을 식비 슬롯에 넣는다. */
    private String saveTransaction(long amount) {
        AccountSlot accountSlot = slotOf(linked, food);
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
