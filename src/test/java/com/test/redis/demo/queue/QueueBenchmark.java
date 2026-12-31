package com.test.redis.demo.queue;

import com.test.redis.demo.DemoApplication;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.provider.QueueProvider;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Not part of the test task. Run with: gradlew benchmark */
@Tag("benchmark")
@Testcontainers
class QueueBenchmark {
    private static final QueueType QUEUE = QueueType.USER;

    @Container
    static final GenericContainer<?> REDIS = RedisTestSupport.newRedisContainer();

    // The first run only warms up the JVM.
    @ParameterizedTest
    @ValueSource(ints = {500, 1_000, 10_000})
    void backlog(int jobs, @TempDir Path directory) throws Exception {
        List<Double> responses = new ArrayList<>();
        long memory;
        try (var app = application(directory, false)) {
            var redis = app.getBean(StringRedisTemplate.class);
            try (var connection = redis.getConnectionFactory().getConnection()) {
                connection.serverCommands().flushDb();
            }
            long before = usedMemory(redis);
            var http = HttpClient.newHttpClient();
            var uri = URI.create("http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port") + "/ops/jobs/users");
            for (int i = 0; i < jobs; i++) {
                var request = HttpRequest.newBuilder(uri).header("Authorization", "Bearer benchmark")
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                                "[{\"email\":\"user" + i + "@example.com\",\"displayName\":\"User " + i + "\"}]")).build();
                long started = System.nanoTime();
                assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(202);
                responses.add((System.nanoTime() - started) / 1e6);
            }
            memory = usedMemory(redis) - before;
        }

        try (var app = application(directory, true)) {
            var provider = app.getBean(QueueProvider.class);
            await().atMost(Duration.ofMinutes(5)).pollInterval(Duration.ofMillis(200)).until(() ->
                    provider.counters().getOrDefault("succeeded", "0").equals(Integer.toString(jobs)));
            List<Double> processing = new ArrayList<>();
            long first = Long.MAX_VALUE;
            long last = 0;
            for (int offset = 0; offset < jobs; offset += 100) {
                for (Map<String, String> job : provider.jobs(offset, 100)) {
                    long started = Long.parseLong(job.get("attempt.1.startedAt"));
                    long finished = Long.parseLong(job.get("attempt.1.finishedAt"));
                    processing.add((double) finished - started);
                    first = Math.min(first, started);
                    last = Math.max(last, finished);
                }
            }
            assertThat(processing).hasSize(jobs);
            assertThat(provider.getQueueSize(QUEUE.getDlqKey())).isZero();
            System.out.printf("BENCHMARK jobs=%d | submit ms p50=%.1f p95=%.1f p99=%.1f | processing ms p50=%.0f p95=%.0f p99=%.0f"
                            + " | drained in %.1f s = %.0f jobs/s | backlog memory %.1f MB (%.0f B/job)%n",
                    jobs, percentile(responses, 50), percentile(responses, 95), percentile(responses, 99),
                    percentile(processing, 50), percentile(processing, 95), percentile(processing, 99),
                    (last - first) / 1000.0, jobs * 1000.0 / (last - first), memory / 1e6, (double) memory / jobs);
        }
    }

    private static ConfigurableApplicationContext application(Path directory, boolean consume) {
        return new SpringApplicationBuilder(DemoApplication.class).run("--spring.profiles.active=database", "--server.port=0",
                "--queue.ops.token=benchmark", "--queue.consumer.enabled=" + consume, "--queue.maintenance.enabled=false",
                "--logging.level.root=WARN", "--logging.level.com.test.redis.demo=WARN",
                "--spring.datasource.url=jdbc:h2:file:" + directory.resolve("queue").toAbsolutePath().toString().replace('\\', '/')
                        + ";DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0",
                "--spring.data.redis.host=" + REDIS.getHost(), "--spring.data.redis.port=" + REDIS.getMappedPort(6379));
    }

    private static long usedMemory(StringRedisTemplate redis) {
        try (var connection = redis.getConnectionFactory().getConnection()) {
            return Long.parseLong(connection.serverCommands().info("memory").getProperty("used_memory"));
        }
    }

    private static double percentile(List<Double> values, int percent) {
        return values.stream().sorted().skip((long) Math.ceil(values.size() * percent / 100.0) - 1).findFirst().orElseThrow();
    }
}
