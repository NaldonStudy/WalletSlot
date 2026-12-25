package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransactionSyncServiceTest {

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    @DisplayName("동시 실행 수가 1보다 작으면 기동할 때 어떤 설정이 잘못됐는지 알린다")
    void rejectsInvalidConcurrency(int concurrency) {
        assertThatThrownBy(() -> new TransactionSyncService(
                null, null, null, null, null, "test", concurrency, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("transaction-sync.concurrency");
    }
}
