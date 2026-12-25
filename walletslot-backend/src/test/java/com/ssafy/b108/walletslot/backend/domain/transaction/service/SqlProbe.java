package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import org.hibernate.resource.jdbc.spi.StatementInspector;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 테스트가 고른 스레드의 SQL을 기록하고, 정해 둔 SQL 직전에서 두 스레드를 서로 기다리게 한다.
 * 상대가 오지 않으면(앞에서 잠금을 기다리고 있으면) {@link #MEETING_WAIT} 뒤에 그냥 진행하므로 무한히 멈추지 않는다.
 */
public class SqlProbe implements StatementInspector {

    static final Duration MEETING_WAIT = Duration.ofMillis(700);

    private static final ThreadLocal<Participant> PARTICIPANT = new ThreadLocal<>();

    /** SQL을 실행한 스레드 이름들 */
    static final Set<String> THREADS = ConcurrentHashMap.newKeySet();

    private static final class Participant {
        final List<String> statements = new ArrayList<>();
        final String meetingPrefix;
        final int meetingOrder;
        final CountDownLatch meeting;
        int matched;

        Participant(String meetingPrefix, int meetingOrder, CountDownLatch meeting) {
            this.meetingPrefix = meetingPrefix;
            this.meetingOrder = meetingOrder;
            this.meeting = meeting;
        }
    }

    @Override
    public String inspect(String sql) {
        THREADS.add(Thread.currentThread().getName());
        Participant participant = PARTICIPANT.get();
        if (participant != null) {
            participant.statements.add(sql);
            if (participant.meeting != null && sql.startsWith(participant.meetingPrefix)
                    && ++participant.matched == participant.meetingOrder) {
                participant.meeting.countDown();
                try {
                    participant.meeting.await(MEETING_WAIT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return sql;
    }

    /** 작업이 실행한 SQL을 순서대로 돌려준다. */
    static List<String> record(Runnable work) {
        Participant participant = new Participant(null, 0, null);
        PARTICIPANT.set(participant);
        try {
            work.run();
        } finally {
            PARTICIPANT.remove();
        }
        return participant.statements;
    }

    /**
     * 두 작업을 동시에 돌린다. 각자 prefix로 시작하는 SQL의 order번째 직전에서 상대를 기다린다.
     * 어느 한쪽이라도 실패하면 그 예외를 던진다.
     */
    public static void runTogether(String prefix, int order, Callable<?> first, Callable<?> second) throws Exception {
        CountDownLatch meeting = new CountDownLatch(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Callable<?> work : List.of(first, second)) {
                futures.add(executor.submit(() -> {
                    PARTICIPANT.set(new Participant(prefix, order, meeting));
                    try {
                        return work.call();
                    } finally {
                        PARTICIPANT.remove();
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
