package com.test.redis.demo.config.queue;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.test.redis.demo.queue.key.JobType;
import com.test.redis.demo.queue.key.QueueType;
import com.test.redis.demo.queue.provider.QueueProvider;
import com.test.redis.demo.user.dto.UserDTO;
import com.test.redis.demo.util.SystemUtil;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

// Redis Staging Queue 작업 등록 프리셋 셋업
@Configuration
public class JobHandlerConfiguration {

    // 사용자 작업 Staging 관리 Bean 등록
    @Bean
    public StagingManageService<UserDTO> userStagingService(
            SystemUtil systemUtil,
            QueueProvider queueProvider,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper
    ) {
        return new StagingManageService<>(
                systemUtil,
                queueProvider,
                redisTemplate,
                objectMapper,
                QueueType.USER,
                JobType.USER_ADD,
                new TypeReference<List<UserDTO>>() {
                }
        );
    }
}
