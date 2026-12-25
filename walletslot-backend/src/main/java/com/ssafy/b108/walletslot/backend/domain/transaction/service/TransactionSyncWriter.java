package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.common.util.LocalDateTimeFormatter;
import com.ssafy.b108.walletslot.backend.domain.account.dto.AccountSyncTarget;
import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.account.repository.AccountRepository;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.PushEndpoint;
import com.ssafy.b108.walletslot.backend.domain.notification.repository.NotificationRepository;
import com.ssafy.b108.walletslot.backend.domain.notification.repository.PushEndpointRepository;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.MerchantSlotDecision;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.repository.AccountSlotRepository;
import com.ssafy.b108.walletslot.backend.domain.slot.repository.MerchantSlotDecisionRepository;
import com.ssafy.b108.walletslot.backend.domain.slot.repository.SlotRepository;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.ChatGPTRequestDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.SSAFYGetTransactionListResponseDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.domain.transaction.repository.TransactionRepository;
import com.ssafy.b108.walletslot.backend.domain.user.repository.UserRepository;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 거래 동기화의 DB 작업. 메서드 하나가 트랜잭션 하나이고 외부 호출을 하지 않는다.
 * 같은 클래스 안에서 부르면 {@code @Transactional}이 적용되지 않으므로 {@link TransactionSyncService}와 나눠 둔다.
 */
@Component
@RequiredArgsConstructor
public class TransactionSyncWriter {

    // Field
    private final AccountRepository accountRepository;
    private final AccountSlotRepository accountSlotRepository;
    private final SlotRepository slotRepository;
    private final MerchantSlotDecisionRepository merchantSlotDecisionRepository;
    private final NotificationRepository notificationRepository;
    private final PushEndpointRepository pushEndpointRepository;
    private final TransactionRepository transactionRepository;
    private final UserRepository userRepository;

    // Nested Class
    /** GPT에게 물어볼 가맹점들과, 고를 수 있는 이 계좌의 슬롯들 */
    public record RecommendationRequest(Set<String> merchantNames, List<ChatGPTRequestDto.AccountSlotDto> accountSlots) {
    }

    /** 커밋한 뒤에 보낼 푸시 한 건 */
    public record PendingPush(Long notificationId, String title, String body) {
        static PendingPush of(Notification notification) {
            return new PendingPush(notification.getId(), notification.getTitle(), notification.getBody());
        }
    }

    // Method
    /**
     * 트랜잭션 없이 조회하면 호출한 쪽의 NOT_SUPPORTED 범위가 끝날 때까지 커넥션이 반납되지 않는다. 그래서 짧은 트랜잭션으로 감싼다.
     */
    @Transactional(readOnly = true)
    public List<AccountSyncTarget> findSyncTargets() {
        return accountRepository.findAllSyncTargets();
    }

    /**
     * 출금 거래 중 우리 DB의 매핑으로 슬롯을 정할 수 없는 가맹점을 찾는다.
     */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public RecommendationRequest findMerchantsToRecommend(Long accountId, List<SSAFYGetTransactionListResponseDto.Transaction> newTransactions) {
        Account account = findAccount(accountId);

        Set<String> merchantNames = new LinkedHashSet<>();
        for (SSAFYGetTransactionListResponseDto.Transaction transaction : newTransactions) {
            String merchantName = transaction.getTransactionSummary();
            if (isPayment(transaction) && findMappedAccountSlot(account, merchantName).isEmpty()) {
                merchantNames.add(merchantName);
            }
        }
        if (merchantNames.isEmpty()) {
            return new RecommendationRequest(merchantNames, List.of());
        }

        List<ChatGPTRequestDto.AccountSlotDto> accountSlots = accountSlotRepository.findByAccount(account).stream()
                .filter(accountSlot -> accountSlot.getSlot().getId() != 0L) // 미분류 슬롯은 제외하기
                .map(accountSlot -> ChatGPTRequestDto.AccountSlotDto.builder()
                        .slotName(accountSlot.getSlot().getName())
                        .alias(accountSlot.getCustomName())
                        .build())
                .toList();
        return new RecommendationRequest(merchantNames, accountSlots);
    }

    /**
     * 한 계좌의 새 거래를 반영하고 보낼 푸시 목록을 돌려준다. 하나라도 실패하면 이 계좌의 변경은 모두 되돌린다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<PendingPush> apply(
            Long accountId,
            List<SSAFYGetTransactionListResponseDto.Transaction> newTransactions,
            Map<String, String> recommendedSlotNames,
            Long balance
    ) {
        Account account = accountRepository.findByIdForUpdate(accountId)
                .orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionSyncWriter - 001"));
        Slot uncategorizedSlot = slotRepository.findById(0L)
                .orElseThrow(() -> new AppException(ErrorCode.MISSING_UNCATEGORIZED_SLOT, "TransactionSyncWriter - 002"));
        AccountSlot uncategorizedAccountSlot = accountSlotRepository.findByAccountAndSlot(account, uncategorizedSlot)
                .orElseThrow(() -> new AppException(ErrorCode.MISSING_UNCATEGORIZED_SLOT, "TransactionSyncWriter - 003"));

        List<PendingPush> pushes = new ArrayList<>();
        for (SSAFYGetTransactionListResponseDto.Transaction transaction : newTransactions) {
            // 조회와 반영 사이에 이미 처리된 거래는 건너뛴다
            if (transaction.getTransactionUniqueNo() <= account.getLastSyncedTransactionUniqueNo()) {
                continue;
            }

            Optional<AccountSlot> mappedAccountSlot = isPayment(transaction)
                    ? findMappedAccountSlot(account, transaction.getTransactionSummary())
                    : Optional.empty();
            AccountSlot accountSlot = mappedAccountSlot.orElse(uncategorizedAccountSlot);
            accountSlot.increaseSpent(transaction.getTransactionBalance());

            if (mappedAccountSlot.isEmpty()) {
                pushes.add(PendingPush.of(saveUncategorizedNotification(account, accountSlot, transaction, recommendedSlotNames)));
            } else {
                Optional<Notification> budgetExceeded = checkBudget(account, accountSlot);
                pushes.add(PendingPush.of(saveSpentNotification(account, accountSlot, transaction)));
                budgetExceeded.map(PendingPush::of).ifPresent(pushes::add);
            }

            account.updateLastSyncedTransactionUniqueNo(transaction.getTransactionUniqueNo());
            saveTransaction(account, accountSlot, transaction);
        }

        account.updateLastSyncedAt(LocalDateTime.now());
        account.updateBalance(balance);
        return pushes;
    }

    @Transactional(readOnly = true)
    public Optional<String> findPushToken(Long userId) {
        return pushEndpointRepository.findByUser(userRepository.getReferenceById(userId)).map(PushEndpoint::getToken);
    }

    @Transactional
    public void recordDelivery(Long notificationId, boolean delivered) {
        notificationRepository.findById(notificationId)
                .ifPresent(notification -> notification.updateIsDelivered(delivered));
    }

    private Account findAccount(Long accountId) {
        return accountRepository.findById(accountId)
                .orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionSyncWriter - 001"));
    }

    private static boolean isDeposit(SSAFYGetTransactionListResponseDto.Transaction transaction) {
        String type = transaction.getTransactionTypeName();
        return type.equals("입금") || type.equals("입금(이체)");
    }

    private static boolean isOutgoingTransfer(SSAFYGetTransactionListResponseDto.Transaction transaction) {
        return transaction.getTransactionTypeName().equals("출금(이체)");
    }

    /** 입금과 이체를 뺀 나머지, 즉 가맹점 결제 */
    private static boolean isPayment(SSAFYGetTransactionListResponseDto.Transaction transaction) {
        return !isDeposit(transaction) && !isOutgoingTransfer(transaction);
    }

    /** 우리 DB에 매핑이 있고 그 슬롯이 이 계좌에 개설돼 있을 때만 값이 있다. */
    private Optional<AccountSlot> findMappedAccountSlot(Account account, String merchantName) {
        MerchantSlotDecision decision = merchantSlotDecisionRepository.findByMerchantName(merchantName);
        return decision == null
                ? Optional.empty()
                : accountSlotRepository.findByAccountAndSlot(account, decision.getSlot());
    }

    /** 추천받은 이름의 슬롯이 이 계좌에 개설돼 있을 때만 값이 있다. */
    private Optional<AccountSlot> findRecommendedAccountSlot(Account account, String recommendedSlotName) {
        Slot slot = slotRepository.findByName(recommendedSlotName);
        return slot == null ? Optional.empty() : accountSlotRepository.findByAccountAndSlot(account, slot);
    }

    private Optional<Notification> checkBudget(Account account, AccountSlot accountSlot) {
        long exceeded = accountSlot.getSpent() - accountSlot.getCurrentBudget();
        accountSlot.updateIsBudgetExceeded(exceeded > 0);
        if (exceeded <= 0) {
            return Optional.empty();
        }
        return Optional.of(saveNotification(account, Notification.Type.BUDGET,
                "[⚠️예산초과] " + accountSlot.getName() + "슬롯의 예산이 초과됐어요!",
                "(초과금액: " + exceeded + "원)"));
    }

    private Notification saveSpentNotification(Account account, AccountSlot accountSlot, SSAFYGetTransactionListResponseDto.Transaction transaction) {
        String slotName = accountSlot.getName();
        long remainingBudget = accountSlot.getCurrentBudget() - accountSlot.getSpent();

        return saveNotification(account, Notification.Type.SLOT,
                "[💸지출알림] " + transaction.getTransactionSummary() + "에서 결제한 " + transaction.getTransactionBalance() + "원을 " + slotName + " 슬롯에서 차감했어요!🚀",
                remainingBudget < 0
                        ? "(⚠️" + slotName + " 슬롯 초과금액: " + (-remainingBudget) + "원)"
                        : "(" + slotName + " 슬롯 현재잔액: " + remainingBudget + "원)");
    }

    private Notification saveUncategorizedNotification(
            Account account,
            AccountSlot uncategorizedAccountSlot,
            SSAFYGetTransactionListResponseDto.Transaction transaction,
            Map<String, String> recommendedSlotNames
    ) {
        String summary = transaction.getTransactionSummary();
        Long amount = transaction.getTransactionBalance();

        String title;
        if (isDeposit(transaction)) {
            title = "[✉️입금알림] " + summary + "님이 입금하신 " + amount + "원을 미분류 금액으로 증액했어요!";
        } else if (isOutgoingTransfer(transaction)) {
            title = "[🚀미분류 지출발생] " + summary + "님에게 입금한 " + amount + "원을 슬롯에 분배해주세요!";
        } else {
            title = findRecommendedAccountSlot(account, recommendedSlotNames.get(summary))
                    .map(recommended -> "[🤖AI추천] " + summary + "에서 결제한 " + amount + "원을 " + recommended.getName() + " 슬롯에서 차감할까요?")
                    .orElse("[🚀미분류 지출발생] " + summary + "에서 결제한 " + amount + "원을 슬롯에 분배해주세요!");
        }

        return saveNotification(account, Notification.Type.UNCATEGORIZED, title,
                "(미분류 누적금액: " + uncategorizedAccountSlot.getSpent() + "원)");
    }

    private Notification saveNotification(Account account, Notification.Type type, String title, String body) {
        return notificationRepository.save(Notification.builder()
                .user(account.getUser())
                .title(title)
                .body(body)
                .type(type)
                .build());
    }

    private void saveTransaction(Account account, AccountSlot accountSlot, SSAFYGetTransactionListResponseDto.Transaction transaction) {
        transactionRepository.save(Transaction.builder()
                .account(account)
                .accountSlot(accountSlot)
                .uniqueNo(transaction.getTransactionUniqueNo())
                .type(transaction.getTransactionTypeName())
                .opponentAccountNo(transaction.getTransactionAccountNo())
                .summary(transaction.getTransactionSummary())
                .amount(transaction.getTransactionBalance())
                .balance(transaction.getTransactionAfterBalance())
                .transactionAt(LocalDateTimeFormatter.StringToLocalDateTime(transaction.getTransactionDate(), transaction.getTransactionTime()))
                .build());
    }
}
