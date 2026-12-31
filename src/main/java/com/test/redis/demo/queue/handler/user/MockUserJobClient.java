package com.test.redis.demo.queue.handler.user;

import com.test.redis.demo.queue.handler.JobProcessingException;
import com.test.redis.demo.queue.handler.JobProcessingException.Code;
import com.test.redis.demo.user.dto.UserDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
@Profile("!database")
@Slf4j
public class MockUserJobClient implements UserJobClient {
    private final long retryDelayMillis;
    private final Set<String> failedOnce = ConcurrentHashMap.newKeySet();

    public MockUserJobClient(@Value("${queue.mock.retry-delay-ms:100}") long retryDelayMillis) {
        if (retryDelayMillis < 0) throw new IllegalArgumentException("Negative retry delay");
        this.retryDelayMillis = retryDelayMillis;
    }

    @Override
    public void execute(String jobId, List<UserDTO> users) {
        if (users == null) throw new JobProcessingException(Code.MISSING_STAGING);
        if (users.isEmpty()) throw new JobProcessingException(Code.EMPTY_DATA);
        // 로컬 Mock 시나리오 식별용 예약 주소 (실제 HTTP 요청은 보내지 않는다).
        String email = users.get(0).email();
        int failures = "retry@example.invalid".equals(email) ? 2
                : "fail@example.invalid".equals(email) ? 3
                : "recover@example.invalid".equals(email) && failedOnce.add(jobId) ? 3 : 0;
        Code failureCode = "recover@example.invalid".equals(email) ? Code.UPSTREAM_TIMEOUT : Code.UPSTREAM_5XX;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("CLIENT_INTERRUPTED");
            log.info("[MOCK CALL] jobId={}, attempt={}/3", jobId, attempt);
            // 4xx는 다시 호출해도 결과가 같으므로 재시도하지 않는다.
            if ("reject@example.invalid".equals(email)) throw new JobProcessingException(Code.UPSTREAM_4XX);
            if (attempt > failures) {
                log.info("[MOCK SUCCESS] jobId={}, attempt={}", jobId, attempt);
                return;
            }
            log.warn("[MOCK FAILURE] jobId={}, attempt={}", jobId, attempt);
            if (attempt == 3) throw new JobProcessingException(failureCode);
            log.info("[MOCK RETRY] jobId={}, nextAttempt={}", jobId, attempt + 1);
            try {
                Thread.sleep(retryDelayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("CLIENT_INTERRUPTED", e);
            }
        }
    }
}
