package com.test.redis.demo.queue.handler.user;

import com.test.redis.demo.config.queue.StagingManageService;
import com.test.redis.demo.queue.handler.JobHandler;
import com.test.redis.demo.queue.handler.JobProcessingException;
import com.test.redis.demo.queue.key.JobType;
import com.test.redis.demo.user.dto.UserDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import java.util.List;

@Component
@Profile("!database")
@RequiredArgsConstructor
@Slf4j
public class MockUserAddHandler implements JobHandler {
    private final StagingManageService<UserDTO> staging;
    private final UserJobClient client;
    private final FailureNotification notification;

    @Override
    public JobType getJobType() { return JobType.USER_ADD; }

    @Override
    public boolean process(String jobId) {
        // Redis 연결 오류를 외부 호출 실패로 오인하지 않도록 try 블록 밖에서 조회한다.
        List<UserDTO> users = staging.getStagedData(jobId);
        try {
            client.execute(jobId, users);
            return true;
        } catch (Exception failure) {
            if (Thread.currentThread().isInterrupted()) {
                // 종료 인터럽트는 업무 실패가 아니므로 알림 없이 복구 대상으로 남긴다.
                throw new IllegalStateException("CLIENT_INTERRUPTED", failure);
            }
            try {
                notification.notifyFailure(jobId, failure.getClass().getSimpleName());
            } catch (Exception notificationFailure) {
                log.error("Failure notification adapter failed for jobId={}", jobId, notificationFailure);
            }
            throw new JobProcessingException(JobProcessingException.Code.CLIENT_CALL_FAILED);
        }
    }
}
