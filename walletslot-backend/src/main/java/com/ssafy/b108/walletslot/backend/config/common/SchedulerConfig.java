package com.ssafy.b108.walletslot.backend.config.common;

import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
public class SchedulerConfig {

    /**
     * 기본값은 스레드 하나라서 한 작업이 외부 응답을 기다리면 다른 작업도 멈춘다.
     * 예약 작업이 두 개(거래 동기화, AI 리포트 배치)이고 같은 작업은 겹쳐 돌지 않으므로 둘이면 충분하다.
     */
    @Bean
    public ThreadPoolTaskSchedulerCustomizer schedulerPoolSizeCustomizer() {
        return scheduler -> scheduler.setPoolSize(2);
    }
}
