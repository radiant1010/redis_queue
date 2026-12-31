package com.test.redis.demo.queue.handler.user;

import com.test.redis.demo.config.queue.StagingManageService;
import com.test.redis.demo.queue.handler.JobHandler;
import com.test.redis.demo.queue.key.JobType;
import com.test.redis.demo.user.dto.UserDTO;
import com.test.redis.demo.user.service.UserWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Component
@org.springframework.context.annotation.Profile("database")
@Slf4j
@RequiredArgsConstructor
public class UserAddHandler implements JobHandler {
    private final UserWriter writer;
    private final StagingManageService<UserDTO> staging;

    @Override
    public JobType getJobType() { return JobType.USER_ADD; }

    @Override
    public boolean process(String jobId) {
        log.info("[{}] 작업 시작", jobId);
        // 이미 DB에 처리 이력이 커밋됐다면 Staging 데이터가 없어도 완료로 인정한다.
        if (!writer.isProcessed(jobId)) {
            try {
                writer.insertOnce(jobId, staging.getStagedData(jobId));
            } catch (org.springframework.dao.DuplicateKeyException e) {
                // 첫 확인 직후 다른 트랜잭션이 동일 jobId를 먼저 커밋한 경우를 방어한다.
                if (!writer.isProcessed(jobId)) throw e;
            }
        }
        // Staging 데이터 삭제는 QueueProvider의 완료 Lua 스크립트에서 원자적으로 처리한다.
        log.info("[{}] DB 반영 완료 (중복 요청 포함)", jobId);
        return true;
    }
}
