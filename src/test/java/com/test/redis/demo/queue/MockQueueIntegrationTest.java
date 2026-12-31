package com.test.redis.demo.queue;

import com.test.redis.demo.DemoApplication;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.provider.QueueProvider;
import com.test.redis.demo.queue.operations.WebhookNotifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.time.Duration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class MockQueueIntegrationTest {
    @Container
    static final GenericContainer<?> REDIS = RedisTestSupport.newRedisContainer();

    @Test
    void defaultDemoUsesOnlyMockCallsAndFinalFailureMailLog(CapturedOutput output) {
        try (var app = new SpringApplicationBuilder(DemoApplication.class).run(
                "--spring.profiles.active=demo", "--spring.main.web-application-type=none",
                "--spring.data.redis.host=" + REDIS.getHost(), "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                "--queue.maintenance.enabled=false", "--queue.mock.retry-delay-ms=0",
                "--queue.alert.webhook-url=http://127.0.0.1:1/must-not-call")) {
            QueueProvider provider = app.getBean(QueueProvider.class);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(provider.counters()).containsEntry("succeeded", "2").containsEntry("failed", "1");
                assertThat(provider.getQueueSize(QueueType.USER.getProcessingKey())).isZero();
            });
            assertThat(app.getBeansOfType(javax.sql.DataSource.class)).isEmpty();
            assertThat(app.getBean(WebhookNotifier.class).enabled()).isFalse();
            assertThat(provider.getQueueSize(QueueType.USER.getDlqKey())).isEqualTo(1);
            String log = output.getAll();
            assertThat(log).contains("[MOCK SUCCESS]", "[MOCK RETRY]", "[MOCK MAIL]");
            assertThat(log.split("\\[MOCK CALL\\]", -1)).hasSize(8); // 호출 1회 + 3회 + 3회
            assertThat(log.split("\\[MOCK MAIL\\]", -1)).hasSize(2); // 모든 시도가 실패한 작업만 알림
            // 호출 재시도는 작업을 큐에 다시 넣거나 다음 작업으로 넘어가지 않는다.
            var dlq = provider.dlq(QueueType.USER, 0, 10).get(0);
            assertThat(dlq).containsEntry("attempts", "1").containsEntry("lastFailure", "UPSTREAM_5XX")
                    .containsEntry("attempt.1.error", "UPSTREAM_5XX").containsEntry("retryable", "true");
        }
    }
}
