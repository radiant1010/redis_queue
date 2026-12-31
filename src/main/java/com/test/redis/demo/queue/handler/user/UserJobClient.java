package com.test.redis.demo.queue.handler.user;

import com.test.redis.demo.user.dto.UserDTO;
import java.util.List;

/**
 * 실서비스 WebClient 구현체는 재시도를 포함한 최종 완료까지 대기한 뒤 반환해야 한다.
 * 최종 실패는 UPSTREAM_TIMEOUT, UPSTREAM_5XX, UPSTREAM_4XX 중 하나의 JobProcessingException으로 알린다.
 */
public interface UserJobClient {
    void execute(String jobId, List<UserDTO> users);
}
