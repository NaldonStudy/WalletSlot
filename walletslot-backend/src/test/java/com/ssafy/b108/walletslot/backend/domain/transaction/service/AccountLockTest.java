package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.account.dto.ModifyAccountRequestDto;
import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.account.service.AccountService;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.AddSlotListRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotListRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.service.SlotService;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.AddSplitTransactionsRequestDto.SplitTransactionDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.SSAFYGetTransactionListResponseDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 한 계좌의 슬롯과 거래를 바꾸는 작업들이 동시에 와도 서로 교착되거나 덮어쓰지 않는지 본다.
 * H2는 외래 키 검사로 부모 행에 공유 잠금을 걸지 않으므로, 공유 잠금이 배타 잠금으로 바뀌며 생기는 교착은 여기서 재현되지 않는다.
 */
@Import({SlotService.class, AccountService.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=3000",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.ssafy.b108.walletslot.backend.domain.transaction.service.SqlProbe"
})
class AccountLockTest extends TransactionSyncTestSupport {

    private static final String UPDATE_SLOT = "update account_slot ";
    private static final String UPDATE_ACCOUNT = "update account ";

    @Autowired SlotService slotService;
    @Autowired AccountService accountService;
    @Autowired TransactionSyncWriter transactionSyncWriter;

    private Linked linked;
    private String accountUuid;
    private final Map<Slot, String> accountSlotUuids = new IdentityHashMap<>();

    @BeforeEach
    void prepareAccount() {
        jdbcTemplate.execute("ALTER TABLE slot_history ALTER COLUMN changed_at SET DEFAULT CURRENT_TIMESTAMP");
        linked = createLinkedAccount(1);
        addSlot(linked.accountId(), cafe, 100_000L);
        accountUuid = accountRepository.findById(linked.accountId()).orElseThrow().getUuid();
        for (Slot slot : List.of(uncategorized, food, cafe)) {
            accountSlotUuids.put(slot, slotOf(linked, slot).getUuid());
        }
    }

    @Test
    @DisplayName("두 거래를 서로 반대 방향으로 동시에 옮겨도 둘 다 성공한다")
    void moveInOppositeDirections() throws Exception {
        String inFood = saveTransaction(food, 1_000);
        String inCafe = saveTransaction(cafe, 2_000);

        SqlProbe.runTogether(UPDATE_SLOT, 2,
                () -> move(inFood, cafe),
                () -> move(inCafe, food));

        assertThat(slotOf(linked, food).getSpent()).isEqualTo(2_000);
        assertThat(slotOf(linked, cafe).getSpent()).isEqualTo(1_000);
    }

    @Test
    @DisplayName("두 거래를 서로 반대 순서의 슬롯으로 동시에 나눠도 둘 다 성공한다")
    void splitInOppositeOrders() throws Exception {
        String inFood = saveTransaction(food, 1_000);
        String inCafe = saveTransaction(cafe, 2_000);

        SqlProbe.runTogether(UPDATE_SLOT, 2,
                () -> split(inFood, Map.of(food, 400L, cafe, 600L), food, cafe),
                () -> split(inCafe, Map.of(food, 500L, cafe, 1_500L), cafe, food));

        assertThat(slotOf(linked, food).getSpent()).isEqualTo(900);
        assertThat(slotOf(linked, cafe).getSpent()).isEqualTo(2_100);
    }

    @Test
    @DisplayName("같은 슬롯의 거래 두 건을 동시에 옮겨도 지출금액이 덮어써지지 않는다")
    void concurrentMovesKeepBothAmounts() throws Exception {
        String first = saveTransaction(food, 1_000);
        String second = saveTransaction(food, 2_000);

        SqlProbe.runTogether(UPDATE_SLOT, 1,
                () -> move(first, cafe),
                () -> move(second, cafe));

        assertThat(slotOf(linked, food).getSpent()).isZero();
        assertThat(slotOf(linked, cafe).getSpent()).isEqualTo(3_000);
    }

    @Test
    @DisplayName("예산을 바꾸는 동안 동기화가 지출을 반영해도 둘 다 남는다")
    void budgetChangeAndSync() throws Exception {
        mapMerchant("분식집", food);

        SqlProbe.runTogether(UPDATE_SLOT, 1,
                () -> changeBudget(food, 50_000),
                () -> sync(101, "분식집", 1_000));

        AccountSlot slot = slotOf(linked, food);
        assertThat(slot.getSpent()).isEqualTo(1_000);
        assertThat(slot.getCurrentBudget()).isEqualTo(50_000);
    }

    @Test
    @DisplayName("계좌 별칭을 바꾸는 동안 동기화가 끝나도 마지막 거래 번호가 되돌아가지 않는다")
    void aliasChangeAndSync() throws Exception {
        SqlProbe.runTogether(UPDATE_ACCOUNT, 1,
                () -> accountService.modifyAccount(linked.userId(), accountUuid, new ModifyAccountRequestDto("생활비", null)),
                () -> sync(101, "분식집", 1_000));

        Account account = accountRepository.findById(linked.accountId()).orElseThrow();
        assertThat(account.getAlias()).isEqualTo("생활비");
        assertThat(account.getLastSyncedTransactionUniqueNo()).isEqualTo(101);
    }

    /**
     * H2는 READ_COMMITTED로 돌아서, 잠금 전에 다른 조회를 해도 잠금 뒤에는 최신 값을 읽는다.
     * MySQL의 REPEATABLE READ에서는 그 조회 시점의 스냅샷을 계속 읽어 갱신이 유실되지만 이 테스트들에서는 드러나지 않는다.
     * 그 문제는 첫 SQL이 계좌 잠금인지 보는 이 순서 검사로만 막고 있다.
     *
     * 잠금 조회의 조건도 여기서 고정한다. 여기 테이블은 엔티티로 만들어 account.uuid에 유니크 인덱스가 있지만,
     * 공개 스키마(exec/schema.sql)의 account에는 PK와 (user_id, uuid) 유니크 키, 외래 키 인덱스뿐이다.
     * uuid만으로 찾으면 MySQL은 테이블을 훑으며 다른 계좌의 행까지 잠글 수 있으므로 user_id를 함께 써야 한다.
     */
    @Test
    @DisplayName("슬롯과 거래를 바꾸는 작업은 모두 계좌 행 잠금으로 시작한다")
    void everyWriteStartsWithAccountLock() {
        User newcomer = createUser(2);
        Account empty = accountRepository.save(Account.builder()
                .user(newcomer).bank(bank).encryptedAccountNo("unused").balance(10_000).build());
        Linked toDelete = createAccount(newcomer, "account-3", null);
        String toDeleteUuid = accountRepository.findById(toDelete.accountId()).orElseThrow().getUuid();
        Slot shopping = slotRepository.save(Slot.builder().name("쇼핑").rank(4).build());
        addSlot(linked.accountId(), shopping, 0L);
        String shoppingUuid = slotOf(linked, shopping).getUuid();
        Slot travel = slotRepository.save(Slot.builder().name("여행").rank(3).build());
        String moved = saveTransaction(food, 1_000);
        String divided = saveTransaction(food, 1_000);
        String dutch = saveTransaction(food, 1_000);

        Map<String, Runnable> writes = new LinkedHashMap<>();
        writes.put("거래 이동", () -> move(moved, cafe));
        writes.put("거래 나누기", () -> split(divided, Map.of(food, 400L, cafe, 600L), food, cafe));
        writes.put("더치페이", () -> transactionService.addDutchPayTransactions(linked.userId(), accountUuid, dutch, 2));
        writes.put("예산 수정", () -> changeBudget(food, 50_000));
        writes.put("슬롯 추가", () -> slotService.addSlots(linked.userId(), accountUuid,
                List.of(new AddSlotListRequestDto.SlotDto(travel.getUuid(), false, null, -5_000L))));
        writes.put("슬롯 삭제", () -> slotService.removeAccountSlot(linked.userId(), accountUuid, shoppingUuid));
        writes.put("슬롯 편성", () -> slotService.modifyAccountSlots(newcomer.getId(), empty.getUuid(),
                List.of(new ModifyAccountSlotListRequestDto.SlotDto(food.getUuid(), false, null, 1_000L))));
        writes.put("계좌 수정", () -> accountService.modifyAccount(linked.userId(), accountUuid, new ModifyAccountRequestDto("생활비", null)));
        writes.put("계좌 삭제", () -> accountService.deleteLinkedAccount(newcomer.getId(), toDeleteUuid));
        writes.put("거래 동기화", () -> sync(101, "분식집", 1_000));

        Map<String, String> firstStatements = new LinkedHashMap<>();
        writes.forEach((name, write) -> firstStatements.put(name, SqlProbe.record(write).get(0)));

        assertThat(firstStatements).allSatisfy((name, sql) -> {
            assertThat(sql).as(name).contains(" from account ").endsWith(" for update");
            if (name.equals("거래 동기화")) {
                assertThat(sql).as(name).matches(".* where \\w+\\.id=\\? for update");
            } else {
                assertThat(sql).as(name).matches(".* where \\w+\\.user_id=\\? and \\w+\\.uuid=\\? for update");
            }
        });
    }

    @Test
    @DisplayName("푸시 토큰 발급이 느려도 잠금을 쥔 채 기다리지 않고, 푸시는 커밋 뒤에 보내 결과를 남긴다")
    void pushIsSentAfterCommit() {
        SERVER.delay(FakeExternalServer.TOKEN, Duration.ofSeconds(2));
        String transaction = saveTransaction(food, 200_000);
        MAX_CONNECTION_USAGE_MILLIS.set(0);

        move(transaction, cafe);

        assertThat(MAX_CONNECTION_USAGE_MILLIS.get()).isLessThan(1_000);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(SERVER.pushes()).hasSize(1);
            assertThat(notificationsOf(linked)).extracting(Notification::getIsDelivered).containsExactly(true);
        });
    }

    private Object move(String transactionUuid, Slot to) {
        return transactionService.modifyTransaction(linked.userId(), accountUuid, transactionUuid, uuidOf(to));
    }

    private Object split(String transactionUuid, Map<Slot, Long> amounts, Slot... order) {
        List<SplitTransactionDto> parts = Arrays.stream(order)
                .map(slot -> new SplitTransactionDto(uuidOf(slot), amounts.get(slot)))
                .toList();
        return transactionService.addSplitTransactions(linked.userId(), accountUuid, transactionUuid, parts);
    }

    private Object changeBudget(Slot slot, long budget) {
        return slotService.modifyAccountSlot(linked.userId(), accountUuid, uuidOf(slot), new ModifyAccountSlotRequestDto(null, budget));
    }

    private Object sync(long uniqueNo, String merchantName, long amount) {
        SSAFYGetTransactionListResponseDto.Transaction transaction = new ObjectMapper()
                .convertValue(withdrawal(uniqueNo, merchantName, amount), SSAFYGetTransactionListResponseDto.Transaction.class);
        return transactionSyncWriter.apply(linked.accountId(), List.of(transaction), Map.of(merchantName, ""), 900_000L);
    }

    /** SQL 기록과 만나는 지점에 준비용 조회가 섞이지 않게 미리 읽어 둔 값을 쓴다. */
    private String uuidOf(Slot slot) {
        return accountSlotUuids.get(slot);
    }

    /** 지출이 반영된 거래 한 건을 직접 넣는다. */
    private String saveTransaction(Slot slot, long amount) {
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
