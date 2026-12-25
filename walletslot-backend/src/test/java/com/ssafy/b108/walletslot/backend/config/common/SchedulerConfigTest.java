package com.ssafy.b108.walletslot.backend.config.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class SchedulerConfigTest {

    /** 끝나지 않는 작업과 짧은 작업을 하나씩 등록한다. */
    static class Jobs {
        final CountDownLatch stuckStarted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch otherRuns = new CountDownLatch(3);

        @Scheduled(fixedDelay = 60_000)
        void stuck() throws InterruptedException {
            stuckStarted.countDown();
            release.await(10, TimeUnit.SECONDS);
        }

        @Scheduled(initialDelay = 300, fixedDelay = 50)
        void other() {
            otherRuns.countDown();
        }
    }

    @Test
    @DisplayName("한 작업이 멈춰 있어도 다른 작업은 제때 돈다")
    void stuckJobDoesNotBlockOthers() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(SchedulerConfig.class)
                .withBean(Jobs.class)
                .run(context -> {
                    Jobs jobs = context.getBean(Jobs.class);
                    try {
                        assertThat(jobs.stuckStarted.await(2, TimeUnit.SECONDS)).isTrue();
                        assertThat(jobs.otherRuns.await(2, TimeUnit.SECONDS)).isTrue();
                    } finally {
                        jobs.release.countDown();
                    }
                });
    }
}
