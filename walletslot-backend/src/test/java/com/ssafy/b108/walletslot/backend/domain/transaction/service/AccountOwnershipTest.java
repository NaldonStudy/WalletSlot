package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.account.dto.ModifyAccountRequestDto;
import com.ssafy.b108.walletslot.backend.domain.account.service.AccountService;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.AddSlotListRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotListRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.ModifyAccountSlotRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.RecommendSlotsByProfileRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.service.SlotService;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.AddSplitTransactionsRequestDto.SplitTransactionDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.domain.user.entity.Email;
import com.ssafy.b108.walletslot.backend.domain.user.repository.EmailRepository;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 계좌 주인만 계좌를 보고 바꿀 수 있는지 본다.
 * Long을 ==, !=로 비교하면 127까지만 우연히 맞으므로 사용자 id를 1000번대로 둔다.
 */
@Import({SlotService.class, AccountService.class})
class AccountOwnershipTest extends TransactionSyncTestSupport {

    private static final LocalDateTime CURSOR = LocalDateTime.of(2030, 1, 1, 0, 0);

    @Autowired SlotService slotService;
    @Autowired AccountService accountService;
    @Autowired EmailRepository emailRepository;

    private Linked owned;
    private Long strangerId;
    private String accountUuid;
    private String foodUuid;

    @BeforeEach
    void prepareAccount() {
        jdbcTemplate.execute("ALTER TABLE slot_history ALTER COLUMN changed_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbcTemplate.execute("ALTER TABLE `user` ALTER COLUMN id RESTART WITH 1000");
        owned = createLinkedAccount(1);
        strangerId = createUser(2).getId();
        accountUuid = accountRepository.findById(owned.accountId()).orElseThrow().getUuid();
        foodUuid = slotOf(owned, food).getUuid();
    }

    @Test
    @DisplayName("id가 127보다 큰 사용자도 자기 계좌는 모두 쓸 수 있다")
    void ownerIsAllowed() {
        SoftAssertions softly = new SoftAssertions();
        operationsWithoutBank().forEach((name, operation) ->
                softly.assertThatCode(() -> operation.accept(owned.userId())).as(name).doesNotThrowAnyException());
        softly.assertAll();
    }

    @Test
    @DisplayName("id가 127보다 큰 사용자도 금융망을 부르는 작업을 자기 계좌로 쓸 수 있다")
    void ownerIsAllowedToCallBank() {
        emailRepository.save(Email.snapshot(userRepository.findById(owned.userId()).orElseThrow(),
                "사용자1", FakeExternalServer.HOLDER_NAME + "@example.invalid", true));

        SoftAssertions softly = new SoftAssertions();
        operationsCallingBank().forEach((name, operation) ->
                softly.assertThatCode(() -> operation.accept(owned.userId())).as(name).doesNotThrowAnyException());
        softly.assertAll();
    }

    @Test
    @DisplayName("남의 계좌는 볼 수도 바꿀 수도 없다")
    void strangerIsForbidden() {
        Map<String, Consumer<Long>> operations = operationsCallingBank();
        operations.putAll(operationsWithoutBank());
        operations.put("계좌 상세", userId -> accountService.getAccount(userId, accountUuid));

        SoftAssertions softly = new SoftAssertions();
        operations.forEach((name, operation) -> {
            Throwable thrown = catchThrowable(() -> operation.accept(strangerId));
            softly.assertThat(thrown).as(name).isInstanceOfSatisfying(AppException.class,
                    exception -> assertThat(exception.getErrorCode()).as(name).isEqualTo(expectedErrorFor(name)));
        });
        softly.assertAll();
        assertThat(accountRepository.findById(owned.accountId()).orElseThrow().getAlias()).isNull();
    }

    @Test
    @DisplayName("남의 계좌는 지울 수 없다")
    void strangerCannotDelete() {
        Throwable thrown = catchThrowable(() -> accountService.deleteLinkedAccount(strangerId, accountUuid));

        assertThat(accountRepository.findById(owned.accountId())).isPresent();
        assertThat(thrown).isInstanceOfSatisfying(AppException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    /** 바꾸는 작업은 사용자 id와 계좌 uuid를 함께 조건으로 잠그므로 남의 계좌는 없는 계좌와 같다. 조회는 403으로 구분한다. */
    private static ErrorCode expectedErrorFor(String operation) {
        return switch (operation) {
            case "슬롯 추가" -> ErrorCode.ACCOUNT_NOT_FOUND;
            case "거래 이동", "거래 나누기", "더치페이", "예산 수정", "슬롯 삭제", "슬롯 편성", "계좌 수정" -> ErrorCode.NOT_FOUND;
            default -> ErrorCode.FORBIDDEN;
        };
    }

    @Test
    @DisplayName("id가 127보다 큰 사용자도 자기 계좌를 지울 수 있다")
    void ownerCanDelete() {
        accountService.deleteLinkedAccount(owned.userId(), accountUuid);

        assertThat(accountRepository.findById(owned.accountId())).isEmpty();
    }

    private Map<String, Consumer<Long>> operationsCallingBank() {
        Map<String, Consumer<Long>> operations = new LinkedHashMap<>();
        operations.put("계좌 잔액 조회", userId -> accountService.getAccountBalance(userId, accountUuid));
        operations.put("3개월 거래 확인", userId -> transactionService.checkAccountTransactionHistory(userId, accountUuid));
        operations.put("슬롯 추천", userId -> slotService.recommendSlots(userId, accountUuid, "20250901", "20250930"));
        operations.put("프로필로 슬롯 추천", userId -> slotService.recommendSlotsByProfile(userId, accountUuid,
                new RecommendSlotsByProfileRequestDto(true, null, true)));
        return operations;
    }

    private Map<String, Consumer<Long>> operationsWithoutBank() {
        addSlot(owned.accountId(), cafe, 0L);
        String cafeUuid = slotOf(owned, cafe).getUuid();
        String travel = slotRepository.save(Slot.builder()
                .name("여행").rank(3).build()).getUuid();
        String detail = saveTransaction();
        String moved = saveTransaction();
        String divided = saveTransaction();
        String dutch = saveTransaction();

        Map<String, Consumer<Long>> operations = new LinkedHashMap<>();
        operations.put("계좌 거래내역", userId -> transactionService.getAccountTransactions(userId, accountUuid, CURSOR));
        operations.put("슬롯 거래내역", userId -> transactionService.getAccountSlotTransactions(userId, accountUuid, foodUuid, CURSOR));
        operations.put("슬롯 일별 지출", userId -> transactionService.getAccountSlotTransactionDailySpending(userId, accountUuid, foodUuid));
        operations.put("거래 상세", userId -> transactionService.getAccountSlotTransactionDetail(userId, accountUuid, foodUuid, detail));
        operations.put("거래 이동", userId -> transactionService.modifyTransaction(userId, accountUuid, moved, foodUuid));
        operations.put("거래 나누기", userId -> transactionService.addSplitTransactions(userId, accountUuid, divided,
                List.of(new SplitTransactionDto(foodUuid, 1_000L))));
        operations.put("더치페이", userId -> transactionService.addDutchPayTransactions(userId, accountUuid, dutch, 2));
        operations.put("슬롯 목록", userId -> slotService.getAccountSlotList(userId, accountUuid));
        operations.put("슬롯 기록", userId -> slotService.getSlotHistory(userId, accountUuid, foodUuid));
        operations.put("예산 수정", userId -> slotService.modifyAccountSlot(userId, accountUuid, foodUuid, new ModifyAccountSlotRequestDto(null, 50_000L)));
        operations.put("슬롯 추가", userId -> slotService.addSlots(userId, accountUuid,
                List.of(new AddSlotListRequestDto.SlotDto(travel, false, null, -100_000L))));
        operations.put("슬롯 삭제", userId -> slotService.removeAccountSlot(userId, accountUuid, cafeUuid));
        operations.put("계좌 수정", userId -> accountService.modifyAccount(userId, accountUuid, new ModifyAccountRequestDto("생활비", null)));
        operations.put("슬롯 편성", userId -> slotService.modifyAccountSlots(userId, accountUuid,
                List.of(new ModifyAccountSlotListRequestDto.SlotDto(food.getUuid(), false, null, 0L))));
        return operations;
    }

    private String saveTransaction() {
        return transactionRepository.save(Transaction.builder()
                .account(accountRepository.getReferenceById(owned.accountId()))
                .accountSlot(slotOf(owned, food))
                .uniqueNo(1L).type("출금").summary("테스트").amount(1_000L).balance(0L)
                .transactionAt(LocalDateTime.of(2025, 10, 1, 0, 0))
                .build()).getUuid();
    }
}
