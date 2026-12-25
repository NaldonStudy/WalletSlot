package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.slot.dto.RecommendSlotsByProfileRequestDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.RecommendSlotsByProfileResponseDto;
import com.ssafy.b108.walletslot.backend.domain.slot.dto.RecommendSlotsResponseDto;
import com.ssafy.b108.walletslot.backend.domain.slot.service.SlotService;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 슬롯 추천이 금융망과 GPT를 기다리는 동안 커넥션을 쥐지 않고, 답이 없으면 제한 시간 뒤에 끝나는지 본다. */
@Import(SlotService.class)
@TestPropertySource(properties = "slot-recommendation.gpt-timeout=1500ms")
class SlotRecommendationTest extends TransactionSyncTestSupport {

    @Autowired SlotService slotService;
    @Autowired EntityManagerFactory entityManagerFactory;

    private Linked linked;
    private String accountUuid;

    @BeforeEach
    void prepareAccount() {
        linked = createLinkedAccount(1);
        accountUuid = accountRepository.findById(linked.accountId()).orElseThrow().getUuid();
    }

    @Test
    @DisplayName("거래내역이나 프로필로 추천받은 슬롯 중 우리 서비스에 있는 것만 돌려준다")
    void recommend() {
        RecommendSlotsResponseDto.Data byHistory = recommendByHistory().getData();
        RecommendSlotsByProfileResponseDto.Data byProfile = recommendByProfile().getData();

        assertThat(byHistory.getRecommededSlots()).singleElement().satisfies(slot -> {
            assertThat(slot.getSlotId()).isEqualTo(food.getUuid());
            assertThat(slot.getInitialBudget()).isEqualTo(300_000);
        });
        assertThat(byHistory.getBank().getName()).isEqualTo(bank.getName());
        assertThat(byHistory.getAccount().getAccountNo()).isEqualTo(linked.accountNo());
        assertThat(byProfile.getRecommededSlots()).singleElement()
                .satisfies(slot -> assertThat(slot.getSlotId()).isEqualTo(food.getUuid()));
        assertThat(byProfile.getBank().getName()).isEqualTo(bank.getName());
        assertThat(byProfile.getAccount().getAccountNo()).isEqualTo(linked.accountNo());
    }

    @Test
    @DisplayName("금융망과 GPT를 기다리는 동안 커넥션을 쥐지 않는다")
    void noConnectionWhileWaiting() {
        SERVER.delay(FakeExternalServer.BALANCE, Duration.ofMillis(700));
        SERVER.delay(FakeExternalServer.GPT, Duration.ofMillis(700));
        MAX_CONNECTION_USAGE_MILLIS.set(0);

        recommendByHistory();
        recommendByProfile();

        assertThat(MAX_CONNECTION_USAGE_MILLIS.get()).isLessThan(500);
    }

    @Test
    @DisplayName("요청 내내 영속성 컨텍스트를 열어 두는 설정(open-in-view)에서도 기다리는 동안 커넥션을 쥐지 않는다")
    void noConnectionWhileWaitingWithOpenInView() {
        SERVER.delay(FakeExternalServer.GPT, Duration.ofSeconds(1));
        MAX_CONNECTION_USAGE_MILLIS.set(0);

        EntityManager entityManager = entityManagerFactory.createEntityManager();
        TransactionSynchronizationManager.bindResource(entityManagerFactory, new EntityManagerHolder(entityManager));
        try {
            recommendByHistory();
            recommendByProfile();
        } finally {
            TransactionSynchronizationManager.unbindResource(entityManagerFactory);
            entityManager.close();
        }

        assertThat(MAX_CONNECTION_USAGE_MILLIS.get()).isLessThan(500);
    }

    @Test
    @DisplayName("GPT가 답하지 않으면 제한 시간 뒤에 오류로 끝난다")
    void gptTimeout() {
        SERVER.delay(FakeExternalServer.GPT, Duration.ofSeconds(5));
        long startedAt = System.nanoTime();

        assertThatThrownBy(this::recommendByHistory).isInstanceOf(AppException.class);
        assertThatThrownBy(this::recommendByProfile).isInstanceOf(AppException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(5));
    }

    private RecommendSlotsResponseDto recommendByHistory() {
        return slotService.recommendSlots(linked.userId(), accountUuid, "20250901", "20250930");
    }

    private RecommendSlotsByProfileResponseDto recommendByProfile() {
        return slotService.recommendSlotsByProfile(linked.userId(), accountUuid, new RecommendSlotsByProfileRequestDto(true, 3_000_000L, true));
    }
}
