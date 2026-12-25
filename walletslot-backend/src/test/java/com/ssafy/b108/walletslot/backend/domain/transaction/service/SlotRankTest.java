package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.AddSlotListRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.AddSlotListResponseDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotListRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotListResponseDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.service.SlotService;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 모든 사용자가 함께 쓰는 slot 행의 rank를 여러 사용자가 동시에 바꿔도 교착되거나 덮어쓰지 않는지 본다.
 * account_slot을 넣을 때 외래 키 검사가 slot 행에 거는 공유 잠금은 H2에 없으므로, 여기서는 SQL 순서까지만 확인한다.
 */
@Import(SlotService.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=3000",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.ssafy.b108.walletslot.backend.domain.transaction.service.SqlProbe"
})
class SlotRankTest extends TransactionSyncTestSupport {

    private static final String UPDATE_SLOT_TYPE = "update slot ";

    @Autowired SlotService slotService;

    private record Owner(Long userId, String accountUuid) {
    }

    @Test
    @DisplayName("두 사용자가 같은 종류의 슬롯을 서로 반대 순서로 동시에 편성해도 둘 다 성공한다")
    void registerInOppositeOrders() throws Exception {
        Owner first = createEmptyAccount(1);
        Owner second = createEmptyAccount(2);

        SqlProbe.runTogether(UPDATE_SLOT_TYPE, 2,
                () -> register(first, food, cafe),
                () -> register(second, cafe, food));

        assertThat(rankOf(food)).isEqualTo(food.getRank() + 2);
        assertThat(rankOf(cafe)).isEqualTo(cafe.getRank() + 2);
    }

    @Test
    @DisplayName("두 사용자가 같은 슬롯을 동시에 편성하면 rank가 두 번 오른다")
    void registerSameSlot() throws Exception {
        Owner first = createEmptyAccount(1);
        Owner second = createEmptyAccount(2);

        SqlProbe.runTogether(UPDATE_SLOT_TYPE, 1,
                () -> register(first, food),
                () -> register(second, food));

        assertThat(rankOf(food)).isEqualTo(food.getRank() + 2);
    }

    @Test
    @DisplayName("한 사용자가 슬롯을 지우는 동안 다른 사용자가 같은 슬롯을 편성해도 rank가 맞는다")
    void removeAndRegister() throws Exception {
        Linked linked = createLinkedAccount(1);
        String accountUuid = accountRepository.findById(linked.accountId()).orElseThrow().getUuid();
        String accountSlotUuid = slotOf(linked, food).getUuid();
        Owner other = createEmptyAccount(2);

        SqlProbe.runTogether(UPDATE_SLOT_TYPE, 1,
                () -> slotService.removeAccountSlot(linked.userId(), accountUuid, accountSlotUuid),
                () -> register(other, food));

        assertThat(rankOf(food)).isEqualTo(food.getRank());
    }

    @Test
    @DisplayName("편성할 때 rank를 먼저 올리고 account_slot을 넣는다. 응답은 요청 순서 그대로다")
    void updateRankBeforeInsert() {
        Owner owner = createEmptyAccount(1);
        ModifyAccountSlotListResponseDto[] response = new ModifyAccountSlotListResponseDto[1];

        List<String> statements = SqlProbe.record(() -> response[0] = register(owner, cafe, food)).stream()
                .filter(sql -> sql.startsWith(UPDATE_SLOT_TYPE) || sql.startsWith("insert into account_slot "))
                .map(sql -> sql.startsWith(UPDATE_SLOT_TYPE) ? "rank" : "insert")
                .toList();

        assertThat(statements).containsExactly("rank", "rank", "insert", "insert", "insert");
        assertThat(response[0].getData().getSlots())
                .extracting(ModifyAccountSlotListResponseDto.SlotDto::getName).containsExactly("카페", "식비");
    }

    @Test
    @DisplayName("슬롯을 추가할 때는 slot id 순서로 넣는다. 응답은 요청 순서 그대로다")
    void addInSlotIdOrder() {
        Linked linked = createAccount(createUser(1), "account-1", null);
        String accountUuid = accountRepository.findById(linked.accountId()).orElseThrow().getUuid();

        AddSlotListResponseDto response = slotService.addSlots(linked.userId(), accountUuid, List.of(
                new AddSlotListRequestDto.SlotDto(cafe.getUuid(), false, null, 0L),
                new AddSlotListRequestDto.SlotDto(food.getUuid(), false, null, 0L)));

        assertThat(accountSlotRepository.findAll().stream()
                .sorted(Comparator.comparing(AccountSlot::getId))
                .map(accountSlot -> accountSlot.getSlot().getId()))
                .containsExactly(0L, food.getId(), cafe.getId());
        assertThat(response.getData().getSlots())
                .extracting(AddSlotListResponseDto.SlotDto::getName).containsExactly("카페", "식비");
    }

    private Owner createEmptyAccount(int no) {
        User user = createUser(no);
        Account account = accountRepository.save(Account.builder()
                .user(user).bank(bank).encryptedAccountNo("unused").balance(100_000).build());
        return new Owner(user.getId(), account.getUuid());
    }

    private ModifyAccountSlotListResponseDto register(Owner owner, Slot... slots) {
        return slotService.modifyAccountSlots(owner.userId(), owner.accountUuid(), Arrays.stream(slots)
                .map(slot -> new ModifyAccountSlotListRequestDto.SlotDto(slot.getUuid(), false, null, 1_000L))
                .toList());
    }

    private int rankOf(Slot slot) {
        return slotRepository.findById(slot.getId()).orElseThrow().getRank();
    }
}
