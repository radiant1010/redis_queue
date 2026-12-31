package com.test.redis.demo.queue.operations;

import com.test.redis.demo.queue.consumer.QueueJobConsumer;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.provider.QueueProvider;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.util.List;
import java.util.Map;

/** Prometheus 큐 길이 게이지와 헬스 체크 Bean 설정 (작업 처리 시간은 Consumer가 기록). */
@Configuration
public class QueueObservability {
    @Bean
    public MeterBinder queueSizes(QueueProvider provider) {
        return registry -> {
            for (QueueType queue : QueueType.values()) {
                Map.of("pending", queue.getPendingKey(), "processing", queue.getProcessingKey(), "dlq", queue.getDlqKey())
                        .forEach((state, key) -> Gauge.builder("queue.size", () -> provider.getQueueSize(key))
                                .tag("queue", queue.name()).tag("state", state).register(registry));
            }
        };
    }

    /** 롤링 배포 중 대기 중인 STANDBY 인스턴스도 정상(UP)으로 응답한다. */
    @Bean
    public HealthIndicator queueConsumerHealthIndicator(List<QueueJobConsumer> consumers) {
        return () -> consumers.stream().anyMatch(consumer -> "FAILED".equals(consumer.getState()))
                ? Health.down().build() : Health.up().build();
    }
}
