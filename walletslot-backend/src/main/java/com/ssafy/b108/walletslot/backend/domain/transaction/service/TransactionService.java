package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.common.dto.Header;
import com.ssafy.b108.walletslot.backend.common.util.AESUtil;
import com.ssafy.b108.walletslot.backend.common.util.LocalDateTimeFormatter;
import com.ssafy.b108.walletslot.backend.common.util.RandomNumberGenerator;
import com.ssafy.b108.walletslot.backend.domain.account.dto.external.SSAFYGetAccountHolderNameResponseDto;
import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.account.repository.AccountRepository;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.notification.repository.NotificationRepository;
import com.ssafy.b108.walletslot.backend.domain.notification.repository.PushEndpointRepository;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.ChatGPTRequestDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.ChatGPTResponseDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.SSAFYGetTransactionListResponseDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.repository.AccountSlotRepository;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.*;
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.domain.transaction.repository.TransactionRepository;
import com.ssafy.b108.walletslot.backend.domain.user.entity.Email;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import com.ssafy.b108.walletslot.backend.domain.user.repository.EmailRepository;
import com.ssafy.b108.walletslot.backend.domain.user.repository.UserRepository;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import com.ssafy.b108.walletslot.backend.infrastructure.fcm.service.FcmService;
import org.springframework.cglib.core.Local;
import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import javax.crypto.SecretKey;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Transactional
public class TransactionService {

    // Field
    private final TransactionRepository transactionRepository;
    private final AccountRepository accountRepository;
    private final AccountSlotRepository accountSlotRepository;
    private final UserRepository userRepository;
    private final NotificationRepository notificationRepository;
    private final PushEndpointRepository pushEndpointRepository;
    private final EmailRepository emailRepository;
    private final FcmService fcmService;
    private final TransactionSyncService transactionSyncService;
    private final RestTemplate restTemplate;

    @Qualifier("ssafyGmsWebClient") private final WebClient ssafyGmsWebClient;
    @Qualifier("fcmWebClient") private final WebClient fcmWebClient;

    @Value("${api.ssafy.finance.apiKey}")
    private String ssafyFinanceApiKey;

    private final SecretKey encryptionKey;

    private final int pageSize = 20;

    // Method
    /**
     * 6-1-1 계좌 거래내역 전체조회
     */
    public GetAccountTransactionListResponseDto getAccountTransactions(Long userId, String accountUuid, LocalDateTime cursor) {

        // userId != account userId 이면 403
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 001"));
        if(userId != account.getUser().getId()) {
            throw new AppException(ErrorCode.FORBIDDEN, "TransactionService - 002");
        }

        // dto > data > transactions
        List<Transaction> transactions = transactionRepository.findByAccountUuid(accountUuid, cursor, pageSize);

        // hasNext 계산
        boolean hasNext = (transactions.size() == pageSize);
        LocalDateTime nextCursor = hasNext
                ? transactions.get(transactions.size() - 1).getTransactionAt() // NativeQuery에서 < 으로 비교할 거라서 맨 마지막 값으로 줘도 됨
                : null;

        List<GetAccountTransactionListResponseDto.TransactionDto> transactionDtoList = new ArrayList<>();
        for(Transaction transaction : transactions) {

            GetAccountTransactionListResponseDto.TransactionDto transactionDto = GetAccountTransactionListResponseDto.TransactionDto.builder()
                    .transactionId(transaction.getUuid())
                    .type(transaction.getType())
                    .opponentAccountNo(transaction.getOpponentAccountNo())
                    .summary(transaction.getSummary())
                    .amount(transaction.getAmount())
                    .balance(transaction.getBalance())
                    .transactionAt(transaction.getTransactionAt())
                    .build();

            transactionDtoList.add(transactionDto);
        }

        // dto
        GetAccountTransactionListResponseDto getAccountTransactionListResponseDto = GetAccountTransactionListResponseDto.builder()
                .success(true)
                .message("[TransactionService - 003] 계좌 거래내역 전체조회 성공")
                .data(GetAccountTransactionListResponseDto.Data.builder().transactions(transactionDtoList).hasNext(hasNext).nextCursor(nextCursor).build())
                .build();

        // 응답
        return getAccountTransactionListResponseDto;
    }

    /**
     * 6-1-2 계좌 거래내역이 3개월 이상 있는지 조회
     */
    public CheckAccountTransactionHistoryResponseDto checkAccountTransactionHistory(Long userId, String accountUuid) {

        // User 조회
        User user = userRepository.findById(userId).orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND, "TransactionService - 001"));

        // userId != account userId 이면 403 응답
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 004"));
        if(userId != account.getUser().getId()) {
            throw new AppException(ErrorCode.FORBIDDEN, "TransactionService - 005");
        }

        // SSAFY 금융 API >>>>> 2.4.6 예금주 조회
        // 요청보낼 url
        String url = "https://finopenapi.ssafy.io/ssafy/api/v1/edu/demandDeposit/inquireDemandDepositAccountHolderName";

        // body 만들기
        Map<String, String> formattedDateTime = LocalDateTimeFormatter.formatter();
        Header header = Header.builder()
                .apiName("inquireDemandDepositAccountHolderName")
                .transmissionDate(formattedDateTime.get("date"))
                .transmissionTime(formattedDateTime.get("time"))
                .apiServiceCode("inquireDemandDepositAccountHolderName")
                .institutionTransactionUniqueNo(formattedDateTime.get("date") + formattedDateTime.get("time") + RandomNumberGenerator.generateRandomNumber())
                .apiKey(ssafyFinanceApiKey)
                .userKey(user.getUserKey())
                .build();

        Map<String, Object> body = new HashMap<>();
        body.put("Header", header);
        try {
            body.put("accountNo", AESUtil.decrypt(account.getEncryptedAccountNo(), encryptionKey));
        } catch(Exception e) {
            e.printStackTrace();
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "TransactionService - 000");
        }

        // 요청보낼 http entity 만들기
        HttpEntity<Map<String, Object>> httpEntity = new HttpEntity<>(body);

        // 요청 보내기
        ResponseEntity<SSAFYGetAccountHolderNameResponseDto> httpResponse = restTemplate.exchange(
                url,
                HttpMethod.POST,
                httpEntity,
                SSAFYGetAccountHolderNameResponseDto.class
        );

        // 사용자 이름과 예금주 명이 불일치하면 403 응답
        Email email = emailRepository.findByUser(user).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "AccountService - 000"));
        String emailStr = email.getEmail();
        int atIndex = emailStr.indexOf("@");
        String userName = emailStr.substring(0, atIndex);

        if(!userName.equals(httpResponse.getBody().getREC().getUserName())) {
            throw new AppException(ErrorCode.ACCOUNT_HOLDER_NAME_MISMATCH, "AccountService - 000");
        }

        // SSAFY 금융 API >>>>> 2.4.12 계좌 거래 내역 조회
        // 요청보낼 url
        String url2 = "https://finopenapi.ssafy.io/ssafy/api/v1/edu/demandDeposit/inquireTransactionHistoryList";

        // Header 만들기
        Map<String, String> formattedDateTime2 = LocalDateTimeFormatter.formatter();
        Header header2 = Header.builder()
                .apiName("inquireTransactionHistoryList")
                .transmissionDate(formattedDateTime.get("date"))
                .transmissionTime(formattedDateTime.get("time"))
                .apiServiceCode("inquireTransactionHistoryList")
                .institutionTransactionUniqueNo(formattedDateTime2.get("date") + formattedDateTime2.get("time") + RandomNumberGenerator.generateRandomNumber())
                .apiKey(ssafyFinanceApiKey)
                .userKey(user.getUserKey())
                .build();

        // body 만들기
        Map<String, Object> body2 = new HashMap<>();
        body2.put("Header", header2);
        try {
            body2.put("accountNo", AESUtil.decrypt(account.getEncryptedAccountNo(), encryptionKey));
        } catch(Exception e) {
            e.printStackTrace();
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "TransactionService - 000");
        }
        body2.put("startDate", "19700101");

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMdd");
        body2.put("endDate", LocalDate.now().format(formatter));
        body2.put("transactionType", "A");
        body2.put("orderByType", "ASC");

        // 요청보낼 http entity 만들기
        HttpEntity<Map<String, Object>> httpEntity2 = new HttpEntity<>(body2);

        // 요청 보내기
        ResponseEntity<SSAFYGetTransactionListResponseDto> httpResponse2 = restTemplate.exchange(
                url2,
                HttpMethod.POST,
                httpEntity2,
                SSAFYGetTransactionListResponseDto.class
        );

        List<SSAFYGetTransactionListResponseDto.Transaction> transactions = httpResponse2.getBody().getREC().getList();

        if(transactions.size() == 0) {
            // dto
            CheckAccountTransactionHistoryResponseDto checkAccountTransactionHistoryResponseDto = CheckAccountTransactionHistoryResponseDto.builder()
                    .success(true)
                    .message("[TransactionService - 000] 계좌 거래내역이 3개월 이상 있는지 조회 성공")
                    .data(CheckAccountTransactionHistoryResponseDto.Data.builder().hasThreeMonthsHistory(false).build())
                    .build();

            return checkAccountTransactionHistoryResponseDto;
        }

        LocalDate startDate = LocalDateTimeFormatter.stringToLocalDate(transactions.get(0).getTransactionDate());
        LocalDate endDate = LocalDateTimeFormatter.stringToLocalDate(transactions.get(transactions.size()-1).getTransactionDate());
        long monthsBetween = ChronoUnit.MONTHS.between(startDate, endDate);

        // dto > data
        CheckAccountTransactionHistoryResponseDto.Data data = null;
        if(monthsBetween >= 3) {
            data = CheckAccountTransactionHistoryResponseDto.Data.builder().hasThreeMonthsHistory(true).build();
        } else {
            data = CheckAccountTransactionHistoryResponseDto.Data.builder().hasThreeMonthsHistory(false).build();
        }

        // dto
        CheckAccountTransactionHistoryResponseDto checkAccountTransactionHistoryResponseDto = CheckAccountTransactionHistoryResponseDto.builder()
                .success(true)
                .message("[TransactionService - 000] 계좌 거래내역이 3개월 이상 있는지 조회 성공")
                .data(data)
                .build();

        return checkAccountTransactionHistoryResponseDto;
    }

    /**
     * 6-1-2 슬롯 거래내역 전체조회
     */
    public GetAccountSlotTransactionListResponseDto getAccountSlotTransactions(Long userId, String accountUuid, String accountSlotUuid, LocalDateTime cursor) {

        // userId != account userId 이면 403 응답
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 004"));
        if(userId != account.getUser().getId()) {
            throw new AppException(ErrorCode.FORBIDDEN, "TransactionService - 005");
        }

        // account != account slot의 account 이면 400 응답
        AccountSlot accountSlot = accountSlotRepository.findByUuid(accountSlotUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 006"));
        if(!account.getUuid().equals(accountSlot.getAccount().getUuid())) {
            throw new AppException(ErrorCode.BAD_REQUEST, "TransactionService - 007");
        }

        // dto > data > transactions
        List<Transaction> transactions =  transactionRepository.findByAccountSlotUuid(accountSlotUuid, cursor, pageSize);

        // hasNext 계산
        boolean hasNext = (transactions.size() == pageSize);
        LocalDateTime nextCursor = hasNext
                ? transactions.get(transactions.size() - 1).getTransactionAt()
                : null;

        List<GetAccountSlotTransactionListResponseDto.TransactionDto> transactionDtoList = new ArrayList<>();
        for(Transaction transaction : transactions) {

            GetAccountSlotTransactionListResponseDto.TransactionDto transactionDto = GetAccountSlotTransactionListResponseDto.TransactionDto.builder()
                    .transactionId(transaction.getUuid())
                    .type(transaction.getType())
                    .opponentAccountNo(transaction.getOpponentAccountNo())
                    .summary(transaction.getSummary())
                    .amount(transaction.getAmount())
                    .balance(transaction.getBalance())
                    .transactionAt(transaction.getTransactionAt())
                    .build();

            transactionDtoList.add(transactionDto);
        }

        // dto
        GetAccountSlotTransactionListResponseDto getAccountSlotTransactionListResponseDto = GetAccountSlotTransactionListResponseDto.builder()
                .success(true)
                .message("[TransactionService - 008] 슬롯 거래내역 전체조회 성공")
                .data(GetAccountSlotTransactionListResponseDto.Data.builder().transactions(transactionDtoList).hasNext(hasNext).nextCursor(nextCursor).build())
                .build();

        // 응답
        return getAccountSlotTransactionListResponseDto;
    }

    /**
     * 6-1-3 기준일 이후 슬롯 거래내역 조회
     */
    public GetAccountSlotTransactionDailySpendingResponseDto getAccountSlotTransactionDailySpending(Long userId, String accountUuid, String accountSlotUuid) {

        // userId != account userId 이면 403 응답
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 004"));
        if(userId != account.getUser().getId()) {
            throw new AppException(ErrorCode.FORBIDDEN, "TransactionService - 005");
        }

        // account != account slot의 account 이면 400 응답
        AccountSlot accountSlot = accountSlotRepository.findByUuid(accountSlotUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 006"));
        if(!account.getUuid().equals(accountSlot.getAccount().getUuid())) {
            throw new AppException(ErrorCode.BAD_REQUEST, "TransactionService - 007");
        }

        // User 조회
        User user = userRepository.findById(userId).orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND, "TransactionService - 008"));

        // user.getBaseDay() 해서 기준일이 현재 날짜의 이전이면서 같은 달에 있으면 그때부터 지금까지의 거래내역을 조회하고, 현재날짜의 이전이면서 같은달에는 없으면 지난달 그 일자로부터 지금까지의 거래내역을 조회하기
        Short baseDay = user.getBaseDay();
        if(baseDay == null) {
            throw new AppException(ErrorCode.MISSING_BASE_DAY, "TransactionService - 000");
        }

        LocalDate today = LocalDate.now();
        LocalDateTime startDate = null;

        if (baseDay <= today.getDayOfMonth()) { // 기준일이 이번달에 있다면
            startDate = today.withDayOfMonth(baseDay).atStartOfDay(); // 이번달의 기준일을 시작날짜로 하기
        } else { // 기준일이 이번달에 없다면 지난달의 기준일을 시작날짜로 하기
            startDate = today.withDayOfMonth(baseDay).minusMonths(1).atStartOfDay();
        }

        // startDate 이후의 slot 거래내역 전체조회하기 (오름차순)
        List<Transaction> all = transactionRepository.findByAccountSlotUuidForGraph(accountSlotUuid, startDate);

        // 지출만 남기기: "입금", "입금(이체)" 는 제외
        List<Transaction> spending = new ArrayList<>();
        for (Transaction t : all) {
            String name = t.getType(); // 저장 시 transactionTypeName 넣었던 필드
            boolean isDeposit = "입금".equals(name) || "입금(이체)".equals(name);
            if (!isDeposit) {
                spending.add(t);
            }
        }

        // dto > data > transactions
        List<GetAccountSlotTransactionDailySpendingResponseDto.TransactionDto> transactionDtos = new ArrayList<>();
        for (Transaction t : spending) {
            transactionDtos.add(
                    GetAccountSlotTransactionDailySpendingResponseDto.TransactionDto.builder()
                            .date(t.getTransactionAt().toLocalDate())
                            .spent(t.getAmount())
                            .build()
            );
        }

        return GetAccountSlotTransactionDailySpendingResponseDto.builder()
                .success(true)
                .message("[TransactionService - 000] 기준일 이후 슬롯 '지출' 거래내역 조회 성공")
                .data(GetAccountSlotTransactionDailySpendingResponseDto.Data.builder()
                        .startDate(startDate.toLocalDate())
                        .transactions(transactionDtos)
                        .build())
                .build();
    }

    /**
     * 6-1-3 거래내역을 상세조회
     */
    public GetAccountSlotTransactionDetailResponseDto getAccountSlotTransactionDetail(Long userId, String accountUuid, String accountSlotUuid, String transactionUuid) {

        // userId != account userId 이면 403 응답
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 004"));
        if(userId != account.getUser().getId()) {
            throw new AppException(ErrorCode.FORBIDDEN, "TransactionService - 005");
        }

        // account != account slot의 account 이면 400 응답
        AccountSlot accountSlot = accountSlotRepository.findByUuid(accountSlotUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 006"));
        if(!account.getUuid().equals(accountSlot.getAccount().getUuid())) {
            throw new AppException(ErrorCode.BAD_REQUEST, "TransactionService - 007");
        }

        // Transaction 객체 조회
        Transaction transaction = transactionRepository.findByUuid(transactionUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 008"));

        // dto > slot
        GetAccountSlotTransactionDetailResponseDto.SlotDto slotDto = GetAccountSlotTransactionDetailResponseDto.SlotDto.builder()
                .accountSlotId(accountSlotUuid)
                .name(accountSlot.getName())
                .build();

        // dto > transaction
        GetAccountSlotTransactionDetailResponseDto.TransactionDto transactionDto = GetAccountSlotTransactionDetailResponseDto.TransactionDto.builder()
                .transactionId(transaction.getUuid())
                .type(transaction.getType())
                .opponentAccountNo(transaction.getOpponentAccountNo())
                .summary(transaction.getSummary())
                .amount(transaction.getAmount())
                .balance(transaction.getBalance())
                .transactionAt(transaction.getTransactionAt())
                .build();

        // dto
        GetAccountSlotTransactionDetailResponseDto getAccountSlotTransactionDetailResponseDto = GetAccountSlotTransactionDetailResponseDto.builder()
                .success(true)
                .message("[TransactionService - 000] 거래내역 상세조회 성공")
                .data(GetAccountSlotTransactionDetailResponseDto.Data.builder().slot(slotDto).transaction(transactionDto).build())
                .build();

        return getAccountSlotTransactionDetailResponseDto;
    }

    /**
     * 6-1-4 거래내역을 다른 슬롯으로 이동
     */
    public ModifyTransactionResponseDto modifyTransaction(Long userId, String accountUuid, String transactionUuid, String accountSlotUuid) {

        // User 조회
        User user = userRepository.findById(userId).orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND, "TransactionService - 001"));

        // userId != account userId 이면 403 응답
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 009"));
        if(userId != account.getUser().getId()) {
            throw new AppException(ErrorCode.FORBIDDEN, "TransactionService - 010");
        }

        // accountSlot이 이 account의 슬롯이 아니면 400 응답
        AccountSlot newAccountSlot = accountSlotRepository.findByUuid(accountSlotUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 011"));
        if(!account.getUuid().equals(newAccountSlot.getAccount().getUuid())) {
            throw new AppException(ErrorCode.BAD_REQUEST, "TransactionService - 012");
        }

        // transaction 조회
        Transaction transaction = transactionRepository.findByUuid(transactionUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 013"));

        // transaction의 account slot을 새로운 account slot 객체로 바꿔주기
        AccountSlot oldAccountSlot = transaction.getAccountSlot();
        transaction.changeAccountSlot(newAccountSlot);

        oldAccountSlot.decreaseSpent(transaction.getAmount()); // 기존 account slot의 지출금액 minus
        newAccountSlot.increaseSpent(transaction.getAmount()); // 새로운 account slot 지출금액 add

        // isBudgetExceeded 여부 다시 조사
        if(oldAccountSlot.getSpent() > oldAccountSlot.getCurrentBudget()) {
            if(oldAccountSlot.isBudgetExceeded() == true) {
                // 원래도 true였으면 그냥 가만히 있으면 됨
            } else { // 그게 아니라 원래는 false 였다면 true로 바꿔주고, 푸시알림 보내야 함
                oldAccountSlot.updateIsBudgetExceeded(true);

                String title = "[⚠️예산초과] " + oldAccountSlot.getName() + "슬롯의 예산이 초과됐어요!";
                String body = "(초과금액: " + (oldAccountSlot.getSpent() - oldAccountSlot.getCurrentBudget()) + "원)";

                Notification notification = Notification.builder()
                        .user(user)
                        .title(title)
                        .body(body)
                        .type(Notification.Type.BUDGET)
                        .build();

                // Notification 객체 저장
                notificationRepository.save(notification);

                // 위에서 만든 notification 푸시알림 보내기
                String targetFcmToken = pushEndpointRepository.findByUser(user).orElseThrow(() -> new AppException(ErrorCode.MISSING_PUSH_ENDPOINT, "TransactionService - 000")).getToken();
                fcmService.sendMessage(targetFcmToken, notification.getTitle(), notification.getBody())
                        .subscribe(
                                response -> {
                                    System.out.println("✅ [TransactionService - 000] 예산초과 알림 전송 성공 " + response);
                                    notification.updateIsDelivered(true);
                                },
                                error -> {
                                    System.err.println("❌ [TransactionService - 000] 예산초과 알림 전송 실패 : " + error.getMessage());
                                    notification.updateIsDelivered(false);
                                }
                        );
            }
        } else {
            oldAccountSlot.updateIsBudgetExceeded(false);
        }

        // isBudgetExceeded 여부 다시 조사
        if(newAccountSlot.getSpent() > newAccountSlot.getCurrentBudget()) {
            if(newAccountSlot.isBudgetExceeded() == true) {
                // 원래도 true였으면 그냥 가만히 있으면 됨
            } else { // 그게 아니라 원래는 false 였다면 true로 바꿔주고, 푸시알림 보내야 함
                newAccountSlot.updateIsBudgetExceeded(true);

                String title = "[⚠️예산초과] " + newAccountSlot.getName() + "슬롯의 예산이 초과됐어요!";
                String body = "(초과금액: " + (newAccountSlot.getSpent() - newAccountSlot.getCurrentBudget()) + "원)";

                Notification notification = Notification.builder()
                        .user(user)
                        .title(title)
                        .body(body)
                        .type(Notification.Type.BUDGET)
                        .build();

                // Notification 객체 저장
                notificationRepository.save(notification);

                // 위에서 만든 notification 푸시알림 보내기
                String targetFcmToken = pushEndpointRepository.findByUser(user).orElseThrow(() -> new AppException(ErrorCode.MISSING_PUSH_ENDPOINT, "TransactionService - 000")).getToken();
                fcmService.sendMessage(targetFcmToken, notification.getTitle(), notification.getBody())
                        .subscribe(
                                response -> {
                                    System.out.println("✅ [TransactionService - 000] 예산초과 알림 전송 성공 " + response);
                                    notification.updateIsDelivered(true);
                                },
                                error -> {
                                    System.err.println("❌ [TransactionService - 000] 예산초과 알림 전송 실패 : " + error.getMessage());
                                    notification.updateIsDelivered(false);
                                }
                        );
            }
        } else {
            newAccountSlot.updateIsBudgetExceeded(false);
        }

        // oldAccountSlot 초과된 금액 계산 (초과하지 않았으면 0으로 세팅)
        Long oldAccountSlotExceededBudget = oldAccountSlot.getSpent() - oldAccountSlot.getCurrentBudget();
        if(oldAccountSlotExceededBudget < 0) {
            oldAccountSlotExceededBudget = 0L;
        }

        // oldAccountSlot 남은 금액 계산 (남지 않았으면 0으로 세팅)
        Long oldAccountSlotRemainingBudget = oldAccountSlot.getCurrentBudget() - oldAccountSlot.getSpent();
        if(oldAccountSlotRemainingBudget < 0) {
            oldAccountSlotRemainingBudget = 0L;
        }

        // dto > data > originalTransaction > slot
        ModifyTransactionResponseDto.SlotDto originalAccountSlotDto = ModifyTransactionResponseDto.SlotDto.builder()
                .accountSlotId(oldAccountSlot.getUuid())
                .name(oldAccountSlot.getSlot().getName())
                .isSaving(oldAccountSlot.getSlot().isSaving())
                .isCustom(oldAccountSlot.isCustom())
                .customName(oldAccountSlot.getCustomName())
                .currentBudget(oldAccountSlot.getCurrentBudget())
                .spent(oldAccountSlot.getSpent())
                .remainingBudget(oldAccountSlotRemainingBudget)
                .isBudgetExceeded(oldAccountSlot.isBudgetExceeded())
                .exceededBudget(oldAccountSlotExceededBudget)
                .build();

        // newAccountSlot 초과된 금액 계산 (초과하지 않았으면 0으로 세팅)
        Long newAccountSlotExceededBudget = newAccountSlot.getSpent() - newAccountSlot.getCurrentBudget();
        if(newAccountSlotExceededBudget < 0) {
            newAccountSlotExceededBudget = 0L;
        }

        // newAccountSlot 남은 금액 계산 (남지 않았으면 0으로 세팅)
        Long newAccountSlotRemainingBudget = newAccountSlot.getCurrentBudget() - newAccountSlot.getSpent();
        if(newAccountSlotRemainingBudget < 0) {
            newAccountSlotRemainingBudget = 0L;
        }

        // dto > data > reassignedTransaction > slot
        ModifyTransactionResponseDto.SlotDto reassignedAccountSlotDto = ModifyTransactionResponseDto.SlotDto.builder()
                .accountSlotId(newAccountSlot.getUuid())
                .name(newAccountSlot.getSlot().getName())
                .isSaving(newAccountSlot.getSlot().isSaving())
                .isCustom(newAccountSlot.isCustom())
                .customName(newAccountSlot.getCustomName())
                .currentBudget(newAccountSlot.getCurrentBudget())
                .spent(newAccountSlot.getSpent())
                .remainingBudget(newAccountSlotRemainingBudget)
                .isBudgetExceeded(newAccountSlot.isBudgetExceeded())
                .exceededBudget(newAccountSlotExceededBudget)
                .build();

        // dto > data > originalTransaction, reassignedTransaction > transaction
        ModifyTransactionResponseDto.TransactionDto transactionDto = ModifyTransactionResponseDto.TransactionDto.builder()
                .transactionId(transaction.getUuid())
                .type(transaction.getType())
                .opponentAccountNo(transaction.getOpponentAccountNo())
                .summary(transaction.getSummary())
                .amount(transaction.getAmount())
                .balance(transaction.getBalance())
                .transactionAt(transaction.getTransactionAt())
                .build();

        // dto > data
        ModifyTransactionResponseDto.Data data = ModifyTransactionResponseDto.Data.builder()
                .transaction(transactionDto)
                .originalSlot(originalAccountSlotDto)
                .reassignedSlot(reassignedAccountSlotDto)
                .build();

        // dto
        ModifyTransactionResponseDto modifyTransactionResponseDto = ModifyTransactionResponseDto.builder()
                .success(true)
                .message("[TransactionService - 014] 거래내역 슬롯 재배치 성공")
                .data(data)
                .build();

        // 응답
        return modifyTransactionResponseDto;
    }

    /**
     * 6-2-1 거래내역 나누기
     */
    public AddSplitTransactionsResponseDto addSplitTransactions(Long userId, String accountUuid, String transactionUuid, List<AddSplitTransactionsRequestDto.SplitTransactionDto> splitTransactions) {

        // User 조회
        User user = userRepository.findById(userId).orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND, "TransactionService - 000"));

        // userId != account userId 이면 403 응답
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 015"));
        if(userId != account.getUser().getId()) {
            throw new AppException(ErrorCode.FORBIDDEN, "TransactionService - 016");
        }

        // transaction 조회
        Transaction originalTransaction = transactionRepository.findByUuid(transactionUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 017"));

        // originalTransaction이 속해있던 account slot의 지출금액 회복시키기
        // account slot 조회 후 지출금액 등 값 조정
        AccountSlot originalTransactionAccountSlot = originalTransaction.getAccountSlot();
        originalTransactionAccountSlot.decreaseSpent(originalTransaction.getAmount()); // 지출금액 다시 줄여놓기
        // isBudgetExceeded 다시 검사
        if(originalTransactionAccountSlot.getSpent() > originalTransactionAccountSlot.getCurrentBudget()) {
            if(originalTransactionAccountSlot.isBudgetExceeded() == true) {
                // 원래도 true였으면 그냥 가만히 있으면 됨
            } else { // 그게 아니라 원래는 false 였다면 true로 바꿔주고, 푸시알림 보내야 함
                originalTransactionAccountSlot.updateIsBudgetExceeded(true);

                String title = "[⚠️예산초과] " + originalTransactionAccountSlot.getName() + "슬롯의 예산이 초과됐어요!";
                String body = "(초과금액: " + (originalTransactionAccountSlot.getSpent() - originalTransactionAccountSlot.getCurrentBudget()) + "원)";

                Notification notification = Notification.builder()
                        .user(user)
                        .title(title)
                        .body(body)
                        .type(Notification.Type.BUDGET)
                        .build();

                // Notification 객체 저장
                notificationRepository.save(notification);

                // 위에서 만든 notification 푸시알림 보내기
                String targetFcmToken = pushEndpointRepository.findByUser(user).orElseThrow(() -> new AppException(ErrorCode.MISSING_PUSH_ENDPOINT, "TransactionService - 000")).getToken();
                fcmService.sendMessage(targetFcmToken, notification.getTitle(), notification.getBody())
                        .subscribe(
                                response -> {
                                    System.out.println("✅ [TransactionService - 000] 예산초과 알림 전송 성공: " + response);
                                    notification.updateIsDelivered(true);
                                },
                                error -> {
                                    System.err.println("❌ [TransactionService - 000] 예산초과 알림 전송 실패: " + error.getMessage());
                                    notification.updateIsDelivered(false);
                                }
                        );
            }
        } else {
            originalTransactionAccountSlot.updateIsBudgetExceeded(false);
        }

        // splitTransactions 돌면서 각각 Transaction 객체 만들어서 save.
        // 나머지 필드들은 origin 트랜잭션에서 가져오면 됨
        Long splitAmountSum = 0L;    // 나눈 금액들의 여태까지의 누적합을 저장할 변수
        List<AddSplitTransactionsResponseDto.SplitTransactionDto> splitTransactionDtos = new ArrayList<>();
        for(int i=0; i<splitTransactions.size(); i++) {

            // 이번 차례 SplitTransactionDto의 금액을 누적합해놓기
            AddSplitTransactionsRequestDto.SplitTransactionDto splitTransactionDto = splitTransactions.get(i);
            splitAmountSum += splitTransactionDto.getAmount();

            // AccountSlot 조회
            AccountSlot splitAccountSlot = accountSlotRepository.findByUuid(splitTransactionDto.getAccountSlotId()).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 018"));
            Slot slot = splitAccountSlot.getSlot();  // 나눌 슬롯 정보도 줘야하니깐 Slot 객체 얻어놓기

            // Transaction 객체 만들기
            Transaction splitTransaction = Transaction.builder()
                    .account(originalTransaction.getAccount())
                    .accountSlot(splitAccountSlot)
                    .uniqueNo(originalTransaction.getUniqueNo())
                    .type(originalTransaction.getType())
                    .opponentAccountNo(originalTransaction.getOpponentAccountNo())
                    .summary(originalTransaction.getSummary())
                    .amount(splitTransactionDto.getAmount())
                    .balance(originalTransaction.getBalance()+(originalTransaction.getAmount()-splitAmountSum))
                    .transactionAt(originalTransaction.getTransactionAt())
                    .build();

            // 저장
            transactionRepository.save(splitTransaction);

            // splitAccountSlot 지출금액 늘리기
            splitAccountSlot.increaseSpent(splitTransactionDto.getAmount());

            // splitAccountSlot isBudgetExceeded 다시 검사
            if(splitAccountSlot.getSpent() > splitAccountSlot.getCurrentBudget()) {
                if(splitAccountSlot.isBudgetExceeded() == true) {
                    // 원래도 true였으면 그냥 가만히 있으면 됨
                } else { // 그게 아니라 원래는 false 였다면 true로 바꿔주고, 푸시알림 보내야 함
                    splitAccountSlot.updateIsBudgetExceeded(true);

                    String title = "[⚠️예산초과] " + splitAccountSlot.getName() + "슬롯의 예산이 초과됐어요!";
                    String body = "(초과금액: " + (splitAccountSlot.getSpent() - splitAccountSlot.getCurrentBudget()) + "원)";

                    Notification notification = Notification.builder()
                            .user(user)
                            .title(title)
                            .body(body)
                            .type(Notification.Type.BUDGET)
                            .build();

                    // Notification 객체 저장
                    notificationRepository.save(notification);

                    // 위에서 만든 notification 푸시알림 보내기
                    String targetFcmToken = pushEndpointRepository.findByUser(user).orElseThrow(() -> new AppException(ErrorCode.MISSING_PUSH_ENDPOINT, "TransactionService - 000")).getToken();
                    fcmService.sendMessage(targetFcmToken, notification.getTitle(), notification.getBody())
                            .subscribe(
                                    response -> {
                                        System.out.println("✅ [TransactionService - 000] 예산초과 알림 전송 성공: " + response);
                                        notification.updateIsDelivered(true);
                                    },
                                    error -> {
                                        System.err.println("❌ [TransactionService - 000] 예산초과 알림 전송 실패: " + error.getMessage());
                                        notification.updateIsDelivered(false);
                                    }
                            );
                }
            } else {
                splitAccountSlot.updateIsBudgetExceeded(false);
            }

            // dto > data > splitTransactions > slot
            // 예산초과 상태 아닐 때를 대비하여, exceededBudget값만 미리 계산
            Long splitAccountSlotExceededBudget = splitAccountSlot.getSpent() - splitAccountSlot.getCurrentBudget();
            if(splitAccountSlotExceededBudget < 0) {
                splitAccountSlotExceededBudget = 0L;
            }

            // originalAccountSlot에 남은 금액 계산 (남지 않았으면 0으로 세팅)
            Long splitAccountSlotRemainingBudget = splitAccountSlot.getCurrentBudget() - splitAccountSlot.getSpent();
            if(splitAccountSlotRemainingBudget < 0) {
                splitAccountSlotRemainingBudget = 0L;
            }

            // dto > data > splitTransactions > slot
            AddSplitTransactionsResponseDto.SlotDto slotDto = AddSplitTransactionsResponseDto.SlotDto.builder()
                    .accountSlotId(splitTransactionDto.getAccountSlotId())
                    .name(slot.getName()) // 원본 슬롯이름. (AccountSlot 엔티티에 getName() 메서드 만들기 전에 작성한 비즈니스 로직이라ㅠ)
                    .isSaving(slot.isSaving())
                    .isCustom(splitAccountSlot.isCustom())
                    .customName(splitAccountSlot.getCustomName())
                    .currentBudget(splitAccountSlot.getCurrentBudget())
                    .spent(splitAccountSlot.getSpent())
                    .remainingBudget(splitAccountSlotRemainingBudget)
                    .isBudgetExceeded(splitAccountSlot.isBudgetExceeded())
                    .exceededBudget(splitAccountSlotExceededBudget)
                    .build();

            // dto > data > splitTransactions > transaction
            AddSplitTransactionsResponseDto.TransactionDto transactionDto2 = AddSplitTransactionsResponseDto.TransactionDto.builder()
                    .transactionId(splitTransaction.getUuid())
                    .amount(splitTransactionDto.getAmount())
                    .build();

            // dto > data > splitTransactions
            AddSplitTransactionsResponseDto.SplitTransactionDto splitTransactionDto2 = AddSplitTransactionsResponseDto.SplitTransactionDto.builder()
                    .slot(slotDto)
                    .transaction(transactionDto2)
                    .build();

            splitTransactionDtos.add(splitTransactionDto2);
        }

        // 마지막에 나눈 금액들의 합 == 원래 금액인지 검사하고, 같지 않으면 400 응답
        if(!originalTransaction.getAmount().equals(splitAmountSum)) {
            throw new AppException(ErrorCode.INVALID_SPLIT_AMOUNT, "TransactionService - 019");
        }

        //dto > data > originalTransaction
        AddSplitTransactionsResponseDto.OriginalTransactionDto originalTransactionDto = AddSplitTransactionsResponseDto.OriginalTransactionDto.builder()
                .transactionId(originalTransaction.getUuid())
                .type(originalTransaction.getType())
                .opponentAccountNo(originalTransaction.getOpponentAccountNo())
                .summary(originalTransaction.getSummary())
                .amount(originalTransaction.getAmount())
                .balance(originalTransaction.getBalance())
                .transactionAt(originalTransaction.getTransactionAt())
                .build();
        
        // dto
        AddSplitTransactionsResponseDto addSplitTransactionsResponseDto = AddSplitTransactionsResponseDto.builder()
                .success(true)
                .message("[TransactionService - 020] 금액 나누기 성공")
                .data(AddSplitTransactionsResponseDto.Data.builder().originalTransaction(originalTransactionDto).splitTransactions(splitTransactionDtos).build())
                .build();

        // originalTransaction 삭제
        transactionRepository.delete(originalTransaction);

        // 응답
        return addSplitTransactionsResponseDto;
    }

    /**
     * 6-2-2 더치페이
     */
    public AddDutchPayTransactionsResponseDto addDutchPayTransactions(Long userId, String accountUuid, String transactionUuid, Integer n) {

        // User, Transaction, AccountSlot 조회
        User user = userRepository.findById(userId).orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND, "TransactionService - 000"));
        Transaction originalTransaction = transactionRepository.findByUuid(transactionUuid).orElseThrow(() -> new AppException(ErrorCode.TRANSACTION_NOT_FOUND, "TransactionService - 000"));
        AccountSlot originalAccountSlot = originalTransaction.getAccountSlot();

        // userId != account userId 이면 403 응답
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "TransactionService - 021"));
        if(userId != account.getUser().getId()) {
            throw new AppException(ErrorCode.FORBIDDEN, "TransactionService - 022");
        }

        // 변경 전 지출금액과 거래 후 잔액 값 저장해두기
        Long originalAmount = originalTransaction.getAmount();
        Long originalBalance = originalTransaction.getBalance();

        // 1/n 계산
        Long perPersonAmount = originalAmount / n; // 소수점 고려하지 않고, 몫만 원래 슬롯에 남겨두고 나머지를 전부 미분류 슬롯으로 이동시킬 예정

        // originalTransaction의 지출금액, 거래 후 잔액 값 조정
        originalTransaction.decreaseAmount(originalAmount - perPersonAmount);
        originalTransaction.increaseBalance(originalAmount - perPersonAmount);

        // originalAccountSlot spent, isBudgetExceeded 필드 조정하기 전에 값들 미리 저장해두기 (응답할 때 더처페이하기 전의 슬롯상태도 보여줘야 하기 때문에)
        Long originalSpent = originalAccountSlot.getSpent();
        Long originalCurrentBudget = originalAccountSlot.getCurrentBudget();
        boolean originalIsBudgetExceeded = originalAccountSlot.isBudgetExceeded();

        // originalAccountSlot 지출금액 1/n만 남겨두고 조정
        originalAccountSlot.decreaseSpent(originalAmount - perPersonAmount);

        // originalTransaction이 속한 accountSlot의 예산 초과여부 다시 검사
        if(originalAccountSlot.getSpent() > originalAccountSlot.getCurrentBudget()) {
            if(originalAccountSlot.isBudgetExceeded() == true) {
                // 원래도 true였으면 그냥 가만히 있으면 됨
            } else { // 그게 아니라 원래는 false 였다면 true로 바꿔주고, 푸시알림 보내야 함
                originalAccountSlot.updateIsBudgetExceeded(true);

                String title = "[⚠️예산초과] " + originalAccountSlot.getName() + "슬롯의 예산이 초과됐어요!";
                String body = "(초과금액: " + (originalAccountSlot.getSpent() - originalAccountSlot.getCurrentBudget()) + "원)";

                Notification notification = Notification.builder()
                        .user(user)
                        .title(title)
                        .body(body)
                        .type(Notification.Type.BUDGET)
                        .build();

                // Notification 객체 저장
                notificationRepository.save(notification);

                // 위에서 만든 notification 푸시알림 보내기
                String targetFcmToken = pushEndpointRepository.findByUser(user).orElseThrow(() -> new AppException(ErrorCode.MISSING_PUSH_ENDPOINT, "TransactionService - 000")).getToken();
                fcmService.sendMessage(targetFcmToken, notification.getTitle(), notification.getBody())
                        .subscribe(
                                response -> {
                                    System.out.println("✅ [TransactionService - 000] 예산초과 알림 전송 성공: " + response);
                                    notification.updateIsDelivered(true);
                                },
                                error -> {
                                    System.err.println("❌ [TransactionService - 000] 예산초과 알림 전송 실패: " + error.getMessage());
                                    notification.updateIsDelivered(false);
                                }
                        );
            }
        } else {
            originalAccountSlot.updateIsBudgetExceeded(false);
        }

        // 미분류 슬롯에 들어갈 트랜잭션 객체 하나 더 만들고 save.
        // 이 계좌의 미분류 슬롯 객체 조회
        AccountSlot uncategorizedAccountSlot = accountSlotRepository.findUncategorizedAccountSlot(accountUuid).orElseThrow(() -> new AppException(ErrorCode.MISSING_UNCATEGORIZED_SLOT, "TransactionService - 025"));
        Transaction newTransaction = Transaction.builder()
                .account(account)
                .accountSlot(uncategorizedAccountSlot)
                .uniqueNo(originalTransaction.getUniqueNo())
                .type(originalTransaction.getType())
                .opponentAccountNo(originalTransaction.getOpponentAccountNo())
                .summary(originalTransaction.getSummary())
                .amount(originalAmount - perPersonAmount)
                .balance(originalBalance)
                .transactionAt(originalTransaction.getTransactionAt())
                .build();

        transactionRepository.save(newTransaction);

        // 미분류 슬롯의 지출금액 증가
        uncategorizedAccountSlot.increaseSpent(originalAmount - perPersonAmount);

        // dto > data > originalTransaction
        // originalAccountSlot에 초과된 금액 계산 (초과하지 않았으면 0으로 세팅)
        Long originalExceededBudget = originalSpent - originalCurrentBudget;
        if(originalExceededBudget < 0) {
            originalExceededBudget = 0L;
        }

        // originalAccountSlot에 남은 금액 계산 (남지 않았으면 0으로 세팅)
        Long originalRemainingBudget = originalCurrentBudget - originalSpent;
        if(originalRemainingBudget < 0) {
            originalRemainingBudget = 0L;
        }

        // dto > data > originalTransaction > slotDto
        AddDutchPayTransactionsResponseDto.SlotDto originalSlotDto = AddDutchPayTransactionsResponseDto.SlotDto.builder()
                .accountSlotId(originalAccountSlot.getUuid())
                .name(originalAccountSlot.getSlot().getName())
                .isSaving(originalAccountSlot.getSlot().isSaving())
                .isCustom(originalAccountSlot.isCustom())
                .customName(originalAccountSlot.getCustomName())
                .currentBudget(originalCurrentBudget)
                .spent(originalSpent)
                .remainingBudget(originalRemainingBudget)
                .isBudgetExceeded(originalIsBudgetExceeded)
                .exceededBudget(originalExceededBudget)
                .build();

        // dto > data > originalTransaction > transactionDto
        AddDutchPayTransactionsResponseDto.TransactionDto originalTransactionDto = AddDutchPayTransactionsResponseDto.TransactionDto.builder()
                .transactionId(originalTransaction.getUuid())
                .type(originalTransaction.getType())
                .opponentAccountNo(originalTransaction.getOpponentAccountNo())
                .summary(originalTransaction.getSummary())
                .amount(originalAmount)
                .balance(originalBalance)
                .transactionAt(originalTransaction.getTransactionAt())
                .build();

        // dto > data > dutchPayTransactions > slotDto (기존슬롯의 더치페이 후 값들을 보여주는 용도)
        // 더치페이 후 originalAccountSlot에 초과된 금액 계산 (초과하지 않았으면 0으로 세팅)
        Long originalExceededBudgetAfterDutchPay = originalAccountSlot.getSpent() - originalAccountSlot.getCurrentBudget();
        if(originalExceededBudgetAfterDutchPay < 0) {
            originalExceededBudgetAfterDutchPay = 0L;
        }

        // 더치페이 후 originalAccountSlot에 남은 금액 계산 (남지 않았으면 0으로 세팅)
        Long originalRemainingBudgetAfterDutchPay = originalAccountSlot.getCurrentBudget() - originalAccountSlot.getSpent();
        if(originalRemainingBudgetAfterDutchPay < 0) {
            originalRemainingBudgetAfterDutchPay = 0L;
        }

        AddDutchPayTransactionsResponseDto.SlotDto originalSlotDtoAfterDutchPay = AddDutchPayTransactionsResponseDto.SlotDto.builder()
                .accountSlotId(originalAccountSlot.getUuid())
                .name(originalAccountSlot.getSlot().getName())
                .isSaving(originalAccountSlot.getSlot().isSaving())
                .isCustom(originalAccountSlot.isCustom())
                .customName(originalAccountSlot.getCustomName())
                .currentBudget(originalAccountSlot.getCurrentBudget())
                .spent(originalAccountSlot.getSpent())
                .remainingBudget(originalRemainingBudgetAfterDutchPay)
                .isBudgetExceeded(originalAccountSlot.isBudgetExceeded())
                .exceededBudget(originalExceededBudgetAfterDutchPay)
                .build();

        // dto > data > dutchPayTransactions > transactionDto (더치페이 후 거래내역의 값들)
        AddDutchPayTransactionsResponseDto.TransactionDto originalTransactionAfterDutchPay = AddDutchPayTransactionsResponseDto.TransactionDto.builder()
                .transactionId(originalTransaction.getUuid())
                .type(originalTransaction.getType())
                .opponentAccountNo(originalTransaction.getOpponentAccountNo())
                .summary(originalTransaction.getSummary())
                .amount(originalTransaction.getAmount())
                .balance(originalTransaction.getBalance())
                .transactionAt(originalTransaction.getTransactionAt())
                .build();

        // dto > data > dutchPayTransactions > slotDto (더치페이 후 미분류 슬롯의 값들)
        AddDutchPayTransactionsResponseDto.SlotDto uncategorizedSlotDtoAfterDutchPay = AddDutchPayTransactionsResponseDto.SlotDto.builder()
                .accountSlotId(uncategorizedAccountSlot.getUuid())
                .name(uncategorizedAccountSlot.getSlot().getName())
                .isSaving(uncategorizedAccountSlot.getSlot().isSaving())
                .isCustom(uncategorizedAccountSlot.isCustom())
                .customName(uncategorizedAccountSlot.getCustomName())
                .currentBudget(uncategorizedAccountSlot.getCurrentBudget())
                .spent(uncategorizedAccountSlot.getSpent())
                .isBudgetExceeded(uncategorizedAccountSlot.isBudgetExceeded())
                .build();
        
        // dto > data > dutchPayTransactions > transactionDto (더치페이하기 위해 미분류 슬롯에 새로 생긴 거래내역의 값들)
        AddDutchPayTransactionsResponseDto.TransactionDto uncategorizedTransactionDtoAfterDutchPay = AddDutchPayTransactionsResponseDto.TransactionDto.builder()
                .transactionId(newTransaction.getUuid())
                .type(newTransaction.getType())
                .opponentAccountNo(newTransaction.getOpponentAccountNo())
                .summary(newTransaction.getSummary())
                .amount(newTransaction.getAmount())
                .balance(newTransaction.getBalance())
                .transactionAt(newTransaction.getTransactionAt())
                .build();

        List<AddDutchPayTransactionsResponseDto.SlotAndTransactionDto> dutchPayTransactions = new ArrayList<>();
        dutchPayTransactions.add(AddDutchPayTransactionsResponseDto.SlotAndTransactionDto.builder().slot(originalSlotDtoAfterDutchPay).transaction(originalTransactionAfterDutchPay).build());
        dutchPayTransactions.add(AddDutchPayTransactionsResponseDto.SlotAndTransactionDto.builder().slot(uncategorizedSlotDtoAfterDutchPay).transaction(uncategorizedTransactionDtoAfterDutchPay).build());

        // dto > data
        AddDutchPayTransactionsResponseDto.Data data = AddDutchPayTransactionsResponseDto.Data.builder()
                .originalTransaction(AddDutchPayTransactionsResponseDto.SlotAndTransactionDto.builder().slot(originalSlotDto).transaction(originalTransactionDto).build())
                .dutchPayTransactions(dutchPayTransactions)
                .build();

        // dto
        AddDutchPayTransactionsResponseDto addDutchPayTransactionsResponseDto = AddDutchPayTransactionsResponseDto.builder()
                .success(true)
                .message("[TransactionService - 026] 더치페이 성공")
                .data(data)
                .build();

        // 응답
        return addDutchPayTransactionsResponseDto;
    }

    /**
     * 60초마다 전체 계좌의 새 거래를 반영한다. 트랜잭션은 계좌 단위로 나누므로 여기서는 열지 않는다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Scheduled(fixedDelay = 60000)
    public void checkTransactions() {
        transactionSyncService.syncAll();
    }

    // ChatGPT 호출할 때 쓸 메서드
    private ChatGPTResponseDto callGMS(ChatGPTRequestDto body) {
        return ssafyGmsWebClient.post()
                .uri("/chat/completions")
                .bodyValue(body)
                .retrieve()
                .bodyToMono(ChatGPTResponseDto.class)
                .block();
    }

}
