package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.ai_report.dto.GetAiReportResponseDto;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportBatchService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportBatchServiceImpl;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportNotificationService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportPersistService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportServiceImpl;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** 리포트를 만들 때 요청 하나가 커넥션을 두 개 요구하거나, GPT 응답을 기다리며 커넥션을 쥐고 있지 않은지 본다. */
@Import({AiReportServiceImpl.class, AiReportPersistService.class, AiReportNotificationService.class, AiReportBatchServiceImpl.class})
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
@TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=1000",
        "ai-report.gms-timeout=1500ms"
})
class AiReportConnectionTest extends TransactionSyncTestSupport {

    private static final String GMS = "/gms/chat/completions";
    private static final LocalDate START = LocalDate.of(2025, 9, 1);
    private static final LocalDate END = LocalDate.of(2025, 9, 30);

    @Autowired AiReportService aiReportService;
    @Autowired AiReportBatchService aiReportBatchService;
    @Autowired EntityManagerFactory entityManagerFactory;

    @BeforeEach
    void prepareReportTable() {
        jdbcTemplate.execute("ALTER TABLE ai_report ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
    }

    @Test
    @DisplayName("커넥션 풀이 1개여도 리포트를 만들어 저장하고 알림까지 남긴다")
    void reportWithSingleConnection() {
        Linked linked = createLinkedAccount(1);

        GetAiReportResponseDto report = createReport(linked);

        assertThat(report.getData().getPersist().getId()).isNotNull();
        assertThat(reportCount()).isEqualTo(1);
        assertThat(notificationsOf(linked)).hasSize(1);
    }

    @Test
    @DisplayName("GPT 응답을 기다리는 동안 커넥션을 쥐지 않는다")
    void noConnectionWhileWaitingForGms() {
        Linked linked = createLinkedAccount(1);
        SERVER.delay(GMS, Duration.ofSeconds(1));
        MAX_CONNECTION_USAGE_MILLIS.set(0);

        aiReportService.getReportByPeriod(linked.userId(), uuidOf(linked), START, END, false, false);

        assertThat(MAX_CONNECTION_USAGE_MILLIS.get()).isLessThan(800);
    }

    @Test
    @DisplayName("요청 내내 영속성 컨텍스트를 열어 두는 설정(open-in-view)에서도 GPT를 기다리는 동안 커넥션을 쥐지 않는다")
    void noConnectionWhileWaitingForGmsWithOpenInView() {
        Linked linked = createLinkedAccount(1);
        String accountUuid = uuidOf(linked);
        SERVER.delay(GMS, Duration.ofSeconds(1));
        MAX_CONNECTION_USAGE_MILLIS.set(0);

        EntityManager entityManager = entityManagerFactory.createEntityManager();
        TransactionSynchronizationManager.bindResource(entityManagerFactory, new EntityManagerHolder(entityManager));
        try {
            aiReportService.getReportByPeriod(linked.userId(), accountUuid, START, END, true, true);
        } finally {
            TransactionSynchronizationManager.unbindResource(entityManagerFactory);
            entityManager.close();
        }

        assertThat(MAX_CONNECTION_USAGE_MILLIS.get()).isLessThan(800);
        assertThat(reportCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("GPT가 답하지 않으면 제한 시간 뒤에 자체 문구로 리포트를 만든다")
    void gmsTimeout() {
        Linked linked = createLinkedAccount(1);
        SERVER.delay(GMS, Duration.ofSeconds(6));
        long startedAt = System.nanoTime();

        GetAiReportResponseDto report = createReport(linked);

        // JSON 형식으로 한 번, 일반 형식으로 한 번 부르므로 제한 시간(1.5초)의 두 배까지 걸린다
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(5));
        assertThat(report.getData().getInsights().getAiSummary()).isNotBlank();
        assertThat(reportCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("매일 배치에서 한 사용자의 리포트가 실패해도 다른 사용자의 리포트와 알림은 남는다")
    void batchIsolatesFailure() {
        User withoutSlots = createUser(1);
        accountRepository.save(Account.builder().user(withoutSlots).bank(bank).encryptedAccountNo("unused").build());
        Linked normal = createLinkedAccount(2);

        aiReportBatchService.generateForAllUsersIfDue(LocalDate.of(2025, 10, 1));

        assertThat(reportCount()).isEqualTo(1);
        assertThat(notificationsOf(normal)).hasSize(1);
    }

    private GetAiReportResponseDto createReport(Linked linked) {
        return aiReportService.getReportByPeriod(linked.userId(), uuidOf(linked), START, END, true, true);
    }

    private String uuidOf(Linked linked) {
        return accountRepository.findById(linked.accountId()).orElseThrow().getUuid();
    }

    private Integer reportCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_report", Integer.class);
    }
}
