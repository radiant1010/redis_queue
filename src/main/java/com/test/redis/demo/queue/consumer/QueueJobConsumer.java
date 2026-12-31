package com.test.redis.demo.queue.consumer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.test.redis.demo.queue.handler.JobHandler;
import com.test.redis.demo.queue.handler.JobProcessingException;
import com.test.redis.demo.queue.key.JobType;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.payload.JobPayload;
import com.test.redis.demo.queue.provider.ClaimLostException;
import com.test.redis.demo.queue.provider.QueueProvider;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisLoadingException;
import io.lettuce.core.RedisReadOnlyException;
import io.micrometer.core.instrument.Metrics;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class QueueJobConsumer implements JobConsumer {

    private final String consumerName;
    private final String pendingKey;
    private final String processingKey;
    private final QueueType queueType;

    private final QueueProvider queueProvider;
    private final Map<JobType, JobHandler> handlerMap;

    private volatile boolean running;
    private volatile boolean aborted;
    private volatile String state = "STOPPED";
    public String getState() { return state; }
    public QueueType getQueueType() { return queueType; }

    // 생성자에서 특정 QueueType과 그에 맞는 Handler 리스트를 주입받습니다.
    public QueueJobConsumer(QueueType queueType, QueueProvider queueProvider, List<JobHandler> handlers) {
        this.queueProvider = queueProvider;
        this.queueType = queueType;
        this.handlerMap = handlers.stream()
                .collect(Collectors.toMap(handler -> handler.getJobType(), Function.identity()));

        // 주입받은 queueType으로 모든 Key를 설정합니다.
        this.pendingKey = queueType.getPendingKey();
        this.processingKey = queueType.getProcessingKey();
        this.consumerName = queueType.name() + "-JobConsumer"; // 로그 가독성을 위한 이름
    }

    // 외부에서 종료를 명령할 메소드
    @Override
    public void stop() {
        log.info("[{}] Consumer에게 중지 명령이 내려졌습니다.", consumerName);
        this.running = false;
        if (!"FAILED".equals(state)) state = "STOPPING";
    }

    @Override
    public void start() {
        this.aborted = false;
        this.running = true;
        state = "STARTING"; // The consumer thread takes the lease and recovers interrupted work.
    }

    @Override
    public void abort() {
        this.aborted = true;
        stop();
    }

    private void checkCancellation() {
        if (aborted || Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("Job cancelled; preserved in Processing");
        }
    }

    @Override
    public void consume() {
        log.info("[{}]가 [{}] queue 감시를 시작합니다.", consumerName, pendingKey);
        ScheduledExecutorService renewer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name(consumerName + "-lease").factory());
        long interval = queueProvider.leaseRenewalMillis();
        renewer.scheduleWithFixedDelay(this::renewLease, interval, interval, TimeUnit.MILLISECONDS);
        try {
            while (running && !Thread.currentThread().isInterrupted()) consumeNext();
        } finally {
            renewer.shutdownNow();
            releaseLease();
        }
        if (!"FAILED".equals(state)) state = "STOPPED";
        log.info("[{}]가 [{}] queue 감시를 종료합니다.", consumerName, pendingKey);
    }

    private void consumeNext() {
        try {
            if (!queueProvider.acquireLease(queueType)) {
                changeState("STANDBY");
                pause();
                return;
            }
            // This thread has no work in progress here, so anything in Processing was interrupted.
            queueProvider.recover(queueType);
            changeState("RUNNING");
            queueProvider.dequeueAndMoveToProcessing(pendingKey, processingKey, Duration.ofSeconds(5))
                    .ifPresent(this::dispatch);
        } catch (ClaimLostException e) {
            log.warn("[{}] 작업 소유권이 바뀌어 완료 처리하지 않았습니다. 락을 다시 확인합니다.", consumerName);
        } catch (Exception e) {
            if (running && !Thread.currentThread().isInterrupted() && isRedisUnavailable(e)) {
                changeState("RECONNECTING");
                log.warn("[{}] Redis에 연결할 수 없어 다시 시도합니다: {}", consumerName, e.toString());
                pause();
                return;
            }
            if (!running && Thread.currentThread().isInterrupted()) {
                log.warn("[{}] 종료 대기가 중단됐습니다. Processing에 남은 작업을 확인하세요.", consumerName, e);
            } else {
                log.error("[{}] Queue 오류로 Consumer를 중지합니다. Processing 확인 후 재시작하세요.", consumerName, e);
            }
            running = false;
            state = "FAILED";
        }
    }

    // Connection-level failures heal by themselves. An error reply such as a wrong key type does not.
    private static boolean isRedisUnavailable(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof RedisLoadingException || cause instanceof RedisReadOnlyException) return true;
            if (cause instanceof RedisCommandExecutionException) return false;
            if (cause instanceof RedisException) return true;
        }
        return false;
    }

    private void changeState(String next) {
        if (!running || next.equals(state)) return;
        log.info("[{}] {} -> {}", consumerName, state, next);
        state = next;
    }

    private void pause() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void renewLease() {
        try {
            queueProvider.renewLease(queueType); // No effect unless this instance holds the lease.
        } catch (Exception e) {
            log.warn("[{}] 락 갱신 실패: {}", consumerName, e.toString());
        }
    }

    private void releaseLease() {
        try {
            queueProvider.releaseLease(queueType);
        } catch (Exception e) {
            // Interrupted or disconnected: the lease expires on its own.
            log.warn("[{}] 락을 반납하지 못했습니다. TTL 이후 자동 만료됩니다: {}", consumerName, e.toString());
        }
    }

    private void dispatch(JobPayload job) {
        checkCancellation();
        long startedAt = System.nanoTime();
        JobType jobType = job.jobType();
        JobHandler handler = handlerMap.get(jobType);

        if (handler != null) {
            boolean success = false;
            String reason = "HANDLER_RETURNED_FALSE";
            try {
                success = handler.process(job.jobId());
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("Job interrupted; preserved in Processing", e);
                }
                if (isRedisUnavailable(e)) throw e; // Not a job failure: rerun it once Redis is back.
                reason = e instanceof JobProcessingException failure
                        ? failure.getCode().name() : e.getClass().getSimpleName();
                // Exception messages can quote submitted values (H2 does), so they stay out of the default log level.
                log.error("[{}] Job 처리 실패: jobId={}, reason={}, at={}", consumerName, job.jobId(), reason,
                        e.getStackTrace().length == 0 ? "unknown" : e.getStackTrace()[0]);
                log.debug("[{}] Job 처리 실패 상세: jobId={}", consumerName, job.jobId(), e);
            }

            checkCancellation();
            if (success) {
                queueProvider.removeProcessingQueue(processingKey, job);
                recordDuration("success", startedAt);
            } else {
                log.warn("[{}] Job 처리에 실패하여 DLQ로 이동합니다: {}", consumerName, job);
                queueProvider.fail(job, reason);
                recordDuration("failure", startedAt);
            }
        } else {
            log.error("[{}] 올바른 {} Handler를 찾을 수 없습니다. DLQ로 이동합니다.", consumerName, jobType);
            queueProvider.fail(job, "HANDLER_NOT_FOUND");
            recordDuration("failure", startedAt);
        }
    }

    private void recordDuration(String outcome, long startedAt) {
        // Spring Boot adds its registries to the global one.
        Metrics.timer("queue.job.duration", "queue", queueType.name(), "outcome", outcome)
                .record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
    }
}
