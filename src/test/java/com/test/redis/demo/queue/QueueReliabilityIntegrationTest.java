package com.test.redis.demo.queue;

import com.test.redis.demo.DemoApplication;
import com.test.redis.demo.queue.consumer.QueueJobConsumer;
import com.test.redis.demo.queue.consumer.executor.JobConsumerExecutor;
import com.test.redis.demo.queue.handler.JobHandler;
import com.test.redis.demo.queue.key.JobType;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.operations.QueuePolicy;
import com.test.redis.demo.queue.payload.JobPayload;
import com.test.redis.demo.queue.provider.QueueProvider;
import com.test.redis.demo.user.dto.UserDTO;
import io.lettuce.core.RedisConnectionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Failure scenarios that need a killed process, an unreachable Redis or two application instances. */
@Testcontainers
class QueueReliabilityIntegrationTest {
    private static final QueueType QUEUE = QueueType.USER;
    private static final String LEASE_KEY = "queue:lease:user-jobs";
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Container
    static final GenericContainer<?> REDIS = RedisTestSupport.newRedisContainer();

    private final List<Instance> instances = new ArrayList<>();
    private Instance observer;

    @BeforeEach
    void setUp() {
        observer = new Instance();
        try (var connection = observer.redis.getConnectionFactory().getConnection()) {
            connection.serverCommands().flushDb();
        }
    }

    @AfterEach
    void tearDown() {
        instances.forEach(Instance::close);
    }

    @Test
    void acknowledgedJobsAreInTheDatabaseAfterTheProcessIsKilled(@TempDir Path directory) throws Exception {
        int total = 1_000;
        Set<String> submitted = new HashSet<>();
        for (int i = 0; i < total; i++) {
            String id = "kill-" + i;
            observer.provider.stageAndEnqueue(QUEUE.getStagingKey(), QUEUE.getPendingKey(),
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

    @Test
    void consumerResumesByItselfAfterRedisOutage() {
        List<String> handled = new CopyOnWriteArrayList<>();
        Instance app = new Instance().start(id -> handled.add(id));
        enqueue("before");
        await().atMost(WAIT).until(() -> handled.contains("before"));

        var docker = REDIS.getDockerClient();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            // The poll blocks for 5 seconds and the client gives up after 6.
            await().atMost(WAIT).until(() -> !app.consumer.getState().equals("RUNNING"));
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }

        enqueue("after");
        await().atMost(WAIT).untilAsserted(() -> assertThat(handled).containsExactly("before", "after"));
        await().atMost(WAIT).untilAsserted(() -> assertThat(app.consumer.getState()).isEqualTo("RUNNING"));
    }

    @Test
    void redisFailureInsideHandlerRerunsTheJobInsteadOfDeadLettering() {
        List<String> handled = new CopyOnWriteArrayList<>();
        new Instance().start(id -> {
            handled.add(id);
            if (handled.size() == 1) {
                throw new RedisConnectionFailureException("down", new RedisConnectionException("down"));
            }
            return true;
        });
        enqueue("first", "second");
        await().atMost(WAIT).untilAsserted(() -> assertThat(status("second")).isEqualTo("SUCCEEDED"));
        assertThat(handled).containsExactly("first", "first", "second");
        assertThat(status("first")).isEqualTo("SUCCEEDED");
    }

    @Test
    void newInstanceWaitsUntilTheOldInstanceHasStopped() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();
        Instance oldApp = new Instance().start(id -> {
            events.add("old:" + id);
            entered.countDown();
            return awaitLatch(release);
        });
        enqueue("running", "next");
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

        Instance newApp = new Instance().start(id -> events.add("new:" + id));
        Thread.sleep(2000); // The lease TTL in this test is 1 second, so it must have been renewed.
        assertThat(events).containsExactly("old:running");
        assertThat(newApp.consumer.getState()).isEqualTo("STANDBY");

        CountDownLatch stopped = new CountDownLatch(1);
        oldApp.executor.stop(stopped::countDown);
        release.countDown();
        assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
        await().atMost(WAIT).untilAsserted(() -> assertThat(status("next")).isEqualTo("SUCCEEDED"));
        assertThat(events).containsExactly("old:running", "new:next");
        assertThat(status("running")).isEqualTo("SUCCEEDED");
        assertThat(newApp.consumer.getState()).isEqualTo("RUNNING");
    }

    @Test
    void staleInstanceCannotAcknowledgeAfterItsLeaseMovedOn() throws Exception {
        CountDownLatch oldEntered = new CountDownLatch(1);
        CountDownLatch oldRelease = new CountDownLatch(1);
        CountDownLatch newEntered = new CountDownLatch(1);
        CountDownLatch newRelease = new CountDownLatch(1);
        Instance oldApp = new Instance().start(id -> { oldEntered.countDown(); return awaitLatch(oldRelease); });
        enqueue("job");
        assertThat(oldEntered.await(10, TimeUnit.SECONDS)).isTrue();
        // Same effect as an instance that was frozen for longer than the lease TTL.
        observer.redis.opsForValue().set(LEASE_KEY, "someone-else", Duration.ofMillis(500));
        Instance newApp = new Instance().start(id -> { newEntered.countDown(); return awaitLatch(newRelease); });
        assertThat(newEntered.await(10, TimeUnit.SECONDS)).isTrue();

        oldRelease.countDown();
        await().atMost(WAIT).untilAsserted(() -> assertThat(oldApp.consumer.getState()).isEqualTo("STANDBY"));
        assertThat(status("job")).isEqualTo("PROCESSING");

        newRelease.countDown();
        await().atMost(WAIT).untilAsserted(() -> assertThat(status("job")).isEqualTo("SUCCEEDED"));
        assertThat(newApp.consumer.getState()).isEqualTo("RUNNING");
        assertThat(observer.provider.counters()).containsEntry("succeeded", "1");
    }

    @Test
    void jobStrandedInProcessingIsRecoveredWithoutRestart() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> handled = new CopyOnWriteArrayList<>();
        new Instance().start(id -> {
            handled.add(id);
            entered.countDown();
            return awaitLatch(release);
        });
        enqueue("running", "stranded");
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        // Redis moved the job but the reply was lost with the connection.
        observer.redis.opsForList().rightPopAndLeftPush(QUEUE.getPendingKey(), QUEUE.getProcessingKey());
        release.countDown();
        await().atMost(WAIT).untilAsserted(() -> assertThat(status("stranded")).isEqualTo("SUCCEEDED"));
        assertThat(handled).containsExactly("running", "stranded");
    }

    @Test
    void corruptedProcessingEntryStopsTheConsumerButNotTheApplication() {
        observer.redis.opsForList().leftPush(QUEUE.getProcessingKey(), "not-json");
        Instance app = new Instance().start(id -> true);
        await().atMost(WAIT).untilAsserted(() -> assertThat(app.consumer.getState()).isEqualTo("FAILED"));
        assertThat(observer.redis.opsForList().range(QUEUE.getProcessingKey(), 0, -1)).containsExactly("not-json");
    }

    private void enqueue(String... ids) {
        for (String id : ids) observer.provider.enqueue(QUEUE.getPendingKey(), new JobPayload(JobType.USER_ADD, id));
    }

    private String status(String id) { return observer.provider.metadata(id).get("status"); }

    private static boolean awaitLatch(CountDownLatch latch) {
        try {
            return latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Runs the real application with its default database URL, relative to the given directory. */
    private Process startApplication(Path directory) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                DemoApplication.class.getName(), "--spring.profiles.active=database",
                "--spring.main.web-application-type=none", "--queue.maintenance.enabled=false",
                "--queue.policy.lease-ttl=1s");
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
                return Integer.parseInt(observer.provider.counters().getOrDefault("succeeded", "0")) >= count;
            });
        } finally {
            process.destroyForcibly().waitFor(); // No shutdown hooks run, as with kill -9.
        }
    }

    /** One application instance: its own Redis connections, lease owner and consumer thread. */
    private class Instance {
        final LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(6)).build());
        final StringRedisTemplate redis;
        final QueueProvider provider;
        QueueJobConsumer consumer;
        JobConsumerExecutor executor;

        Instance() {
            factory.afterPropertiesSet();
            factory.start();
            redis = new StringRedisTemplate(factory);
            QueuePolicy policy = new QueuePolicy();
            policy.setLeaseTtl(Duration.ofSeconds(1));
            provider = new QueueProvider(redis, JsonMapper.builder().build(), policy);
            instances.add(this);
        }

        Instance start(Function<String, Boolean> action) {
            consumer = new QueueJobConsumer(QUEUE, provider, List.of(new JobHandler() {
                public JobType getJobType() { return JobType.USER_ADD; }
                public boolean process(String id) { return action.apply(id); }
            }));
            executor = new JobConsumerExecutor(List.of(consumer), Duration.ofSeconds(7), Duration.ofSeconds(2));
            executor.start();
            return this;
        }

        void close() {
            if (executor != null) {
                CountDownLatch stopped = new CountDownLatch(1);
                executor.stop(stopped::countDown);
                awaitLatch(stopped);
                executor.destroy();
            }
            factory.destroy();
        }
    }
}
