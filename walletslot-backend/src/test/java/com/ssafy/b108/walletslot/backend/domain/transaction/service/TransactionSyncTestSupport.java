package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssafy.b108.walletslot.backend.common.util.AESUtil;
import com.ssafy.b108.walletslot.backend.config.web.WebClientConfig;
import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.account.repository.AccountRepository;
import com.ssafy.b108.walletslot.backend.domain.bank.entity.Bank;
import com.ssafy.b108.walletslot.backend.domain.bank.repository.BankRepository;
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
import com.ssafy.b108.walletslot.backend.domain.transaction.entity.Transaction;
import com.ssafy.b108.walletslot.backend.domain.transaction.repository.TransactionRepository;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import com.ssafy.b108.walletslot.backend.domain.user.repository.UserRepository;
import com.ssafy.b108.walletslot.backend.infrastructure.fcm.service.FcmService;
import com.ssafy.b108.walletslot.backend.infrastructure.fcm.util.GoogleAccessTokenUtil;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;
import org.springframework.http.client.support.HttpRequestWrapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import javax.crypto.SecretKey;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 거래 동기화 테스트의 공통 바탕. 전체 컨텍스트 대신 JPA 부분만 띄우고 H2 메모리 DB와 가짜 외부 서버를 쓴다.
 * 테스트마다 컨텍스트와 DB를 새로 만든다(동기화 시작일이 빈의 필드에 남기 때문).
 */
@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create",
        "spring.jpa.show-sql=false",
        "api.ssafy.finance.apiKey=test",
        "api.ssafy.gms.key=test",
        "api.haeji.openai.key=test",
        "fcm.server.project-id=test"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Import(TransactionSyncTestSupport.Config.class)
abstract class TransactionSyncTestSupport {

    static final FakeExternalServer SERVER = new FakeExternalServer();

    /** 커넥션 하나를 빌려 쓴 가장 긴 시간(ms). 트랜잭션이 얼마나 길게 열려 있었는지 본다. */
    static final AtomicLong MAX_CONNECTION_USAGE_MILLIS = new AtomicLong();

    @DynamicPropertySource
    static void externalUrls(DynamicPropertyRegistry registry) {
        registry.add("api.ssafy.finance.baseUrl", SERVER::url);
        registry.add("fcm.server.service-account-json-path", TransactionSyncTestSupport::writeFakeServiceAccount);
    }

    private static final String FAKE_PRIVATE_KEY = generatePrivateKey();

    private static String generatePrivateKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 실행할 때 만든 가짜 키와 가짜 토큰 발급 주소를 담은 서비스 계정 파일을 테스트 클래스패스에 쓴다.
     * 덕분에 운영 코드의 GoogleAccessTokenUtil을 그대로 돌리면서 구글은 부르지 않는다.
     */
    private static String writeFakeServiceAccount() {
        try {
            Path classpathRoot = Path.of(TransactionSyncTestSupport.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            Path file = Files.createTempFile(classpathRoot, "fake-service-account-", ".json");
            file.toFile().deleteOnExit();
            String privateKey = "-----BEGIN PRIVATE KEY-----\n" + FAKE_PRIVATE_KEY + "\n-----END PRIVATE KEY-----\n";
            new ObjectMapper().writeValue(file.toFile(), Map.of(
                    "type", "service_account",
                    "project_id", "test",
                    "private_key_id", "test",
                    "private_key", privateKey,
                    "client_email", "test@example.invalid",
                    "client_id", "test",
                    "token_uri", SERVER.url() + FakeExternalServer.TOKEN));
            return file.getFileName().toString();
        } catch (IOException | URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestConfiguration
    @ComponentScan(basePackageClasses = TransactionService.class)
    @Import({WebClientConfig.class, FcmService.class, GoogleAccessTokenUtil.class})
    static class Config {

        /** 주소가 코드에 박혀 있는 금융망 호출을 가짜 서버로 돌린다. 그 밖의 주소로는 나가지 않게 막는다. */
        @Bean
        RestTemplate restTemplate() {
            RestTemplate restTemplate = new RestTemplate();
            restTemplate.getInterceptors().add((request, body, execution) -> {
                String url = request.getURI().toString();
                String bank = "https://finopenapi.ssafy.io";
                if (!url.startsWith(bank)) {
                    throw new IllegalStateException("테스트에서 부르면 안 되는 주소: " + url);
                }
                URI fake = URI.create(SERVER.url() + url.substring(bank.length()));
                return execution.execute(new HttpRequestWrapper(request) {
                    @Override
                    public URI getURI() {
                        return fake;
                    }
                }, body);
            });
            return restTemplate;
        }

        @Bean
        SecretKey encryptionKey() throws Exception {
            return AESUtil.generateKey(128);
        }

        /** 주소가 코드에 박혀 있는 WebClient 빈을 가짜 서버로 돌린다. 나머지 설정은 운영 빈 그대로 쓴다. */
        @Bean
        static BeanPostProcessor redirectToFakeServer() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof WebClient webClient) {
                        return switch (beanName) {
                            case "gptWebClient" -> webClient.mutate().baseUrl(SERVER.url() + "/openai").build();
                            case "fcmWebClient" -> webClient.mutate().baseUrl(SERVER.url() + FakeExternalServer.FCM).build();
                            case "ssafyGmsWebClient" -> webClient.mutate().baseUrl(SERVER.url() + "/gms").build();
                            default -> bean;
                        };
                    }
                    return bean;
                }

                @Override
                public Object postProcessBeforeInitialization(Object bean, String beanName) {
                    if (bean instanceof HikariDataSource dataSource) {
                        dataSource.setMetricsTrackerFactory((poolName, poolStats) -> new IMetricsTracker() {
                            @Override
                            public void recordConnectionUsageMillis(long elapsedBorrowedMillis) {
                                MAX_CONNECTION_USAGE_MILLIS.accumulateAndGet(elapsedBorrowedMillis, Math::max);
                            }
                        });
                    }
                    return bean;
                }
            };
        }
    }

    @Autowired TransactionService transactionService;
    @Autowired UserRepository userRepository;
    @Autowired BankRepository bankRepository;
    @Autowired AccountRepository accountRepository;
    @Autowired SlotRepository slotRepository;
    @Autowired AccountSlotRepository accountSlotRepository;
    @Autowired MerchantSlotDecisionRepository merchantSlotDecisionRepository;
    @Autowired PushEndpointRepository pushEndpointRepository;
    @Autowired NotificationRepository notificationRepository;
    @Autowired TransactionRepository transactionRepository;
    @Autowired SecretKey encryptionKey;
    @Autowired JdbcTemplate jdbcTemplate;

    Bank bank;
    Slot uncategorized;
    Slot food;
    Slot cafe;

    /** 계좌 하나와 그 계좌의 평문 계좌번호, 사용자, 푸시 토큰 */
    record Linked(Long accountId, String accountNo, Long userId, String token) {
    }

    @AfterEach
    void resetServer() {
        SERVER.reset();
    }

    @BeforeEach
    void prepareCommonData() {
        // 운영 DB가 기본값으로 채우는 컬럼들(엔티티에서는 insertable = false)
        jdbcTemplate.execute("ALTER TABLE `user` ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbcTemplate.execute("ALTER TABLE account ALTER COLUMN last_synced_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbcTemplate.execute("ALTER TABLE account_slot ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");

        bank = bankRepository.save(Bank.builder().name("테스트은행").code("999").color("#000000").build());
        // 미분류 슬롯은 id가 0이어야 한다
        jdbcTemplate.update("INSERT INTO slot (id, uuid, name, is_saving, `rank`) VALUES (0, 'uncategorized', '미분류', FALSE, 0)");
        uncategorized = slotRepository.findById(0L).orElseThrow();
        food = slotRepository.save(Slot.builder().name("식비").rank(1).build());
        cafe = slotRepository.save(Slot.builder().name("카페").rank(2).build());
    }

    User createUser(int no) {
        return userRepository.save(User.builder()
                .userKey("user-key-" + no)
                .name("사용자" + no)
                .phoneNumber("0000000" + no)
                .gender(User.Gender.FEMALE)
                .birthDate(LocalDateTime.of(2000, 1, 1, 0, 0))
                .baseDay((short) 1)
                .build());
    }

    void createPushEndpoint(User user, String token) {
        pushEndpointRepository.save(
                PushEndpoint.create(user, "device-" + user.getId(), PushEndpoint.Platform.ANDROID, token, true));
    }

    /** 미분류 슬롯만 있는 계좌를 만든다. */
    Linked createAccount(User user, String accountNo, String token) {
        try {
            Account account = accountRepository.save(Account.builder()
                    .user(user)
                    .bank(bank)
                    .encryptedAccountNo(AESUtil.encrypt(accountNo, encryptionKey))
                    .lastSyncedTransactionUniqueNo(100L)
                    .build());
            addSlot(account.getId(), uncategorized, 0L);
            return new Linked(account.getId(), accountNo, user.getId(), token);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 푸시 토큰이 있는 사용자와 미분류, 식비(예산 100,000원) 슬롯이 있는 계좌를 만든다. */
    Linked createLinkedAccount(int no) {
        User user = createUser(no);
        String token = "device-token-" + no;
        createPushEndpoint(user, token);
        Linked linked = createAccount(user, "account-" + no, token);
        addSlot(linked.accountId(), food, 100_000L);
        return linked;
    }

    void addSlot(Long accountId, Slot slot, long budget) {
        accountSlotRepository.save(AccountSlot.builder()
                .account(accountRepository.getReferenceById(accountId))
                .slot(slot)
                .initialBudget(budget)
                .currentBudget(budget)
                .build());
    }

    void mapMerchant(String merchantName, Slot slot) {
        merchantSlotDecisionRepository.save(MerchantSlotDecision.builder()
                .name_id(merchantName)
                .merchantName(merchantName)
                .slot(slot)
                .slotName(slot.getName())
                .build());
    }

    static FakeExternalServer.BankTransaction withdrawal(long uniqueNo, String merchantName, long amount) {
        return transaction(uniqueNo, "출금", merchantName, amount);
    }

    static FakeExternalServer.BankTransaction transaction(long uniqueNo, String type, String summary, long amount) {
        return new FakeExternalServer.BankTransaction(
                uniqueNo, "20251001", "123456", type, "", amount, 900_000L, summary);
    }

    AccountSlot slotOf(Linked linked, Slot slot) {
        return accountSlotRepository
                .findByAccountAndSlot(accountRepository.getReferenceById(linked.accountId()), slot)
                .orElseThrow();
    }

    List<Notification> notificationsOf(Linked linked) {
        return notificationRepository.findAll().stream()
                .filter(notification -> notification.getUser().getId().equals(linked.userId()))
                .sorted(Comparator.comparing(Notification::getId))
                .toList();
    }

    List<Transaction> transactionsOf(Linked linked) {
        return transactionRepository.findAll().stream()
                .filter(transaction -> transaction.getAccount().getId().equals(linked.accountId()))
                .sorted(Comparator.comparing(Transaction::getUniqueNo))
                .toList();
    }
}
