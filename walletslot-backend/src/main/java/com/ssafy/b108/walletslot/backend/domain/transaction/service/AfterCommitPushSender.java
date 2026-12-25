package com.ssafy.b108.walletslot.backend.domain.transaction.service;

import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.PushEndpoint;
import com.ssafy.b108.walletslot.backend.infrastructure.fcm.service.FcmService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/**
 * 알림을 저장한 트랜잭션이 커밋된 뒤에 푸시를 보낸다.
 * 푸시를 준비할 때 토큰 발급(외부 호출)을 기다릴 수 있어서, 트랜잭션 안에서 보내면 그동안 계좌 잠금과 커넥션을 붙잡는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AfterCommitPushSender {

    // Field
    private final FcmService fcmService;
    private final TransactionSyncWriter transactionSyncWriter;

    // Method
    /**
     * 롤백되면 보내지 않고, 발송에 실패해도 커밋된 변경은 되돌리지 않는다. 트랜잭션 밖에서 부르면 바로 보낸다.
     * 보낼 기기가 하나로 정해지지 않거나, 그 기기가 활성 상태가 아니거나 토큰이 없으면 알림을 저장만 하고 푸시는 생략한다.
     */
    public void send(List<PushEndpoint> pushEndpoints, Notification notification) {
        Long notificationId = notification.getId();
        String targetFcmToken = pushEndpoints.size() == 1 && pushEndpoints.get(0).getStatus() == PushEndpoint.Status.ACTIVE
                ? pushEndpoints.get(0).getToken()
                : null;
        if (targetFcmToken == null) {
            log.warn("[AfterCommitPushSender] 푸시 대상을 정할 수 없어 알림을 저장만 함 notificationId={}, 기기 수={}", notificationId, pushEndpoints.size());
            return;
        }
        Runnable push = () -> push(notificationId, targetFcmToken, notification.getTitle(), notification.getBody());
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            push.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                push.run();
            }
        });
    }

    /** afterCommit이 끝나야 커넥션이 반납되므로 다른 스레드에서 보낸다. */
    private void push(Long notificationId, String targetFcmToken, String title, String body) {
        Mono.defer(() -> fcmService.sendMessage(targetFcmToken, title, body))
                .subscribeOn(Schedulers.boundedElastic())
                .thenReturn(true)
                .onErrorResume(error -> {
                    log.warn("[AfterCommitPushSender] 푸시 발송 실패 notificationId={}", notificationId, error);
                    return Mono.just(false);
                })
                .publishOn(Schedulers.boundedElastic())
                .subscribe(
                        delivered -> transactionSyncWriter.recordDelivery(notificationId, delivered),
                        error -> log.warn("[AfterCommitPushSender] 푸시 결과 저장 실패 notificationId={}", notificationId, error));
    }
}
