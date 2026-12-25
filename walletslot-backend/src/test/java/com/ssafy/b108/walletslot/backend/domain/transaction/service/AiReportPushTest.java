package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportBatchService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportBatchServiceImpl;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportNotificationService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportPersistService;
import com.ssafy.b108.walletslot.backend.domain.ai_report.service.AiReportServiceImpl;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.PushEndpoint;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.FakeExternalServer.Push;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 리포트를 만들었다는 푸시가 실제로 나가고, 성공했을 때만 전달됨으로 남는지 본다. */
@Import({AiReportNotificationService.class, AiReportBatchServiceImpl.class, AiReportServiceImpl.class, AiReportPersistService.class})
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
@TestPropertySource(properties =
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.ssafy.b108.walletslot.backend.domain.transaction.service.SqlProbe")
class AiReportPushTest extends TransactionSyncTestSupport {

    @Autowired AiReportNotificationService aiReportNotificationService;
    @Autowired AiReportBatchService aiReportBatchService;

    @Test
    @DisplayName("등록된 기기마다 푸시를 보내고 전달됨으로 기록한다")
    void sendToEveryDevice() {
        Linked linked = createLinkedAccount(1);
        pushEndpointRepository.save(PushEndpoint.create(
                userRepository.findById(linked.userId()).orElseThrow(), "tablet", PushEndpoint.Platform.ANDROID, "tablet-token", true));

        notifyReport(linked);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(SERVER.pushes()).extracting(Push::token).containsExactlyInAnyOrder(linked.token(), "tablet-token");
            assertThat(notificationsOf(linked)).extracting(Notification::getIsDelivered).containsExactly(true);
        });
    }

    @Test
    @DisplayName("푸시가 실패하면 미발송으로 남는다")
    void failedPushIsNotDelivered() {
        Linked linked = createLinkedAccount(1);
        SERVER.failPath(FakeExternalServer.FCM);

        notifyReport(linked);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(SERVER.pushes()).hasSize(1));
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(notificationsOf(linked)).extracting(Notification::getIsDelivered).containsExactly(false));
    }

    @Test
    @DisplayName("매일 배치도 등록된 기기마다 푸시를 보내고, DB 작업은 네트워크 이벤트 루프에서 하지 않는다")
    void batchPush() {
        jdbcTemplate.execute("ALTER TABLE ai_report ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        Linked linked = createLinkedAccount(1);
        pushEndpointRepository.save(PushEndpoint.create(
                userRepository.findById(linked.userId()).orElseThrow(), "tablet", PushEndpoint.Platform.ANDROID, "tablet-token", true));
        SqlProbe.THREADS.clear();

        aiReportBatchService.generateForAllUsersIfDue(LocalDate.of(2025, 10, 1));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(SERVER.pushes()).extracting(Push::token).containsExactlyInAnyOrder(linked.token(), "tablet-token");
            assertThat(notificationsOf(linked)).extracting(Notification::getIsDelivered).containsExactly(true);
        });
        assertThat(SqlProbe.THREADS).isNotEmpty().noneMatch(name -> name.startsWith("reactor-http"));
    }

    private void notifyReport(Linked linked) {
        aiReportNotificationService.notifyReportCreated(linked.userId(), "account", "report",
                LocalDate.of(2025, 9, 1), LocalDate.of(2025, 9, 30));
    }
}
