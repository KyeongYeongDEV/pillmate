package com.pillmate.notification.integration;

import com.pillmate.notification.application.RetryStuckNotificationsService;
import com.pillmate.notification.application.port.NotificationSenderPort;
import com.pillmate.notification.domain.model.Notification;
import com.pillmate.notification.domain.model.NotificationStatus;
import com.pillmate.notification.domain.repository.NotificationRepository;
import com.pillmate.user.domain.model.PushProvider;
import com.pillmate.user.domain.model.User;
import com.pillmate.user.domain.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;

// 2026-10-12 실사고 재발 방지: RetryStuckNotificationsServiceTest(Mockito 단위 테스트)는
// notificationRepository 를 전부 mock 하기 때문에, scheduleNextRetry/markFailedByIdIn 이
// @Transactional 없이 호출되어 실제로는 TransactionRequiredException 으로 깨지는데도
// GREEN 으로 통과했다 — 복약 리마인더가 영구 PENDING 고착되는 사고로 실배포에서 발견.
// 이 테스트는 실제 Spring 트랜잭션 경계(Testcontainers Postgres, mock 없는 진짜 JPA)로
// 같은 시나리오를 돌려 "컴파일/단위테스트는 GREEN 인데 런타임에 터지는" 클래스의 버그를 잡는다.
@Tag("integration")
@SpringBootTest(properties = {
        "spring.flyway.locations=classpath:db/migration",
        "cloud.aws.credentials.access-key=test",
        "cloud.aws.credentials.secret-key=test"
})
@Testcontainers
@DisplayName("RetryStuckNotificationsService 통합 — 실 트랜잭션 경계 검증")
class RetryStuckNotificationsIntegrationTest {

    @SuppressWarnings("resource")
    @Container
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("pgvector/pgvector:pg16");

    @SuppressWarnings("resource")
    @Container
    static GenericContainer<?> redis =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired RetryStuckNotificationsService sut;
    @Autowired NotificationRepository notificationRepository;
    @Autowired UserRepository userRepository;
    @MockBean NotificationSenderPort notificationSenderPort;

    @Test
    @DisplayName("재발송 실패 + 한도 미달 — 실 트랜잭션으로 retryCount/nextRetryAt 영속화 (예외 없이)")
    void retryStuck_whenResendFailsUnderLimit_persistsBackoffWithoutException() {
        User recipient = userRepository.save(User.dummy("stuck-recipient"));
        recipient.registerPushToken("ExponentPushToken[stuck]", PushProvider.EXPO);
        Notification stuck = Notification.doseReminder(recipient.getId(), null, 900L, "아침 약 드실 시간이에요");
        ReflectionTestUtils.setField(stuck, "createdAt", Instant.now().minusSeconds(300));
        stuck = notificationRepository.save(stuck);
        given(notificationSenderPort.sendAll(anyList())).willReturn(List.of());

        int retried = sut.retryStuck();

        assertThat(retried).isEqualTo(1);
        Notification reloaded = notificationRepository.findById(stuck.getId()).orElseThrow();
        assertThat(reloaded.getRetryCount()).isEqualTo(1);
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.PENDING);
    }

    @Test
    @DisplayName("재발송 실패 + 한도 도달 — 실 트랜잭션으로 FAILED 영속화 (예외 없이)")
    void retryStuck_whenResendFailsAtLimit_persistsFailedWithoutException() {
        User recipient = userRepository.save(User.dummy("exhausted-recipient"));
        recipient.registerPushToken("ExponentPushToken[exhausted]", PushProvider.EXPO);
        Notification stuck = Notification.doseReminder(recipient.getId(), null, 901L, "점심 약 드실 시간이에요");
        ReflectionTestUtils.setField(stuck, "createdAt", Instant.now().minusSeconds(300));
        ReflectionTestUtils.setField(stuck, "retryCount", 2);
        stuck = notificationRepository.save(stuck);
        given(notificationSenderPort.sendAll(anyList())).willReturn(List.of());

        sut.retryStuck();

        Notification reloaded = notificationRepository.findById(stuck.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(NotificationStatus.FAILED);
    }
}
