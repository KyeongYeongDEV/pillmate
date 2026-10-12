package com.pillmate.notification.application;

import com.pillmate.notification.domain.model.Notification;
import com.pillmate.notification.domain.model.NotificationStatus;
import com.pillmate.notification.domain.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class NotificationPersistenceService {

    private final NotificationRepository notificationRepository;

    // AFTER_COMMIT 리스너에서 호출됨 — REQUIRED 는 이미 커밋된 트랜잭션에 참여해 flush 유실 (P1-B)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Notification> saveAll(List<Notification> notifications) {
        return notificationRepository.saveAll(notifications);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markSent(Long notificationId, Instant when) {
        notificationRepository.findById(notificationId)
                .ifPresent(n -> n.markSent(when));
    }

    // 건당 REQUIRES_NEW N번(N 트랜잭션·N 왕복) 대신 배치 UPDATE 1번 — 2026-09-27 FCM 성능개선.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markSentAll(List<Long> notificationIds, Instant when) {
        if (notificationIds.isEmpty()) {
            return;
        }
        notificationRepository.markSentByIdIn(notificationIds, when, NotificationStatus.SENT);
    }

    // Polling Outbox 재시도 스위퍼 전용 — @Modifying 쿼리는 트랜잭션 필수(JPA 요구사항).
    // RetryStuckNotificationsService 는 외부 FCM 호출(sendAll)을 포함해 서비스 전체에
    // @Transactional 을 걸 수 없으므로(트랜잭션 안 외부호출 금지), DB 쓰기만 이 경계로 분리한다.
    // (2026-10-12 실사고: 누락으로 TransactionRequiredException 반복, 재시도 알림 영구 PENDING 고착)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void scheduleNextRetry(Long notificationId, Instant nextRetryAt) {
        notificationRepository.scheduleNextRetry(notificationId, nextRetryAt);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailedAll(List<Long> notificationIds) {
        if (notificationIds.isEmpty()) {
            return;
        }
        notificationRepository.markFailedByIdIn(notificationIds, NotificationStatus.FAILED);
    }
}
