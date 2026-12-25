package com.ssafy.b108.walletslot.backend.domain.slot.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssafy.b108.walletslot.backend.common.dto.Header;
import com.ssafy.b108.walletslot.backend.common.util.AESUtil;
import com.ssafy.b108.walletslot.backend.common.util.LocalDateTimeFormatter;
import com.ssafy.b108.walletslot.backend.common.util.RandomNumberGenerator;
import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.account.repository.AccountRepository;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.notification.repository.NotificationRepository;
import com.ssafy.b108.walletslot.backend.domain.notification.repository.PushEndpointRepository;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.*;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.external.ChatGPTRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.external.ChatGPTResponseDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.external.SSAFYGetTransactionListResponseDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.external.SlotDto;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.AccountSlot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.SlotHistory;
import com.ssafy.b108.walletslot.backend.domain.slot.repository.AccountSlotRepository;
import com.ssafy.b108.walletslot.backend.domain.slot.repository.SlotHistoryRepository;
import com.ssafy.b108.walletslot.backend.domain.slot.repository.SlotRepository;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.SSAFYGetAccountBalanceResponseDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.repository.TransactionRepository;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.AfterCommitPushSender;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import com.ssafy.b108.walletslot.backend.domain.user.repository.UserRepository;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.hibernate.Hibernate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.crypto.SecretKey;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
@Transactional
public class SlotService {

    // Field
    private final SlotRepository slotRepository;
    private final AccountRepository accountRepository;
    private final UserRepository userRepository;
    private final AccountSlotRepository accountSlotRepository;
    private final SlotHistoryRepository slotHistoryRepository;
    private final RestTemplate restTemplate;
    private final SecretKey encryptionKey;
    private final TransactionRepository transactionRepository;
    private final NotificationRepository notificationRepository;
    private final PushEndpointRepository pushEndpointRepository;

    private final AfterCommitPushSender afterCommitPushSender;
    private final PlatformTransactionManager transactionManager;

    @Qualifier("ssafyGmsWebClient") private final WebClient ssafyGmsWebClient;
    @Qualifier("gptWebClient") private final WebClient gptWebClient;

    @Value("${api.ssafy.finance.apiKey}")
    private String ssafyFinanceApiKey;

    @Value("${api.ssafy.gms.key}")
    private String ssafyGmsKey;

    // 거래 동기화, AI 리포트의 GPT 제한 시간과 같게 둠
    @Value("${slot-recommendation.gpt-timeout:60s}")
    private Duration gptTimeout;

    // Method
    // 5-1-1
    public GetSlotListResponseDto getSlotList() {

        // slot 리스트 전부 조회해오기
        List<Slot> slotList = slotRepository.findAll();

        // dto 조립
        // dto > data > slots
        List<GetSlotListResponseDto.SlotDto> slotDtoList = new ArrayList<>();
        for(Slot slot : slotList){
            GetSlotListResponseDto.SlotDto slotDto = GetSlotListResponseDto.SlotDto.builder()
                    .SlotId(slot.getUuid())
                    .name(slot.getName())
                    .isSaving(slot.isSaving())
                    .rank(slot.getRank())
                    .build();

            slotDtoList.add(slotDto);
        }

        // dto
        GetSlotListResponseDto getSlotListResponseDto = GetSlotListResponseDto.builder()
                .success(true)
                .message("[SlotService - 001] 슬롯 전체조회 성공")
                .data(GetSlotListResponseDto.Data.builder().slots(slotDtoList).build())
                .build();

        // 응답
        return getSlotListResponseDto;
    }

    // 5-1-2
    public ModifyAccountSlotResponseDto modifyAccountSlot(Long userId, String accountUuid, String accountSlotUuid, ModifyAccountSlotRequestDto request) {

        // 이 사용자의 이 계좌를 먼저 잠그기 (없거나 남의 계좌면 404. 같은 계좌의 슬롯과 거래를 바꾸는 작업을 차례로 처리하기 위해)
        Account account = accountRepository.findByUserIdAndUuidForUpdate(userId, accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 002]"));

        // User 조회
        User user = userRepository.findById(userId).orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND, "SlotService - 000"));

        // AccountSlot 조회
        AccountSlot accountSlot = accountSlotRepository.findByUuid(accountSlotUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 005]"));
        checkSameAccount(account, accountSlot.getAccount(), "[SlotService - 005]");

        // update
        String customName = request.getCustomName();
        if(customName != null) {
            if(customName.equals("default")) {
                accountSlot.updateCustomName(null);
                accountSlot.updateIsCustom(false);
            } else{
                accountSlot.updateCustomName(customName);
                accountSlot.updateIsCustom(true);
            }
        }

        if(request.getNewBudget() != null) {
            if(request.getNewBudget() == 0) {

                // newBudget이 0이면 해당 슬롯 삭제하고 거기에 할당돼있던 예산과 지출금액, 거래내역을 모두 미분류 슬롯으로 이동
                removeIntoUncategorized(accountUuid, accountSlot);

                // 이때 푸시알림 줘야하는지 고민. 그냥 서비스 내에서 알림창 잠깐 뜨게 하는게 좋을지도
            } else {
                Long oldBudget = accountSlot.getCurrentBudget(); // 기존 예산
                accountSlot.updateBudget(request.getNewBudget()); // 새로운 예산
                accountSlot.addBudgetChangeCount(); // 예산 변경횟수 +1

                // 예산 초과여부 다시 검사
                if(accountSlot.getSpent() > accountSlot.getCurrentBudget()) {
                    if(accountSlot.isBudgetExceeded() == true) {
                        // 원래도 초과상태였으면 그냥 가만히 있으면 됨
                    } else { // 원래 초과상태 아니었으면 푸시알림 보내야 함
                        accountSlot.updateIsBudgetExceeded(true); // 일단 예산초과 필드 true로 바꿔주고
                        Notification notification = Notification.builder() // Notification 객체 만들어서 저장하기
                                .user(user)
                                .title("[⚠️예산초과] " + accountSlot.getName() + " 슬롯의 예산이 초과됐어요!⚠️")
                                .body("슬롯의 예산을 조금 증액하고, 남은 기간 동안 해당 슬롯에 대한 지출을 줄여서 예산 안에서 소비할 수 있도록 해보세요. 계획안 예산 안에서 소비해야 좋은 소비습관을 기를 수 있어요")
                                .type(Notification.Type.BUDGET)
                                .build();

                        notificationRepository.save(notification);

                        // 푸시알림 보내기 (커밋 뒤에 나감. 기기 상태는 보내는 쪽에서 확인)
                        afterCommitPushSender.send(pushEndpointRepository.findByUserOrderByIdDesc(user), notification);
                    }

                } else {
                    accountSlot.updateIsBudgetExceeded(false);
                }

                // SlotHistory 기록
                SlotHistory slotHistory = SlotHistory.builder()
                        .accountSlot(accountSlot)
                        .oldBudget(oldBudget)
                        .newBudget(request.getNewBudget())
                        .build();

                slotHistoryRepository.save(slotHistory);
            }
        }

        // dto 조립
        ModifyAccountSlotResponseDto modifyAccountSlotResponseDto = ModifyAccountSlotResponseDto.builder()
                .success(true)
                .message("[SlotService - 006] 슬롯 정보수정 성공")
                .data(ModifyAccountSlotResponseDto.Data.builder().accountSlotId(accountSlot.getUuid()).customName(request.getCustomName()).newBudget(request.getNewBudget()).build())
                .build();

        return modifyAccountSlotResponseDto;
    }

    // 5-1-3
    public RemoveAccountSlotResponseDto removeAccountSlot(Long userId, String accountUuid, String accountSlotUuid) {

        // 이 사용자의 이 계좌를 먼저 잠그기 (없거나 남의 계좌면 404. 같은 계좌의 슬롯과 거래를 바꾸는 작업을 차례로 처리하기 위해)
        Account account = accountRepository.findByUserIdAndUuidForUpdate(userId, accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "SlotService - 007"));

        // accountSlot 조회
        AccountSlot accountSlot = accountSlotRepository.findByUuid(accountSlotUuid).orElseThrow(() -> new AppException(ErrorCode.ACCOUNT_SLOT_NOT_FOUND, "SlotService - 009"));
        checkSameAccount(account, accountSlot.getAccount(), "SlotService - 009");

        // 삭제하고 거기에 할당돼있던 예산과 지출금액, 거래내역을 모두 미분류 슬롯으로 이동
        removeIntoUncategorized(accountUuid, accountSlot);

        // dto 조립
        RemoveAccountSlotResponseDto removeAccountSlotResponseDto = RemoveAccountSlotResponseDto.builder()
                .success(true)
                .message("[SlotService - 011] 슬롯 삭제 성공")
                .data(RemoveAccountSlotResponseDto.Data.builder().accountSlotId(accountSlotUuid).build())
                .build();

        // 응답
        return removeAccountSlotResponseDto;
    }

    // 5-1-4
    public GetAccountSlotListResponseDto getAccountSlotList(Long userId, String accountUuid) {

        // userId != 조회한 account userId 이면 403
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 012]"));
        if(!Objects.equals(userId, account.getUser().getId())) {
            throw new AppException(ErrorCode.FORBIDDEN, "[SlotService - 013]");
        }

        // AccountSlot 전체조회
        List<AccountSlot> accountSlotList = accountSlotRepository.findByAccount(account);

        // dto 조립
        // dto > data > slots
        List<GetAccountSlotListResponseDto.SlotDto> slotDtoList = new ArrayList<>();
        for(AccountSlot accountSlot : accountSlotList){

            // 기본 슬롯정보 담기 위해 slot 객체 얻기
            Slot slot = accountSlot.getSlot();

            // 초과지출 미리 계산
            Long exceededBudget = accountSlot.getSpent() - accountSlot.getCurrentBudget();
            if(exceededBudget < 0L) {
                exceededBudget = 0L;    // exceededBudget이 음수라면 0으로 처리
            }

            GetAccountSlotListResponseDto.SlotDto slotDto = GetAccountSlotListResponseDto.SlotDto.builder()
                    .slotId(slot.getUuid())
                    .name(slot.getName())
                    .isSaving(slot.isSaving())
                    .accountSlotId(accountSlot.getUuid())
                    .isCustom(accountSlot.isCustom())
                    .customName(accountSlot.getCustomName())
                    .initialBudget(accountSlot.getInitialBudget())
                    .currentBudget(accountSlot.getCurrentBudget())
                    .spent(accountSlot.getSpent())
                    .remainingBudget(accountSlot.getCurrentBudget() - accountSlot.getSpent())
                    .isBudgetExceeded(accountSlot.isBudgetExceeded())
                    .exceededBudget(exceededBudget)
                    .budgetChangeCount(accountSlot.getBudgetChangeCount())
                    .build();

            slotDtoList.add(slotDto);
        }

        // dto 조립
        GetAccountSlotListResponseDto getAccountSlotListResponseDto = GetAccountSlotListResponseDto.builder()
                .success(true)
                .message("[SlotService - 015] 계좌의 슬롯 리스트 조회 성공")
                .data(GetAccountSlotListResponseDto.Data.builder().slots(slotDtoList).build())
                .build();

        // 응답
        return getAccountSlotListResponseDto;
    }

    // 5-1-5
    public GetSlotHistoryResponseDto getSlotHistory(Long userId, String accountUuid, String accountSlotUuid) {

        // userId != account userId 이면 403 응답
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 016]"));
        if(!Objects.equals(userId, account.getUser().getId())) {
            throw new AppException(ErrorCode.FORBIDDEN, "[SlotService - 017]");
        }

        // AccountSlot 객체 조회
        AccountSlot accountSlot = accountSlotRepository.findByUuid(accountSlotUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 019]"));
        checkSameAccount(account, accountSlot.getAccount(), "[SlotService - 019]");

        // SlotHistory 전체조회
        List<SlotHistory> slotHistoryList = slotHistoryRepository.findByAccountSlot(accountSlot);

        // dto 조립
        // dto > data > slot
        GetSlotHistoryResponseDto.SlotDto slotDto = GetSlotHistoryResponseDto.SlotDto.builder()
                .slotId(accountSlot.getSlot().getUuid())
                .slotName(accountSlot.getSlot().getName())
                .isCustom(accountSlot.isCustom())
                .customName(accountSlot.getCustomName())
                .build();

        // dto > data > history
        List<GetSlotHistoryResponseDto.SlotHistoryDto>  slotHistoryDtoList = new ArrayList<>();
        for(SlotHistory slotHistory : slotHistoryList){
            GetSlotHistoryResponseDto.SlotHistoryDto slotHistoryDto = GetSlotHistoryResponseDto.SlotHistoryDto.builder()
                    .slotHistoryId(slotHistory.getUuid())
                    .oldBudget(slotHistory.getOldBudget())
                    .newBudget(slotHistory.getNewBudget())
                    .changedAt(slotHistory.getChangedAt())
                    .build();

            slotHistoryDtoList.add(slotHistoryDto);
        }

        // dto 조립
        GetSlotHistoryResponseDto getSlotHistoryResponseDto = GetSlotHistoryResponseDto.builder()
                .success(true)
                .message("[SlotService - 020] 슬롯 히스토리 전체조회 성공")
                .data(GetSlotHistoryResponseDto.Data.builder().slot(slotDto).history(slotHistoryDtoList).build())
                .build();

        // 응답
        return getSlotHistoryResponseDto;
    }

    // 5-2-1 (금융망과 GPT를 기다리는 동안 커넥션을 쥐지 않도록 트랜잭션을 열지 않고, DB 조회만 짧은 트랜잭션으로 함)
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public RecommendSlotsResponseDto recommendSlots(Long userId, String accountUuid, String startDateStr, String endDateStr) {

        // userId != account userId 이면 403 응답
        Account account = readInTransaction(() -> findAccountWithBank(accountUuid));
        if(!Objects.equals(userId, account.getUser().getId())) {
            throw new AppException(ErrorCode.FORBIDDEN, "SlotService - 022");
        }

        // userKey, 나이 조회하기 위해 user 조회
        User user = readInTransaction(() -> userRepository.findById(userId)).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 023]"));
        String userKey = user.getUserKey();

        // SSAFY 금융 API >>>>> 2.4.12 계좌 거래 내역 조회
        // 요청보낼 url
        String url1 = "https://finopenapi.ssafy.io/ssafy/api/v1/edu/demandDeposit/inquireTransactionHistoryList";

        // Header 만들기
        Map<String, String> formattedDateTime = LocalDateTimeFormatter.formatter();
        Header header = Header.builder()
                .apiName("inquireTransactionHistoryList")
                .transmissionDate(formattedDateTime.get("date"))
                .transmissionTime(formattedDateTime.get("time"))
                .apiServiceCode("inquireTransactionHistoryList")
                .institutionTransactionUniqueNo(formattedDateTime.get("date") + formattedDateTime.get("time") + RandomNumberGenerator.generateRandomNumber())
                .apiKey(ssafyFinanceApiKey)
                .userKey(userKey)
                .build();

        // body 만들기
        Map<String, Object> body1 = new HashMap<>();
        body1.put("Header", header);
        try {
            body1.put("accountNo", AESUtil.decrypt(account.getEncryptedAccountNo(), encryptionKey));
        } catch(Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "SlotService - 024");
        }

        body1.put("startDate", startDateStr);
        body1.put("endDate", endDateStr);
        body1.put("transactionType", "D");
        body1.put("orderByType", "ASC");

        // 요청보낼 http entity 만들기
        HttpEntity<Map<String, Object>> httpEntity1 = new HttpEntity<>(body1);

        // 요청 보내기
        ResponseEntity<SSAFYGetTransactionListResponseDto> httpResponse1 = restTemplate.exchange(
                url1,
                HttpMethod.POST,
                httpEntity1,
                SSAFYGetTransactionListResponseDto.class
        );

        // SSAFY 금융망 API >>>>> 2.4.7 계좌 잔액 조회
        // 요청보낼 url
        String url3 = "https://finopenapi.ssafy.io/ssafy/api/v1/edu/demandDeposit/inquireDemandDepositAccountBalance";
        Map<String, String> formattedDateTime3 = LocalDateTimeFormatter.formatter();
        Header header3 = Header.builder()
                .apiName("inquireDemandDepositAccountBalance")
                .transmissionDate(formattedDateTime3.get("date"))
                .transmissionTime(formattedDateTime3.get("time"))
                .apiServiceCode("inquireDemandDepositAccountBalance")
                .institutionTransactionUniqueNo(formattedDateTime3.get("date") + formattedDateTime3.get("time") + RandomNumberGenerator.generateRandomNumber())
                .apiKey(ssafyFinanceApiKey)
                .userKey(userKey)
                .build();

        Map<String, Object> body3 = new HashMap<>();
        body3.put("Header", header3);
        try {
            body3.put("accountNo", AESUtil.decrypt(account.getEncryptedAccountNo(), encryptionKey));
        } catch(Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "SlotService - 024");
        }

        // 요청보낼 http entity 만들기
        HttpEntity<Map<String, Object>> httpEntity3 = new HttpEntity<>(body3);

        // 요청 보내기
        ResponseEntity<SSAFYGetAccountBalanceResponseDto> httpResponse3 = restTemplate.exchange(
                url3,
                HttpMethod.POST,
                httpEntity3,
                SSAFYGetAccountBalanceResponseDto.class
        );

        // 잔액 데이터 확보
        Long balance = httpResponse3.getBody().getREC().getAccountBalance();

        Map<String, Long> accountBalance = new HashMap<>();
        accountBalance.put("balance", balance);

        // gpt한테 보내기 위해 우리 서비스 slot 전체조회 (미분류 제외)
        List<Slot> slots = readInTransaction(() -> slotRepository.findAll());
        List<SlotDto> slotDtos = new ArrayList<>();
        for(Slot slot : slots){
            SlotDto slotDto = SlotDto.builder()
                    .name(slot.getName())
                    .isSaving(slot.isSaving())
                    .build();

            slotDtos.add(slotDto);
        }

        // gpt한테 보내기 위해 거래내역 dto와 slot 리스트를 json으로 직렬화
        ObjectMapper objectMapper = new ObjectMapper();
        String accountData = null;
        String transactionsData = null;
        String slotsData = null;
        try {
            accountData = objectMapper.writeValueAsString(accountBalance);
            transactionsData = objectMapper.writeValueAsString(httpResponse1.getBody().getREC().getList());
            slotsData = objectMapper.writeValueAsString(slotDtos);
        } catch(Exception e) {
            e.printStackTrace();
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "SlotService - 025");
        }

        // 기록 몇개월치인지 계산
        LocalDate startDate = LocalDateTimeFormatter.stringToLocalDate(startDateStr);
        LocalDate endDate = LocalDateTimeFormatter.stringToLocalDate(endDateStr);
        Long monthsBetween = ChronoUnit.MONTHS.between(startDate, endDate);

        // gpt한테 요청보내기
        // OpenAI >>>>> gpt-5-nano
        // body 만들기
        // body > messages
        List<ChatGPTRequestDto.Message> messages = new ArrayList<>();

        ChatGPTRequestDto.Message message1 = ChatGPTRequestDto.Message.builder()
                .role("developer")
                .content("""
                        너는 개인 예산 관리 서비스를 위한 추천 엔진 역할을 해.
                        나는 일정 기간의 계좌 거래내역 및 잔액과 우리 서비스에서 제공하는 슬롯 리스트를 JSON 형태로 제공할거야.
                        """)
                .build();
        messages.add(message1);

        // user 프롬프트 만들기
        String userPrompt = String.format("""
        [요구사항]
        1. 거래내역을 분석해서 사용자의 소비 패턴을 파악해줘.
        2. 제공된 슬롯 리스트 중 어떤 슬롯을 이 사용자가 가지면 좋을지 추천해줘.
        3. 각 슬롯별로 적절한 예산 금액을 배정해줘.
        4. 내가 제공한 슬롯 리스트 중 그 어디에도 어울리지 않는 지출이 있다면 미분류 슬롯에 배정하면 돼.
        5. 추천 근거는 다음과 같아. %d개월 치 거래내역을 1개월 단위로 분석해.
           분석 방법은 다음과 같아. 내가 제공한 슬롯 리스트를 보고 각 거래내역마다 어느 슬롯이 적합한지 추론해.
           그리고 한달 치 거래내역에 대해 각 슬롯마다의 합계를 계산해. 이것을 %d달치 거래내역에 대해 반복한 후,
           각 슬롯별로 %d달치 금액의 평균을 계산해.
           그렇게 계산된 각 슬롯에 대한 %d개월 치 평균 금액이 최종 추천 슬롯 리스트의 추천 예산 금액이 될거야.
        6. 각 슬롯들의 예산을 전부 더한 값이 계좌 잔액 이하여야 돼.
        7. 최종 결과는 JSON 형태로만 반환해줘. 반환할 때는 그 어떤 인사말이나 멘트도 포함하지 않은 채로 그냥 JSON만 반환해.
        
        [계좌잔액 데이터]
        "accountBalance" : %s
        
        [거래내역 데이터]
        "transactions" : %s
        
        [슬롯 리스트]
        "slots": "%s"
        
        [반환 데이터 예시]
        {
            "recommendedSlots": [
                { "name": "식비", "initialBudget": 350000 },
                { "name": "교통비", "initialBudget": 50000 },
                { "name": "카페/간식", "initialBudget": 100000 },
                { "name": "저축", "initialBudget": 250000 },
                { "name": "구독비", "initialBudget": 150000 }
            ]
        }
        """,
                monthsBetween, monthsBetween, monthsBetween, monthsBetween,
                accountData, transactionsData, slotsData
        );

        ChatGPTRequestDto.Message message2 = ChatGPTRequestDto.Message.builder()
                .role("user")
                .content(userPrompt)
                .build();
        messages.add(message2);

        ChatGPTRequestDto body2 = ChatGPTRequestDto.builder()
                .model("gpt-5-nano")
                .messages(messages)
                .build();

        // 요청보내기
        ChatGPTResponseDto httpResponse2 = callGPT(body2);

        // gpt로부터 받은 응답 역직렬화
        JsonNode node;
        List<ChatGPTResponseDto.RecommendedSlotDto> recommendedSlots;
        try {
            node = objectMapper.readTree(httpResponse2.getChoices().get(0).getMessage().getContent());
            JsonNode slotsNode = node.get("recommendedSlots");

            recommendedSlots = objectMapper.readValue(
                    slotsNode.toString(),
                    new TypeReference<List<ChatGPTResponseDto.RecommendedSlotDto>>(){}
            );
        } catch(Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "[SlotService - 026]");
        }

        // dto 조립
        // dto > data > bank
        RecommendSlotsResponseDto.BankDto bankDto = RecommendSlotsResponseDto.BankDto.builder()
                .bankId(account.getBank().getUuid())
                .name(account.getBank().getName())
                .color(account.getBank().getColor())
                .build();

        // dto > data > account
        RecommendSlotsResponseDto.AccountDto accountDto;
        try {
            accountDto = RecommendSlotsResponseDto.AccountDto.builder()
                    .accountId(account.getUuid())
                    .accountNo(AESUtil.decrypt(account.getEncryptedAccountNo(), encryptionKey))
                    .accountBalance(account.getBalance())
                    .build();
        } catch(Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "SlotService - 027");
        }

        // dto > data > recommendedSlots
        List<RecommendSlotsResponseDto.SlotDto> recommenededSlotDtos = new ArrayList<>();
        for(ChatGPTResponseDto.RecommendedSlotDto recommendedSlotDto : recommendedSlots) {

            // gpt가 준 이름 기준으로 slot 조회
            Slot slot = readInTransaction(() -> slotRepository.findByName(recommendedSlotDto.getName()));

            // 조회된 슬롯이 없다면 그냥 넘어가기
            if(slot == null) {
                continue;
            }

            // 조회된 슬롯이 있다면 dto 조립
            RecommendSlotsResponseDto.SlotDto slotDto = RecommendSlotsResponseDto.SlotDto.builder()
                    .slotId(slot.getUuid())
                    .name(slot.getName())
                    .initialBudget(recommendedSlotDto.getInitialBudget())
                    .build();

            recommenededSlotDtos.add(slotDto);
        }

        // dto 조립
        RecommendSlotsResponseDto recommendSlotsResponseDto = RecommendSlotsResponseDto.builder()
                .success(true)
                .message("[SlotService - 028] 슬롯 추천 성공")
                .data(RecommendSlotsResponseDto.Data.builder().bank(bankDto).account(accountDto).recommededSlots(recommenededSlotDtos).build())
                .build();

        // 응답
        return recommendSlotsResponseDto;
    }

    // 5-2-1 (금융망과 GPT를 기다리는 동안 커넥션을 쥐지 않도록 트랜잭션을 열지 않고, DB 조회만 짧은 트랜잭션으로 함)
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public RecommendSlotsByProfileResponseDto recommendSlotsByProfile(Long userId, String accountUuid, RecommendSlotsByProfileRequestDto request) {

        // userId != account userId 이면 403 응답
        Account account = readInTransaction(() -> findAccountWithBank(accountUuid));
        if(!Objects.equals(userId, account.getUser().getId())) {
            throw new AppException(ErrorCode.FORBIDDEN, "SlotService - 022");
        }

        // userKey
        User user = readInTransaction(() -> userRepository.findById(userId)).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 023]"));
        String userKey = user.getUserKey();

        // gpt한테 줄 정보 만들기
        User.Gender gender = null;
        Integer age = null;
        Long income = null;

        if(request.getUseAge() == true) {
            age = LocalDateTimeFormatter.calculateAge(user.getBirthDate());
        }

        if(request.getIncome() != null) {
            income = request.getIncome();
        }

        if(request.getUseGender() == true) {
            gender = user.getGender();
        }

        Map<String, String> profile = new HashMap<>();
        profile.put("age", String.valueOf(age));
        profile.put("income", String.valueOf(income));
        profile.put("gender", String.valueOf(gender));

        // gpt한테 보내기 위해 우리 서비스 slot 전체조회 (미분류 제외)
        List<Slot> slots = readInTransaction(() -> slotRepository.findByIdNot(0L));
        List<SlotDto> slotDtos = new ArrayList<>();
        for(Slot slot : slots){
            SlotDto slotDto = SlotDto.builder()
                    .name(slot.getName())
                    .isSaving(slot.isSaving())
                    .build();

            slotDtos.add(slotDto);
        }

        // SSAFY 금융망 API >>>>> 2.4.7 계좌 잔액 조회
        // 요청보낼 url
        String url3 = "https://finopenapi.ssafy.io/ssafy/api/v1/edu/demandDeposit/inquireDemandDepositAccountBalance";
        Map<String, String> formattedDateTime3 = LocalDateTimeFormatter.formatter();
        Header header3 = Header.builder()
                .apiName("inquireDemandDepositAccountBalance")
                .transmissionDate(formattedDateTime3.get("date"))
                .transmissionTime(formattedDateTime3.get("time"))
                .apiServiceCode("inquireDemandDepositAccountBalance")
                .institutionTransactionUniqueNo(formattedDateTime3.get("date") + formattedDateTime3.get("time") + RandomNumberGenerator.generateRandomNumber())
                .apiKey(ssafyFinanceApiKey)
                .userKey(userKey)
                .build();

        Map<String, Object> body3 = new HashMap<>();
        body3.put("Header", header3);
        try {
            body3.put("accountNo", AESUtil.decrypt(account.getEncryptedAccountNo(), encryptionKey));
        } catch(Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "SlotService - 024");
        }

        // 요청보낼 http entity 만들기
        HttpEntity<Map<String, Object>> httpEntity3 = new HttpEntity<>(body3);

        // 요청 보내기
        ResponseEntity<SSAFYGetAccountBalanceResponseDto> httpResponse3 = restTemplate.exchange(
                url3,
                HttpMethod.POST,
                httpEntity3,
                SSAFYGetAccountBalanceResponseDto.class
        );

        // 잔액 데이터 확보
        Long balance = httpResponse3.getBody().getREC().getAccountBalance();

        Map<String, Long> accountBalance = new HashMap<>();
        accountBalance.put("balance", balance);

        // gpt한테 보내기 위해 profile, slot 리스트, accountBalance를 json으로 직렬화
        ObjectMapper objectMapper = new ObjectMapper();
        String profileData = null;
        String slotsData = null;
        String accountBalanceData = null;
        try {
            profileData = objectMapper.writeValueAsString(profile);
            slotsData = objectMapper.writeValueAsString(slotDtos);
            accountBalanceData = objectMapper.writeValueAsString(accountBalance);
        } catch(Exception e) {
            e.printStackTrace();
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "SlotService - 025");
        }

        // gpt한테 요청보내기
        // OpenAI >>>>> gpt-5-nano
        // body 만들기
        // body > messages
        List<ChatGPTRequestDto.Message> messages = new ArrayList<>();

        ChatGPTRequestDto.Message message1 = ChatGPTRequestDto.Message.builder()
                .role("developer")
                .content("""
                        너는 개인 예산 관리 서비스를 위한 추천 엔진 역할을 해.
                        나는 사용자 계좌의 잔액과 나이/수입구간/성별 중 일부 또는 전부 그리고 우리 서비스에서 제공하는 슬롯 리스트를 JSON 형태로 제공할거야.
                        """)
                .build();
        messages.add(message1);

        // user 프롬프트 만들기
        String userPrompt = String.format("""
        [요구사항]
        1. 나이/수입구간/성별 중 일부만 주어질 수도 있고, 전부 다 주어질 수도 있어. 주어진 선에서 정보를 활용해서 이 사용자가 우리 서비스에서 이용할 슬롯 리스트를 만들어줘.
        2. 각 슬롯별로 적절한 예산 금액을 배정해줘.
        3. 나이만 주어졌다면, 해당 연령대인 사람의 일반적인 지출성향 및 예산분배를 생각해서 추천 슬롯 리스트를 만들어줘.
        4. 수입구간만 주어졌다면, 해당 수입구간인 사람의 일반적인 지출성향 및 예산분배를 생각해서 추천 슬롯 리스트를 만들어줘.
        5. 나이와 수입구간이 주어졌다면, 해당 연령대이면서 해당 수입구간인 사람의 일반적인 지출성향 및 예산분배를 생각해서 추천 슬롯 리스트를 만들어줘.
        6. 수입구간과 성별만 주어졌다면, 해당 수입구간이면서 해당 성별을 가지는 사람의 일반적인 지출성향 및 예산분배를 생각해서 추천 슬롯 리스트를 만들어줘.
        7. 나이와 성별만 주어졌다면, 해당 연령대이면서 해당 성별을 가지는 사람의 일반적인 지출성향 및 예산분배를 생각해서 추천 슬롯 리스트를 만들어줘.
        8. 모든 정보가 다 주어졌다면, 해당 연령대이면서, 해당 수입구간에 있으면서, 해당 성별을 가지는 사람의 일반적인 지출성향 및 예산분배를 생각해서 추천 슬롯 리스트를 만들어줘.
        9. 각 슬롯들의 예산을 전부 더한 값이 계좌 잔액 이하여야 돼.
        10. 최종 결과는 JSON 형태로만 반환해줘. 반환할 때는 그 어떤 인사말이나 멘트도 포함하지 않은 채로 그냥 JSON만 반환해.
        
        [계좌잔액 데이터]
        "accountBalance" : %s
        
        [사용자 정보 데이터]
        "profile" : %s
        
        [슬롯 리스트]
        "slots": "%s"
        
        [반환 데이터 예시]
        {
            "recommendedSlots": [
                { "name": "식비", "initialBudget": 350000 },
                { "name": "교통비", "initialBudget": 50000 },
                { "name": "카페/간식", "initialBudget": 100000 },
                { "name": "저축", "initialBudget": 250000 },
                { "name": "구독비", "initialBudget": 150000 }
            ]
        }
        """,
                accountBalanceData, profileData, slotsData
        );

        ChatGPTRequestDto.Message message2 = ChatGPTRequestDto.Message.builder()
                .role("user")
                .content(userPrompt)
                .build();
        messages.add(message2);

        ChatGPTRequestDto body2 = ChatGPTRequestDto.builder()
                .model("gpt-5-nano")
                .messages(messages)
                .build();

        // 요청보내기
        ChatGPTResponseDto httpResponse2 = callGPT(body2);

        // gpt로부터 받은 응답 역직렬화
        JsonNode node;
        List<ChatGPTResponseDto.RecommendedSlotDto> recommendedSlots;
        try {
            node = objectMapper.readTree(httpResponse2.getChoices().get(0).getMessage().getContent());
            JsonNode slotsNode = node.get("recommendedSlots");

            recommendedSlots = objectMapper.readValue(
                    slotsNode.toString(),
                    new TypeReference<List<ChatGPTResponseDto.RecommendedSlotDto>>(){}
            );
        } catch(Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "[SlotService - 026]");
        }

        // dto 조립
        // dto > data > bank
        RecommendSlotsByProfileResponseDto.BankDto bankDto = RecommendSlotsByProfileResponseDto.BankDto.builder()
                .bankId(account.getBank().getUuid())
                .name(account.getBank().getName())
                .color(account.getBank().getColor())
                .build();

        // dto > data > account
        RecommendSlotsByProfileResponseDto.AccountDto accountDto;
        try {
            accountDto = RecommendSlotsByProfileResponseDto.AccountDto.builder()
                    .accountId(account.getUuid())
                    .accountNo(AESUtil.decrypt(account.getEncryptedAccountNo(), encryptionKey))
                    .accountBalance(account.getBalance())
                    .build();
        } catch(Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "[SlotService - 027]");
        }

        // dto > data > recommendedSlots
        List<RecommendSlotsByProfileResponseDto.SlotDto> recommendedSlotDtos = new ArrayList<>();
        for(ChatGPTResponseDto.RecommendedSlotDto recommendedSlotDto : recommendedSlots) {

            // gpt가 준 이름 기준으로 slot 조회
            Slot slot = readInTransaction(() -> slotRepository.findByName(recommendedSlotDto.getName()));

            // 조회된 슬롯이 없다면 그냥 넘어가기
            if(slot == null) {
                continue;
            }

            // 조회된 슬롯이 있다면 dto 조립
            RecommendSlotsByProfileResponseDto.SlotDto slotDto = RecommendSlotsByProfileResponseDto.SlotDto.builder()
                    .slotId(slot.getUuid())
                    .name(slot.getName())
                    .initialBudget(recommendedSlotDto.getInitialBudget())
                    .build();

            recommendedSlotDtos.add(slotDto);
        }

        // dto 조립
        RecommendSlotsByProfileResponseDto recommendSlotsByProfileResponseDto = RecommendSlotsByProfileResponseDto.builder()
                .success(true)
                .message("[SlotService - 028] 슬롯 추천 성공")
                .data(RecommendSlotsByProfileResponseDto.Data.builder().bank(bankDto).account(accountDto).recommededSlots(recommendedSlotDtos).build())
                .build();

        // 응답
        return recommendSlotsByProfileResponseDto;
    }

    // accountSlot을 삭제하고 예산, 지출금액, 거래내역을 미분류 슬롯으로 이동 (기존 accountSlot rank--)
    private void removeIntoUncategorized(String accountUuid, AccountSlot accountSlot) {
        AccountSlot uncategorizedAccountSlot = accountSlotRepository.findUncategorizedAccountSlot(accountUuid).orElseThrow(() -> new AppException(ErrorCode.MISSING_UNCATEGORIZED_SLOT, "SlotService - 000"));
        if(uncategorizedAccountSlot.getId().equals(accountSlot.getId())) { // 미분류 슬롯은 옮길 곳이 없고 거래 동기화에도 필요해서 지우지 않음
            throw new AppException(ErrorCode.BAD_REQUEST, "SlotService - 000");
        }
        uncategorizedAccountSlot.increaseBudget(accountSlot.getCurrentBudget());
        uncategorizedAccountSlot.increaseSpent(accountSlot.getSpent());
        uncategorizedAccountSlot.updateIsBudgetExceeded(uncategorizedAccountSlot.getSpent() > uncategorizedAccountSlot.getCurrentBudget());
        transactionRepository.moveAll(accountSlot, uncategorizedAccountSlot);

        slotRepository.decreaseRank(accountSlot.getSlot().getId());
        accountSlotRepository.delete(accountSlot);
    }

    // 경로의 계좌에 속하지 않은 슬롯이나 거래면 400 응답
    // 다른 계좌의 행은 이 계좌의 잠금으로 보호되지 않으므로, 바꾸는 작업에서는 권한뿐 아니라 교착을 막기 위해서도 필요함
    private static void checkSameAccount(Account account, Account owner, String location) {
        if(!account.getId().equals(owner.getId())) {
            throw new AppException(ErrorCode.BAD_REQUEST, location);
        }
    }

    // 응답에 쓸 은행 정보까지 함께 조회 (트랜잭션 밖에서는 지연 로딩이 되지 않음)
    private Account findAccountWithBank(String accountUuid) {
        Account account = accountRepository.findByUuid(accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 021]"));
        Hibernate.initialize(account.getBank());
        return account;
    }

    // 짧은 읽기 트랜잭션으로 조회
    // open-in-view가 켜져 있으면 요청 스레드에서 빌린 커넥션은 트랜잭션이 끝나도 응답할 때까지 반납되지 않아서 다른 스레드에서 조회함
    private <T> T readInTransaction(Supplier<T> query) {
        TransactionTemplate readOnlyTransaction = new TransactionTemplate(transactionManager);
        readOnlyTransaction.setReadOnly(true);
        return Mono.fromCallable(() -> readOnlyTransaction.execute(status -> query.get()))
                .subscribeOn(Schedulers.boundedElastic())
                .block();
    }

    // 5-2-1에서 ChatGPT 호출할 때 쓸 메서드
    private ChatGPTResponseDto callGPT(ChatGPTRequestDto body) {
        return callChatCompletions(gptWebClient, body);
    }

    // 5-2-1에서 ChatGPT 호출할 때 쓸 메서드
    private ChatGPTResponseDto callGMS(ChatGPTRequestDto body) {
        return callChatCompletions(ssafyGmsWebClient, body);
    }

    private ChatGPTResponseDto callChatCompletions(WebClient webClient, ChatGPTRequestDto body) {
        return webClient.post()
                .uri("/chat/completions")
                .bodyValue(body)
                .retrieve()
                .bodyToMono(ChatGPTResponseDto.class)
                .timeout(gptTimeout)
                .onErrorMap(TimeoutException.class, e -> new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "[SlotService - 026] GPT 응답 시간 초과"))
                .block();
    }

    // 5-2-2
    public AddSlotListResponseDto addSlots(Long userId, String accountUuid, List<AddSlotListRequestDto.SlotDto> requestSlotDtos) {

        // 이 사용자의 이 계좌를 먼저 잠그기 (없거나 남의 계좌면 404. 같은 계좌의 슬롯과 거래를 바꾸는 작업을 차례로 처리하기 위해)
        Account account = accountRepository.findByUserIdAndUuidForUpdate(userId, accountUuid).orElseThrow(() -> new AppException(ErrorCode.ACCOUNT_NOT_FOUND, "SlotService - 030"));

        // user 조회 (없으면 404)
        User user = userRepository.findById(userId).orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND, "SlotService - 029"));

        // 슬롯 중복검사하기 위해서 미리 이 계좌에 등록돼있는 슬롯 UUID Set 만들어두기
        Set<String> existingSlotUuids = accountSlotRepository.findSlotUuidsByAccountUuid(accountUuid);

        // slotDto 돌면서 존재 안하는 slotUuid 있으면 404
        // 추가하려는 슬롯의 initialBudget합을 저장할 변수와 응답할 때 쓸 SlotDtoList 미리 만들어두기 (initialBudget 누적합이 기존 미분류 슬롯 잔액을 넘으면 안됨)
        Long initialBudgetSum = 0L;
        List<AddSlotListResponseDto.SlotDto> responseSlotDtos = new ArrayList<>();
        List<AccountSlot> newAccountSlots = new ArrayList<>();
        for(AddSlotListRequestDto.SlotDto requestSlotDto : requestSlotDtos){

            // 이미 있는 slot 추가하려고 할때 409 (위에서 만들어둔 existingAccountSlotUuids 활용)
            if(existingSlotUuids.contains(requestSlotDto.getSlotId())) {
                throw new AppException(ErrorCode.CONFLICT, "SlotService - 032");
            }

            // initialBudgetSum에 누적합
            initialBudgetSum += requestSlotDto.getInitialBudget();

            // slot 조회 (없으면 404)
            Slot slot = slotRepository.findByUuid(requestSlotDto.getSlotId()).orElseThrow(() -> new AppException(ErrorCode.SLOT_NOT_FOUND, "[SlotService - 033]"));

            // AccountSlot 객체 만들기
            AccountSlot accountSlot = AccountSlot.builder()
                    .account(account)
                    .slot(slot)
                    .isCustom(requestSlotDto.isCustom())
                    .customName(requestSlotDto.getCustomName())
                    .initialBudget(requestSlotDto.getInitialBudget())
                    .currentBudget(requestSlotDto.getInitialBudget())
                    .build();

            newAccountSlots.add(accountSlot);

            // dto 조립
            // dto > data > slots
            AddSlotListResponseDto.SlotDto responseSlotDto = AddSlotListResponseDto.SlotDto.builder()
                    .accountSlotId(accountSlot.getUuid())
                    .name(slot.getName())
                    .isSaving(slot.isSaving())
                    .isCustom(requestSlotDto.isCustom())
                    .customName(requestSlotDto.getCustomName())
                    .initialBudget(requestSlotDto.getInitialBudget())
                    .build();

            responseSlotDtos.add(responseSlotDto);
        }

        // DB에 저장 (외래 키 검사가 slot 행을 잠그는 순서를 다른 요청과 맞추기 위해 slot id 순서로)
        newAccountSlots.sort(Comparator.comparing(accountSlot -> accountSlot.getSlot().getId()));
        accountSlotRepository.saveAll(newAccountSlots); // 추가요청받은 슬롯 리스트 추가 완료

        // initialBudgetSum > 미분류 슬롯 잔액인지 검사
        // 일단 미분류 슬롯 찾기
        Slot uncategorizedSlot = slotRepository.findById(0L).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "SlotService - 034"));
        AccountSlot uncategorizedAccountSlot = accountSlotRepository.findByAccountAndSlot(account, uncategorizedSlot).orElseThrow(() -> new AppException(ErrorCode.MISSING_UNCATEGORIZED_SLOT, "SlotService - 035"));
        if(initialBudgetSum > uncategorizedAccountSlot.getCurrentBudget() - uncategorizedAccountSlot.getSpent()) {
            throw new AppException(ErrorCode.ALLOCATABLE_BUDGET_EXCEEDED, "SlotService - 034");
        }

        // dto 조립
        AddSlotListResponseDto addSlotListResponseDto = AddSlotListResponseDto.builder()
                .success(true)
                .message("[SlotService - 035] 슬롯 추가 성공")
                .data(AddSlotListResponseDto.Data.builder().slots(responseSlotDtos).build())
                .build();

        // 응답
        return addSlotListResponseDto;
    }

    // 5-2-3
    public ModifyAccountSlotListResponseDto modifyAccountSlots(Long userId, String accountUuid, List<ModifyAccountSlotListRequestDto.SlotDto> slotDtos) {

        // 이 사용자의 이 계좌를 먼저 잠그기 (없거나 남의 계좌면 404. 같은 계좌의 슬롯과 거래를 바꾸는 작업을 차례로 처리하기 위해)
        Account account = accountRepository.findByUserIdAndUuidForUpdate(userId, accountUuid).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "[SlotService - 036]"));

        // 이 account의 accountSlot 리스트
        List<AccountSlot> accountsSlots = account.getAccountSlots();

        // 원래 쓰던 슬롯인지 검사하가 위해서 기존 슬롯들의 Uuid Set 미리 만들어두기
        Set<String> existingSlotUuids = accountSlotRepository.findSlotUuidsByAccountUuid(accountUuid);

        // 미분류 슬롯은 계좌에 하나만 있어야 하므로, 이미 있으면 새로 만들지 않고 그대로 씀
        Optional<AccountSlot> existingUncategorizedAccountSlot = accountSlotRepository.findUncategorizedAccountSlot(accountUuid);

        Long budgetLimit = 0L; // 할당가능예산 (상황에 따라 측정 로직은 다름)
        Long budgetAmount = 0L; // initialBudget의 총합
        Long increaseBudgetAmount = 0L; // 늘린 budget의 총합
        List<ModifyAccountSlotListResponseDto.SlotDto> responseSlotDtos = new ArrayList<>(); // 응답 DTO > data

        // 요청받은 슬롯 조회 (없으면 404)
        Map<String, Slot> slots = new HashMap<>();
        for(ModifyAccountSlotListRequestDto.SlotDto slotDto : slotDtos) {
            slots.put(slotDto.getSlotId(), slotRepository.findByUuid(slotDto.getSlotId()).orElseThrow(() -> new AppException(ErrorCode.SLOT_NOT_FOUND, "SlotService - 037")));
        }

        // 슬롯 사용할 거니까 rank++
        // AccountSlot을 먼저 저장하면 외래 키 검사로 slot 행에 공유 잠금이 걸린 뒤 배타 잠금으로 바뀌면서 다른 사용자와 교착될 수 있어서, 저장하기 전에 id 순서로 올림
        slotDtos.stream()
                .map(slotDto -> slots.get(slotDto.getSlotId()).getId())
                .sorted()
                .forEach(slotRepository::increaseRank);

        if(accountsSlots.size() == 0) { // 최초 슬롯리스트 등록이라면...

            budgetLimit = account.getBalance(); // 할당가능 예산이 계좌잔액이 됨

            for(ModifyAccountSlotListRequestDto.SlotDto slotDto : slotDtos) {

                budgetAmount += slotDto.getInitialBudget(); // 할당 예산 누적합

                Slot slot = slots.get(slotDto.getSlotId());
                AccountSlot accountSlot = AccountSlot.builder() // AccountSlot 객체 만들고 저장
                        .account(account)
                        .slot(slot)
                        .initialBudget(slotDto.getInitialBudget())
                        .currentBudget(slotDto.getInitialBudget())
                        .isCustom(slotDto.isCustom())
                        .customName(slotDto.getCustomName())
                        .build();

                accountSlotRepository.save(accountSlot);

                // 응답 DTO
                ModifyAccountSlotListResponseDto.SlotDto responseSlotDto = ModifyAccountSlotListResponseDto.SlotDto.builder()
                        .accountSlotId(accountSlot.getUuid())
                        .name(slot.getName())
                        .isSaving(slot.isSaving())
                        .isCustom(slotDto.isCustom())
                        .customName(slotDto.getCustomName())
                        .initialBudget(slotDto.getInitialBudget())
                        .build();

                responseSlotDtos.add(responseSlotDto);
            }

            // 할당 예산 총액 > 계좌 잔액 인지 검사
            if(budgetAmount > budgetLimit) {
                throw new AppException(ErrorCode.THRIFT_BUDGET_EXCEEDED, "SlotService - 039");
            }

        } else { // 기준일이라면

            // budgetLimit 구하기
            List<AccountSlot> accountSlots = accountSlotRepository.findByAccount(account);
            for(AccountSlot accountSlot : accountSlots) {
                if(accountSlot.getCurrentBudget() > accountSlot.getSpent()) {
                    budgetLimit += (accountSlot.getCurrentBudget() - accountSlot.getSpent());
                }
            }

            // AccountSlot 객체들 만들어서 저장하기
            for(ModifyAccountSlotListRequestDto.SlotDto slotDto : slotDtos) {
                Slot slot = slots.get(slotDto.getSlotId());
                if(existingSlotUuids.contains(slot.getUuid())) { // 만약 기존에 있던 슬롯인데 기존의 currentBudget보다 예산을 늘린다면 예산을 늘린다고 판단하고 추가예산 총합계산
                    AccountSlot existingAccountSlot = accountSlotRepository.findByAccountAndSlot(account, slot).orElseThrow(() -> new AppException(ErrorCode.ACCOUNT_SLOT_NOT_FOUND, "SlotService - 037"));
                    if(slotDto.getInitialBudget() > existingAccountSlot.getCurrentBudget()) { // 이러면 예산 늘리려는 슬롯인 것
                        increaseBudgetAmount += (slotDto.getInitialBudget() - existingAccountSlot.getCurrentBudget()); // 늘리려는 예산 총합에 누적
                    }
                }

                AccountSlot accountSlot;
                if(slot.getId() == 0L && existingUncategorizedAccountSlot.isPresent()) {
                    accountSlot = existingUncategorizedAccountSlot.get();
                } else {
                    accountSlot = accountSlotRepository.save(AccountSlot.builder()
                            .account(account)
                            .slot(slot)
                            .initialBudget(slotDto.getInitialBudget())
                            .currentBudget(slotDto.getInitialBudget())
                            .isCustom(slotDto.isCustom())
                            .customName(slotDto.getCustomName())
                            .build());
                }

                budgetAmount += slotDto.getInitialBudget();

                // 응답 DTO
                ModifyAccountSlotListResponseDto.SlotDto responseSlotDto = ModifyAccountSlotListResponseDto.SlotDto.builder()
                        .accountSlotId(accountSlot.getUuid())
                        .name(slot.getName())
                        .isSaving(slot.isSaving())
                        .isCustom(slotDto.isCustom())
                        .customName(slotDto.getCustomName())
                        .initialBudget(slotDto.getInitialBudget())
                        .build();

                responseSlotDtos.add(responseSlotDto);
            }

            // 예산 늘어난 금액 > 지난달 절약금액 검사
            if(increaseBudgetAmount > budgetLimit) {
                throw new AppException(ErrorCode.THRIFT_BUDGET_EXCEEDED, "SlotService - 039");
            }
        }

        // 미분류 슬롯이 없었으면 만들어주기 (사용자가 일부러 선택하지 X)
        if(existingUncategorizedAccountSlot.isEmpty()) {
            Long remainingBudget = account.getBalance() - budgetAmount;
            Slot uncategorizedSlot = slotRepository.findById(0L).orElseThrow(() -> new AppException(ErrorCode.SLOT_NOT_FOUND, "SlotService - 037"));
            Optional<AccountSlot> requested = accountSlotRepository.findUncategorizedAccountSlot(accountUuid);
            if(requested.isPresent()) { // 이번 요청에 미분류가 들어 있었으면 남은 금액을 거기에 더하기
                requested.get().increaseBudget(remainingBudget);
            } else {
                accountSlotRepository.save(AccountSlot.builder()
                        .account(account)
                        .slot(uncategorizedSlot)
                        .initialBudget(remainingBudget)
                        .currentBudget(remainingBudget)
                        .isCustom(false)
                        .customName(null)
                        .build());
            }
        }

        // dto 조립
        ModifyAccountSlotListResponseDto modifyAccountSlotResponseDto = ModifyAccountSlotListResponseDto.builder()
                .success(true)
                .message("[SlotService - 040] 다음달 슬롯 리스트 등록 성공")
                .data(ModifyAccountSlotListResponseDto.Data.builder().slots(responseSlotDtos).build())
                .build();

        // 응답
        return modifyAccountSlotResponseDto;
    }
}
