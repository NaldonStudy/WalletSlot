package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.account.dto.ModifyAccountRequestDto;
import com.ssafy.b108.walletslot.backend.domain.account.service.AccountService;
import com.ssafy.b108.walletslot.backend.global.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 다른 작업이 계좌를 오래 잠그고 있을 때 정해진 시간까지만 기다리고 분명한 오류로 끝나는지 본다.
 * H2는 잠금을 기다리는 동안 조회 제한 시간을 보지 않는다. 그래서 여기서는 제한 시간이 JDBC까지 전달되는 것과,
 * H2 자체의 잠금 대기 시간(1초)이 지났을 때의 처리를 나눠서 확인한다. MySQL에서 5초 뒤에 끊기는지는 확인하지 못한다.
 */
@Import({AccountService.class, LockQueryTimeouts.class})
@TestPropertySource(properties =
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=1000")
class AccountLockWaitTest extends TransactionSyncTestSupport {

    @Autowired AccountService accountService;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired TransactionSyncWriter transactionSyncWriter;

    @Test
    @DisplayName("사용자 요청은 잠금을 얻지 못하면 잠시 후 다시 시도하라는 409로 끝난다")
    void userRequestGivesUp() throws Exception {
        Linked linked = createLinkedAccount(1);
        String accountUuid = uuidOf(linked);

        // 이 패키지를 훑는 컴포넌트 스캔에 걸리지 않도록 메서드 안에 둔다
        @RestController
        class Controller {
            @PostMapping("/alias")
            public void change() {
                accountService.modifyAccount(linked.userId(), accountUuid, new ModifyAccountRequestDto("생활비", null));
            }

            /** MySQL에서 조회 제한 시간이 지나면 나는 예외 */
            @PostMapping("/query-timeout")
            public void queryTimeout() {
                throw new QueryTimeoutException("test");
            }
        }
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new Controller())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        whileLocked(linked, () -> {
            var response = mockMvc.perform(post("/alias")).andReturn().getResponse();

            assertThat(response.getStatus()).isEqualTo(HttpStatus.CONFLICT.value());
            assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("잠시 후 다시 시도");
        });
        assertThat(mockMvc.perform(post("/query-timeout")).andReturn().getResponse().getStatus()).isEqualTo(HttpStatus.CONFLICT.value());

        assertThat(accountRepository.findById(linked.accountId()).orElseThrow().getAlias()).isNull();
    }

    @Test
    @DisplayName("거래 동기화는 잠긴 계좌만 다음 주기로 넘기고 나머지 계좌는 반영한다")
    void syncSkipsLockedAccount() throws Exception {
        Linked locked = createLinkedAccount(1);
        Linked free = createLinkedAccount(2);
        for (Linked linked : List.of(locked, free)) {
            SERVER.setTransactions(linked.accountNo(), List.of(transaction(101, "입금", "회사", 1_000)));
        }

        whileLocked(locked, () -> transactionService.checkTransactions());

        assertThat(transactionsOf(free)).hasSize(1);
        assertThat(transactionsOf(locked)).isEmpty();

        transactionService.checkTransactions();
        assertThat(transactionsOf(locked)).hasSize(1);
    }

    @Test
    @DisplayName("계좌 잠금 조회에는 5초의 조회 제한 시간이 걸린다")
    void lockQueryHasTimeout() {
        Linked linked = createLinkedAccount(1);
        LockQueryTimeouts.SECONDS.clear();

        accountService.modifyAccount(linked.userId(), uuidOf(linked), new ModifyAccountRequestDto("생활비", null));
        transactionSyncWriter.apply(linked.accountId(), List.of(), Map.of(), 0L);

        assertThat(LockQueryTimeouts.SECONDS).containsExactly(5, 5);
    }

    private interface Work {
        void run() throws Exception;
    }

    /** 다른 스레드가 계좌를 잠그고 있는 동안 work를 실행한다. work가 끝나거나 12초가 지나면 잠금을 푼다. */
    private void whileLocked(Linked linked, Work work) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.startVirtualThread(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.queryForObject("SELECT id FROM account WHERE id = ? FOR UPDATE", Long.class, linked.accountId());
            locked.countDown();
            try {
                release.await(12, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            work.run();
        } finally {
            release.countDown();
            holder.join();
        }
    }

    private String uuidOf(Linked linked) {
        return accountRepository.findById(linked.accountId()).orElseThrow().getUuid();
    }
}
