package com.test.redis.demo.queue;

import com.test.redis.demo.DemoApplication;
import com.test.redis.demo.queue.key.JobType;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.operations.QueuePolicy;
import com.test.redis.demo.queue.payload.JobPayload;
import com.test.redis.demo.queue.provider.QueueProvider;
import com.test.redis.demo.user.dto.UserDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Failure scenarios that need a killed process. */
@Testcontainers
class QueueReliabilityIntegrationTest {
    private static final QueueType QUEUE = QueueType.USER;

    @Container
    static final GenericContainer<?> REDIS = RedisTestSupport.newRedisContainer();

    private LettuceConnectionFactory factory;
    private QueueProvider provider;

    @BeforeEach
    void setUp() {
        factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        provider = new QueueProvider(new StringRedisTemplate(factory), JsonMapper.builder().build(), new QueuePolicy());
    }

    @AfterEach
    void tearDown() {
        factory.destroy();
    }

    @Test
    void acknowledgedJobsAreInTheDatabaseAfterTheProcessIsKilled(@TempDir Path directory) throws Exception {
        int total = 1_000;
        Set<String> submitted = new HashSet<>();
        for (int i = 0; i < total; i++) {
            String id = "kill-" + i;
            provider.stageAndEnqueue(QUEUE.getStagingKey(), QUEUE.getPendingKey(),
                    new JobPayload(JobType.USER_ADD, id), List.of(new UserDTO("u" + i + "@example.com", "U" + i)));
            submitted.add(id);
        }

        for (int killAt : new int[]{300, 600, total}) killWhenSucceeded(startApplication(directory), killAt);

        List<String> saved = new ArrayList<>();
        String url = "jdbc:h2:file:" + directory.resolve("data/queue").toAbsolutePath().toString().replace('\\', '/');
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var rows = connection.createStatement().executeQuery("SELECT job_id FROM app_user")) {
            while (rows.next()) saved.add(rows.getString(1));
        }
        assertThat(saved).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(submitted);
    }

    /** Runs the real application with its default database URL, relative to the given directory. */
    private Process startApplication(Path directory) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                DemoApplication.class.getName(), "--spring.profiles.active=database",
                "--spring.main.web-application-type=none", "--queue.maintenance.enabled=false");
        builder.environment().remove("QUEUE_DB_URL");
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        builder.environment().put("REDIS_HOST", REDIS.getHost());
        builder.environment().put("REDIS_PORT", REDIS.getMappedPort(6379).toString());
        return builder.directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve("app.log").toFile()).start();
    }

    private void killWhenSucceeded(Process process, int count) throws Exception {
        try {
            await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(10)).until(() -> {
                assertThat(process.isAlive()).as("application process").isTrue();
                return Integer.parseInt(provider.counters().getOrDefault("succeeded", "0")) >= count;
            });
        } finally {
            process.destroyForcibly().waitFor(); // No shutdown hooks run, as with kill -9.
        }
    }
}
