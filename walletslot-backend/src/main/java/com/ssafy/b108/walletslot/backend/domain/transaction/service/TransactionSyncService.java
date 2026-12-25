package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssafy.b108.walletslot.backend.common.dto.Header;
import com.ssafy.b108.walletslot.backend.common.util.AESUtil;
import com.ssafy.b108.walletslot.backend.common.util.LocalDateTimeFormatter;
import com.ssafy.b108.walletslot.backend.common.util.RandomNumberGenerator;
import com.ssafy.b108.walletslot.backend.domain.account.dto.AccountSyncTarget;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.ChatGPTRequestDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.ChatGPTResponseDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.SSAFYGetAccountBalanceResponseDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.dto.external.SSAFYGetTransactionListResponseDto;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.TransactionSyncWriter.PendingPush;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.TransactionSyncWriter.RecommendationRequest;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import com.ssafy.b108.walletslot.backend.infrastructure.fcm.service.FcmService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.crypto.SecretKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 전체 계좌의 새 거래를 금융망에서 가져와 반영한다.
 * <p>
 * 계좌를 최대 {@code transaction-sync.concurrency}개까지 동시에 처리하고, 계좌 하나의 실패는 그 계좌에서 끝낸다.
 * 금융망과 GPT는 트랜잭션 밖에서 부르고, DB 작업은 {@link TransactionSyncWriter}가 계좌 단위의 짧은 트랜잭션으로 한다.
 */
@Slf4j
@Service
public class TransactionSyncService {

    // Field
    private static final Duration GPT_TIMEOUT = Duration.ofSeconds(60);

    private final TransactionSyncWriter transactionSyncWriter;
    private final FcmService fcmService;
    private final WebClient ssafyFinanceWebClient;
    private final WebClient gptWebClient;
    private final SecretKey encryptionKey;
    private final String ssafyFinanceApiKey;
    private final int concurrency;
    private final Duration bankTimeout;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private volatile String lastSyncedDate = "20250927";

    // 실패한 계좌는 lastSyncedDate가 넘어가도 실패했을 때의 시작일부터 다시 조회해야 거래를 빠뜨리지 않는다
    private final Map<Long, String> retryStartDates = new ConcurrentHashMap<>();

    public TransactionSyncService(
            TransactionSyncWriter transactionSyncWriter,
            FcmService fcmService,
            @Qualifier("ssafyFinanceWebClient") WebClient ssafyFinanceWebClient,
            @Qualifier("gptWebClient") WebClient gptWebClient,
            SecretKey encryptionKey,
            @Value("${api.ssafy.finance.apiKey}") String ssafyFinanceApiKey,
            @Value("${transaction-sync.concurrency:8}") int concurrency,
            @Value("${transaction-sync.bank-timeout:10s}") Duration bankTimeout
    ) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("transaction-sync.concurrency는 1 이상이어야 합니다: " + concurrency);
        }
        this.transactionSyncWriter = transactionSyncWriter;
        this.fcmService = fcmService;
        this.ssafyFinanceWebClient = ssafyFinanceWebClient;
        this.gptWebClient = gptWebClient;
        this.encryptionKey = encryptionKey;
        this.ssafyFinanceApiKey = ssafyFinanceApiKey;
        this.concurrency = concurrency;
        this.bankTimeout = bankTimeout;
    }

    // Method
    /**
     * 모든 계좌의 처리가 끝날 때까지 기다린다. 그래야 인스턴스가 하나일 때 fixedDelay가 다음 동기화와 겹치지 않게 막아 준다.
     */
    public void syncAll() {
        String today = LocalDateTimeFormatter.formatter().get("date");

        Flux.fromIterable(transactionSyncWriter.findSyncTargets())
                .flatMap(target -> syncAccount(target, today), concurrency)
                .blockLast();

        lastSyncedDate = today;
    }

    private Mono<Void> syncAccount(AccountSyncTarget target, String today) {
        String startDate = retryStartDates.getOrDefault(target.accountId(), lastSyncedDate);

        return fetchTransactions(target, startDate, today)
                .publishOn(Schedulers.boundedElastic()) // 여기부터는 DB와 GPT를 기다리는 블로킹 작업이다
                .doOnNext(transactions -> {
                    applyNewTransactions(target, transactions);
                    retryStartDates.remove(target.accountId());
                })
                .then()
                .onErrorResume(error -> {
                    retryStartDates.putIfAbsent(target.accountId(), startDate);
                    log.warn("[TransactionSyncService] 계좌 동기화 실패 accountId={}", target.accountId(), error);
                    return Mono.empty();
                });
    }

    private void applyNewTransactions(AccountSyncTarget target, List<SSAFYGetTransactionListResponseDto.Transaction> transactions) {
        List<SSAFYGetTransactionListResponseDto.Transaction> newTransactions = findNewTransactions(target, transactions);
        if (newTransactions.isEmpty()) {
            return;
        }

        Map<String, String> recommendedSlotNames = recommendSlots(target.accountId(), newTransactions);
        Long balance = fetchBalance(target);

        List<PendingPush> pushes = transactionSyncWriter.apply(target.accountId(), newTransactions, recommendedSlotNames, balance);
        sendPushes(target.userId(), pushes);
    }

    /** 앞에서 고른 거래보다 고유번호가 큰 거래만 새 거래로 본다. */
    private static List<SSAFYGetTransactionListResponseDto.Transaction> findNewTransactions(
            AccountSyncTarget target, List<SSAFYGetTransactionListResponseDto.Transaction> transactions) {
        List<SSAFYGetTransactionListResponseDto.Transaction> newTransactions = new ArrayList<>();
        long lastUniqueNo = target.lastSyncedTransactionUniqueNo();
        for (SSAFYGetTransactionListResponseDto.Transaction transaction : transactions) {
            if (transaction.getTransactionUniqueNo() > lastUniqueNo) {
                lastUniqueNo = transaction.getTransactionUniqueNo();
                newTransactions.add(transaction);
            }
        }
        return newTransactions;
    }

    /**
     * SSAFY 금융 API >>>>> 2.4.12 계좌 거래내역 조회
     */
    private Mono<List<SSAFYGetTransactionListResponseDto.Transaction>> fetchTransactions(AccountSyncTarget target, String startDate, String endDate) {
        return Mono.defer(() -> {
            Map<String, Object> body = bankRequestBody("inquireTransactionHistoryList", target);
            body.put("startDate", startDate);
            body.put("endDate", endDate);
            body.put("transactionType", "A");
            body.put("orderByType", "ASC");

            return callBank("inquireTransactionHistoryList", body, SSAFYGetTransactionListResponseDto.class)
                    .map(response -> response.getREC().getList());
        });
    }

    private Long fetchBalance(AccountSyncTarget target) {
        String apiName = "inquireDemandDepositAccountBalance";
        return callBank(apiName, bankRequestBody(apiName, target), SSAFYGetAccountBalanceResponseDto.class)
                .map(response -> response.getREC().getAccountBalance())
                .block();
    }

    private <T> Mono<T> callBank(String apiName, Map<String, Object> body, Class<T> responseType) {
        return ssafyFinanceWebClient.post()
                .uri("/ssafy/api/v1/edu/demandDeposit/" + apiName)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(responseType)
                .timeout(bankTimeout)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException(apiName + " 응답 본문이 비어 있음")));
    }

    private Map<String, Object> bankRequestBody(String apiName, AccountSyncTarget target) {
        Map<String, String> formattedDateTime = LocalDateTimeFormatter.formatter();
        Header header = Header.builder()
                .apiName(apiName)
                .transmissionDate(formattedDateTime.get("date"))
                .transmissionTime(formattedDateTime.get("time"))
                .apiServiceCode(apiName)
                .institutionTransactionUniqueNo(formattedDateTime.get("date") + formattedDateTime.get("time") + RandomNumberGenerator.generateRandomNumber())
                .apiKey(ssafyFinanceApiKey)
                .userKey(target.userKey())
                .build();

        Map<String, Object> body = new HashMap<>();
        body.put("Header", header);
        try {
            body.put("accountNo", AESUtil.decrypt(target.encryptedAccountNo(), encryptionKey));
        } catch (Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "TransactionSyncService - 001");
        }
        return body;
    }

    /**
     * 우리 DB의 매핑으로 처리할 수 없는 가맹점마다 GPT에게 슬롯 이름을 추천받는다. (가맹점 이름 -> 슬롯 이름)
     */
    private Map<String, String> recommendSlots(Long accountId, List<SSAFYGetTransactionListResponseDto.Transaction> newTransactions) {
        RecommendationRequest request = transactionSyncWriter.findMerchantsToRecommend(accountId, newTransactions);

        Map<String, String> recommendedSlotNames = new HashMap<>();
        for (String merchantName : request.merchantNames()) {
            recommendedSlotNames.put(merchantName, recommendSlotFromGPT(merchantName, request.accountSlots()));
        }
        return recommendedSlotNames;
    }

    /**
     * ChatGPT API 연결해서 단건 결제처에 대하여 슬롯 추천받는 메서드
     */
    private String recommendSlotFromGPT(String merchantName, List<ChatGPTRequestDto.AccountSlotDto> accountSlots) {
        List<ChatGPTRequestDto.Message> messages = new ArrayList<>();

        ChatGPTRequestDto.Message message1 = ChatGPTRequestDto.Message.builder()
                .role("developer")
                .content("""
                        너는 대한민국의 어느 가맹점 이름을 보고 이게 어느 업종일지 추측하는 엔진 역할을 해.
                        나는 우리 서비스에서 제공하는 슬롯 리스트를 JSON 형태로 제공할거야. 거래처가 어느 업종일지는 이 슬롯 리스트 중에서 가장 가까워 보이는 걸로 추측해주면 돼. 절대 이 슬롯 리스트에 없는 업종으로 추측하면 안돼. 꼭 이 슬롯 리스트 중에서 가장 적절해 보이는 걸로 골라야 해.
                        """)
                .build();
        messages.add(message1);

        // gpt한테 보내기 위해 슬롯 목록을 json으로 직렬화
        String accountSlotsData;
        try {
            accountSlotsData = objectMapper.writeValueAsString(accountSlots);
        } catch (JsonProcessingException e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "TransactionSyncService - 002");
        }

        // user 프롬프트 만들기
        String userPrompt = String.format("""
        [요구사항]
        1. 내가 제공한 가맹점 이름은 대한민국에 있는 한 가맹점의 이름이야.
        2. 이 가맹점이 내가 제공한 슬롯 리스트 중 어디에 가장 적절한지 딱 1개만 추천해줘.
        3. 답변은 인사말이나 다른 말 절대 덧붙이지 말고 딱 내가 보여준 반환 데이터 예시처럼 JSON 형태로만 해.
        4. 참고로, 나는 핀테크 서비스를 운영 중이야. 우리는 사용자가 마이데이터로 계좌를 연동하면, 해당 계좌에서 결제가 발생하면 그걸 감지해서 해당 결제의 결제처에 가장 적절한 슬롯에서 그 지출금액을 차감시켜주는 기능을 구현하고 있어. 우리가 미리 준비해둔 가맹점 DB에 존재하는 가맹점이면 거기에서 매핑되는 슬롯에서 금액을 차감시켜 주는데, 없는 가맹점이라면 ChatGPT에게 추천받아서 그걸 사용자에게 추천할거야.
        
        [입력 데이터]
        "merchantName" : %s,
        
        [슬롯 리스트]
        "slots": "%s"
        
        [반환 데이터 예시]
        {
            "recommendedSlot": {
                "name": "식비"
            }
        }
        """,
                merchantName, accountSlotsData
        );

        ChatGPTRequestDto.Message message2 = ChatGPTRequestDto.Message.builder()
                .role("user")
                .content(userPrompt)
                .build();
        messages.add(message2);

        ChatGPTRequestDto body = ChatGPTRequestDto.builder()
                .model("gpt-5-nano")
                .messages(messages)
                .build();

        ChatGPTResponseDto response = gptWebClient.post()
                .uri("/chat/completions")
                .bodyValue(body)
                .retrieve()
                .bodyToMono(ChatGPTResponseDto.class)
                .block(GPT_TIMEOUT);

        // gpt로부터 받은 응답 역직렬화
        try {
            JsonNode node = objectMapper.readTree(response.getChoices().get(0).getMessage().getContent());
            return objectMapper.treeToValue(node.get("recommendedSlot"), ChatGPTResponseDto.RecommendedSlotDto.class).getName();
        } catch (Exception e) {
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "TransactionSyncService - 003");
        }
    }

    /**
     * 푸시는 커밋된 알림에 대해서만 보내고, 실패해도 저장된 거래를 되돌리지 않는다.
     * 다시 보내지 않으므로 전달은 최대 한 번이다. 실패하거나 그 사이 서버가 꺼지면 미발송 알림으로 남는다.
     * 전송 완료는 기다리지 않는다. 그래서 결과 저장은 동시 실행 상한 밖에서 커넥션을 짧게 쓴다.
     */
    private void sendPushes(Long userId, List<PendingPush> pushes) {
        try {
            String token = transactionSyncWriter.findPushToken(userId).orElse(null);
            if (token == null) {
                log.warn("[TransactionSyncService] 푸시 토큰이 없어 알림을 저장만 함 userId={}", userId);
                return;
            }
            for (PendingPush push : pushes) {
                fcmService.sendMessage(token, push.title(), push.body())
                        .thenReturn(true)
                        .onErrorResume(error -> {
                            log.warn("[TransactionSyncService] 푸시 발송 실패 notificationId={}", push.notificationId(), error);
                            return Mono.just(false);
                        })
                        .publishOn(Schedulers.boundedElastic())
                        .subscribe(
                                delivered -> transactionSyncWriter.recordDelivery(push.notificationId(), delivered),
                                error -> log.warn("[TransactionSyncService] 푸시 결과 저장 실패 notificationId={}", push.notificationId(), error));
            }
        } catch (RuntimeException e) {
            log.warn("[TransactionSyncService] 푸시 준비 실패 userId={}", userId, e);
        }
    }
}
