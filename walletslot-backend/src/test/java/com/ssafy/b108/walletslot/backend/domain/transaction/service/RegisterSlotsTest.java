package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotListRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotListResponseDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.service.SlotService;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 슬롯을 몇 번 편성해도 계좌의 미분류 슬롯은 하나뿐이어야 한다. 둘이면 동기화, 더치페이, 슬롯 삭제가 실패한다. */
@Import(SlotService.class)
class RegisterSlotsTest extends TransactionSyncTestSupport {

    @Autowired SlotService slotService;

    private User user;
    private Account account;

    @BeforeEach
    void prepareEmptyAccount() {
        user = createUser(1);
        account = accountRepository.save(Account.builder()
                .user(user).bank(bank).encryptedAccountNo("unused").balance(10_000).lastSyncedTransactionUniqueNo(100L).build());
    }

    @Test
    @DisplayName("다시 편성해도 미분류 슬롯을 더 만들지 않고, 이후 슬롯 삭제가 된다")
    void registerAgain() {
        register(slot(food, 3_000));
        AccountSlot before = onlyUncategorized();
        register(slot(cafe, 2_000));

        assertThat(onlyUncategorized()).satisfies(after -> {
            assertThat(after.getId()).isEqualTo(before.getId());
            assertThat(after.getCurrentBudget()).isEqualTo(7_000);
        });

        String cafeUuid = accountSlotRepository.findByAccountAndSlot(account, cafe).orElseThrow().getUuid();
        slotService.removeAccountSlot(user.getId(), account.getUuid(), cafeUuid);
        assertThat(onlyUncategorized().getCurrentBudget()).isEqualTo(9_000);
    }

    @Test
    @DisplayName("처음 편성에 미분류를 직접 넣으면 남은 금액을 그 슬롯에 더한다")
    void requestUncategorizedAtFirst() {
        register(slot(food, 3_000), slot(uncategorized, 1_000));

        assertThat(onlyUncategorized().getCurrentBudget()).isEqualTo(7_000);
    }

    @Test
    @DisplayName("다시 편성할 때 미분류를 직접 넣으면 원래 미분류 슬롯을 그대로 쓴다")
    void requestUncategorizedAgain() {
        register(slot(food, 3_000));
        AccountSlot before = onlyUncategorized();

        ModifyAccountSlotListResponseDto response = register(slot(uncategorized, 1_000));

        assertThat(onlyUncategorized().getId()).isEqualTo(before.getId());
        assertThat(onlyUncategorized().getCurrentBudget()).isEqualTo(7_000);
        assertThat(response.getData().getSlots()).extracting(ModifyAccountSlotListResponseDto.SlotDto::getAccountSlotId)
                .containsExactly(before.getUuid());
    }

    private static ModifyAccountSlotListRequestDto.SlotDto slot(Slot slot, long budget) {
        return new ModifyAccountSlotListRequestDto.SlotDto(slot.getUuid(), false, null, budget);
    }

    private ModifyAccountSlotListResponseDto register(ModifyAccountSlotListRequestDto.SlotDto... slots) {
        return slotService.modifyAccountSlots(user.getId(), account.getUuid(), Arrays.asList(slots));
    }

    private AccountSlot onlyUncategorized() {
        List<AccountSlot> found = accountSlotRepository.findByAccount(account).stream()
                .filter(accountSlot -> accountSlot.getSlot().getId() == 0L)
                .toList();
        assertThat(found).hasSize(1);
        return found.get(0);
    }
}
