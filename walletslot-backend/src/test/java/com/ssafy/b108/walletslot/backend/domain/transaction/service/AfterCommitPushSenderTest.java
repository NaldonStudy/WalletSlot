package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 커밋된 알림만 푸시로 보내고, 결과를 사실대로 남기는지 본다. */
class AfterCommitPushSenderTest extends TransactionSyncTestSupport {

    @Autowired AfterCommitPushSender afterCommitPushSender;
    @Autowired PlatformTransactionManager transactionManager;

    private Linked linked;

    @BeforeEach
    void prepareAccount() {
        linked = createLinkedAccount(1);
    }

    @Test
    @DisplayName("전송에 성공하면 전달됨으로 남긴다")
    void delivered() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> saveAndSend());

        assertRecorded(true);
    }

    @Test
    @DisplayName("전송에 실패하면 미전달로 남긴다")
    void sendFailure() {
        SERVER.failPath(FakeExternalServer.FCM);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> saveAndSend());

        assertRecorded(false);
    }

    @Test
    @DisplayName("토큰 발급에 실패해도 미전달로 남긴다")
    void tokenFailure() {
        SERVER.failPath(FakeExternalServer.TOKEN);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> saveAndSend());

        assertRecorded(false);
    }

    @Test
    @DisplayName("롤백되면 보내지 않는다")
    void rollback() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            saveAndSend();
            status.setRollbackOnly();
        });

        assertThat(notificationsOf(linked)).isEmpty();
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(SERVER.pushes()).isEmpty());
    }

    @Test
    @DisplayName("트랜잭션 밖에서 부르면 바로 보낸다")
    void withoutTransaction() {
        saveAndSend();

        assertRecorded(true);
    }

    private void saveAndSend() {
        Notification notification = notificationRepository.save(Notification.builder()
                .user(userRepository.getReferenceById(linked.userId()))
                .title("제목").body("본문").type(Notification.Type.BUDGET).build());
        afterCommitPushSender.send(
                pushEndpointRepository.findByUserOrderByIdDesc(userRepository.getReferenceById(linked.userId())), notification);
    }

    /** 결과를 저장할 때 deliveredAt도 채우므로, 그것으로 기록이 끝났는지 안다. */
    private void assertRecorded(boolean delivered) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(notificationsOf(linked)).singleElement().satisfies(notification -> {
                    assertThat(notification.getDeliveredAt()).isNotNull();
                    assertThat(notification.getIsDelivered()).isEqualTo(delivered);
                }));
    }
}
