package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.infrastructure.fcm.service.FcmService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = "fcm.server.push-timeout=500ms")
class PushTimeoutTest extends TransactionSyncTestSupport {

    @Autowired FcmService fcmService;

    @Test
    @DisplayName("푸시 서버가 답하지 않으면 제한 시간 뒤에 실패로 끝난다")
    void pushTimeout() {
        SERVER.delay(FakeExternalServer.FCM, Duration.ofSeconds(3));

        assertThatThrownBy(() -> fcmService.sendMessage("token", "제목", "본문").block())
                .hasCauseInstanceOf(TimeoutException.class);
    }
}
