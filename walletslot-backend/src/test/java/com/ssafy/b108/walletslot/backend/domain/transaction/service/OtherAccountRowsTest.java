package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.account.service.AccountService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportNotificationService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportPersistService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportServiceImpl;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.service.SlotService;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.AddSplitTransactionsRequestDto.SplitTransactionDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 자기 계좌 경로로 남의 슬롯, 거래, 리포트를 넘기면 거부하는지 본다.
 * 막지 않으면 잠근 계좌와 고치는 행의 계좌가 달라져, 계좌 잠금이 있어도 교착될 수 있다.
 */
@Import({SlotService.class, AccountService.class, AiReportServiceImpl.class, AiReportPersistService.class, AiReportNotificationService.class})
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=3000",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.ssafy.b108.walletslot.backend.domain.transaction.service.SqlProbe"
})
class OtherAccountRowsTest extends TransactionSyncTestSupport {

    @Autowired SlotService slotService;
    @Autowired AccountService accountService;
    @Autowired AiReportService aiReportService;

    private Linked mine;
    private Linked others;
    private String myAccount;
    private String othersAccount;
    private String mySlot;
    private String othersSlot;
    private String myTransaction;
    private String othersTransaction;

    @BeforeEach
    void prepareTwoAccounts() {
        jdbcTemplate.execute("ALTER TABLE slot_history ALTER COLUMN changed_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbcTemplate.execute("ALTER TABLE ai_report ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        mine = createLinkedAccount(1);
        others = createLinkedAccount(2);
        myAccount = accountRepository.findById(mine.accountId()).orElseThrow().getUuid();
        othersAccount = accountRepository.findById(others.accountId()).orElseThrow().getUuid();
        mySlot = slotOf(mine, food).getUuid();
        othersSlot = slotOf(others, food).getUuid();
        myTransaction = saveTransaction(mine, food, 1_000);
        othersTransaction = saveTransaction(others, food, 2_000);
    }

    @Test
    @DisplayName("남의 거래를 내 슬롯으로 옮길 수 없다")
    void moveTransaction() {
        assertRejected(() -> transactionService.modifyTransaction(mine.userId(), myAccount, othersTransaction, mySlot));
    }

    @Test
    @DisplayName("남의 거래를 나눌 수 없다")
    void splitTransaction() {
        assertRejected(() -> transactionService.addSplitTransactions(mine.userId(), myAccount, othersTransaction,
                List.of(new SplitTransactionDto(mySlot, 2_000L))));
    }

    @Test
    @DisplayName("내 거래를 남의 슬롯으로 나눌 수 없다")
    void splitIntoOthersSlot() {
        assertRejected(() -> transactionService.addSplitTransactions(mine.userId(), myAccount, myTransaction,
                List.of(new SplitTransactionDto(mySlot, 400L), new SplitTransactionDto(othersSlot, 600L))));
    }

    @Test
    @DisplayName("남의 거래를 더치페이할 수 없다")
    void dutchPay() {
        assertRejected(() -> transactionService.addDutchPayTransactions(mine.userId(), myAccount, othersTransaction, 2));
    }

    @Test
    @DisplayName("계좌가 없는 사용자는 더치페이로 거래가 있는지 알아낼 수 없다")
    void dutchPayDoesNotRevealTransaction() {
        Long stranger = createUser(3).getId();

        for (String transaction : List.of(myTransaction, "없는-거래")) {
            assertThat(catchThrowable(() -> transactionService.addDutchPayTransactions(stranger, myAccount, transaction, 2)))
                    .isInstanceOfSatisfying(AppException.class, exception -> {
                        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
                        assertThat(exception.getLocation()).isEqualTo("TransactionService - 021");
                    });
        }
    }

    @Test
    @DisplayName("거래를 나눌 때 대상 슬롯을 모두 확인한 뒤에 바꾸기 시작한다")
    void splitChecksEverySlotBeforeWriting() {
        List<String> statements = SqlProbe.record(() -> assertErrorCode(catchThrowable(() ->
                transactionService.addSplitTransactions(mine.userId(), myAccount, myTransaction,
                        List.of(new SplitTransactionDto(mySlot, 400L), new SplitTransactionDto(othersSlot, 600L)))), ErrorCode.BAD_REQUEST));

        assertThat(statements).isNotEmpty().allMatch(sql -> sql.startsWith("select "));
    }

    @Test
    @DisplayName("남의 슬롯 예산을 바꾸거나 0원으로 만들어 지울 수 없다")
    void changeBudget() {
        assertRejected(() -> slotService.modifyAccountSlot(mine.userId(), myAccount, othersSlot, new ModifyAccountSlotRequestDto("이름", 5L)));
        assertRejected(() -> slotService.modifyAccountSlot(mine.userId(), myAccount, othersSlot, new ModifyAccountSlotRequestDto(null, 0L)));
    }

    @Test
    @DisplayName("남의 슬롯을 지울 수 없다")
    void removeSlot() {
        assertRejected(() -> slotService.removeAccountSlot(mine.userId(), myAccount, othersSlot));
    }

    @Test
    @DisplayName("남의 리포트를 지울 수 없고, 내 리포트는 지울 수 있다")
    void deleteReport() {
        String othersReport = createReport(others, othersAccount);
        String myReport = createReport(mine, myAccount);

        assertRejected(() -> aiReportService.delete(mine.userId(), myAccount, othersReport));
        aiReportService.delete(mine.userId(), myAccount, myReport);

        assertThat(jdbcTemplate.queryForList("SELECT uuid FROM ai_report", String.class)).containsExactly(othersReport);
    }

    @Test
    @DisplayName("남의 거래 상세와 슬롯 기록을 볼 수 없다")
    void readOthersRows() {
        assertRejected(() -> transactionService.getAccountSlotTransactionDetail(mine.userId(), myAccount, mySlot, othersTransaction));
        assertRejected(() -> slotService.getSlotHistory(mine.userId(), myAccount, othersSlot));
    }

    @Test
    @DisplayName("계좌 상세는 주인만 볼 수 있다")
    void readOthersAccount() {
        assertErrorCode(catchThrowable(() -> accountService.getAccount(mine.userId(), othersAccount)), ErrorCode.FORBIDDEN);

        assertThat(accountService.getAccount(mine.userId(), myAccount).getData().getAccountNo()).isEqualTo(mine.accountNo());
    }

    @Test
    @DisplayName("두 사용자가 서로의 거래를 동시에 자기 슬롯으로 옮기려 해도 교착되지 않고 둘 다 거부된다")
    void crossAccountMoves() throws Exception {
        Map<String, Throwable> failures = new ConcurrentHashMap<>();

        SqlProbe.runTogether("update account_slot ", 2,
                () -> record(failures, "나", () -> transactionService.modifyTransaction(mine.userId(), myAccount, othersTransaction, mySlot)),
                () -> record(failures, "상대", () -> transactionService.modifyTransaction(others.userId(), othersAccount, myTransaction, othersSlot)));

        assertThat(failures).hasSize(2).allSatisfy((name, failure) -> assertErrorCode(failure, ErrorCode.BAD_REQUEST));
        assertNothingChanged();
    }

    private static Object record(Map<String, Throwable> failures, String name, ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        if (thrown != null) {
            failures.put(name, thrown);
        }
        return null;
    }

    private void assertRejected(ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertNothingChanged();
        assertErrorCode(thrown, ErrorCode.BAD_REQUEST);
    }

    private static void assertErrorCode(Throwable thrown, ErrorCode expected) {
        assertThat(thrown).isInstanceOfSatisfying(AppException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo(expected));
    }

    private void assertNothingChanged() {
        assertThat(slotOf(mine, food)).satisfies(slot -> {
            assertThat(slot.getSpent()).isEqualTo(1_000);
            assertThat(slot.getCurrentBudget()).isEqualTo(100_000);
        });
        assertThat(slotOf(others, food)).satisfies(slot -> {
            assertThat(slot.getSpent()).isEqualTo(2_000);
            assertThat(slot.getCurrentBudget()).isEqualTo(100_000);
            assertThat(slot.getCustomName()).isNull();
        });
        assertThat(transactionsOf(mine)).extracting(Transaction::getUuid).containsExactly(myTransaction);
        assertThat(transactionsOf(others)).extracting(Transaction::getUuid).containsExactly(othersTransaction);
    }

    private String createReport(Linked linked, String accountUuid) {
        return aiReportService.getReportByPeriod(linked.userId(), accountUuid,
                LocalDate.of(2025, 9, 1), LocalDate.of(2025, 9, 30), true, false).getData().getPersist().getId();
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
