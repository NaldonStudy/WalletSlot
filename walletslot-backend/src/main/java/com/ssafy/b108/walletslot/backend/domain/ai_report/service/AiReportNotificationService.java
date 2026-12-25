package com.ssafy.b108.walletslot.backend.domain.ai_report.service;

import com.ssafy.b108.walletslot.backend.domain.notification.entity.Notification;
import com.ssafy.b108.walletslot.backend.domain.notification.entity.PushEndpoint;
import com.ssafy.b108.walletslot.backend.domain.notification.repository.NotificationRepository;
import com.ssafy.b108.walletslot.backend.domain.notification.repository.PushEndpointRepository;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import com.ssafy.b108.walletslot.backend.domain.user.repository.UserRepository;
import com.ssafy.b108.walletslot.backend.infrastructure.fcm.service.FcmService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiReportNotificationService {

    private static final DateTimeFormatter DTF = DateTimeFormatter.ISO_LOCAL_DATE;

    private final UserRepository userRepo;
    private final NotificationRepository notificationRepo;
    private final PushEndpointRepository pushEndpointRepo;
    private final FcmService fcmService;

    /**
     * 레포트 생성 알림을 저장하고 푸시를 보낸다.
     * 전송 완료는 기다리지 않고, 한 기기라도 성공하면 그때 전달됨으로 기록한다.
     * 푸시를 준비할 때 토큰 발급(외부 호출)을 기다릴 수 있어 트랜잭션으로 묶지 않는다.
     */
    public void notifyReportCreated(long userId,
                                    String accountUuid,
                                    String reportUuid,
                                    LocalDate start,
                                    LocalDate end) {

        // 0) 사용자/엔드포인트 확인
        User user = userRepo.findById(userId).orElse(null);
        if (user == null) {
            log.warn("[AI-REPORT][PUSH] user not found: {}", userId);
            return;
        }

        List<PushEndpoint> endpoints = pushEndpointRepo.findByUserOrderByIdDesc(user);
        if (endpoints == null || endpoints.isEmpty()) {
            log.warn("[AI-REPORT][PUSH] no endpoints for user={}", userId);
            return;
        }

        // 1) 알림 콘텐츠 구성
        final String title = "소비 리포트가 생성됐어요";
        final String body  = String.format("%s ~ %s 리포트를 확인해 보세요.",
                start != null ? start.format(DTF) : "시작일",
                end   != null ? end.format(DTF)   : "종료일");

        // 2) 알림 DB 기록 (초기 상태)
        Notification saved = notificationRepo.save(
                Notification.builder()
                        .user(user)
                        .title(title)
                        .body(body)
                        .type(Notification.Type.SYSTEM)
                        // 필요 시 추가 메타(계좌/리포트 UUID)도 엔티티가 지원하면 넣으세요.
                        .build()
        );

        // 3) 푸시 전송
        pushToDevices(saved, endpoints);
    }

    /**
     * 저장된 알림을 모든 기기에 보내고, 한 기기라도 성공하면 전달됨으로 기록한다. 전송 완료는 기다리지 않는다.
     * 결과를 저장하는 DB 작업이 네트워크 이벤트 루프를 막지 않도록 다른 스레드에서 한다.
     */
    public void pushToDevices(Notification notification, List<PushEndpoint> endpoints) {
        final long notificationId = notification.getId();
        final long userId = notification.getUser().getId();
        final String title = notification.getTitle();
        final String body = notification.getBody();

        // 중복 토큰 제거
        Set<String> tokens = new LinkedHashSet<>();
        for (PushEndpoint ep : endpoints) {
            String token = ep.getToken();
            if (token != null && !token.isBlank()) tokens.add(token);
        }

        // 전송 후 최소 1건 성공 시 배송 상태 갱신
        Flux.fromIterable(tokens)
                .flatMap(token -> Mono.defer(() -> fcmService.sendMessage(token, title, body))
                        .subscribeOn(Schedulers.boundedElastic())
                        .thenReturn(true)
                        .onErrorResume(err -> {
                            log.warn("[AI-REPORT][PUSH] send failed user={}, tokenTail={}, err={}",
                                    userId,
                                    token.length() > 8 ? token.substring(token.length() - 8) : token,
                                    err.toString());
                            return Mono.just(false);
                        }))
                .reduce(false, Boolean::logicalOr)
                .publishOn(Schedulers.boundedElastic())
                .subscribe(
                        delivered -> {
                            if (delivered) markDelivered(notificationId);
                            else log.warn("[AI-REPORT][PUSH] no successful deliveries for user={}", userId);
                        },
                        err -> log.warn("[AI-REPORT][PUSH] mark delivered failed: {}", err.toString()));
    }

    private void markDelivered(long notificationId) {
        notificationRepo.findById(notificationId).ifPresent(n -> {
            n.updateIsDelivered(true);
            notificationRepo.save(n);
        });
    }
}
