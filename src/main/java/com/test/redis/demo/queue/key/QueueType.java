package com.test.redis.demo.queue.key;

import lombok.Getter;

@Getter
public enum QueueType {
    USER("queue:staging:user-jobs",
            "queue:pending:user-jobs",
            "queue:processing:user-jobs",
            "queue:dlq:user-jobs",
            "queue:lease:user-jobs");

    private final String stagingKey; // 데이터 처리를 위한 임시 저장소 키
    private final String pendingKey; // 큐에 등록하여 잠시 대기중인 상태를 나타내는 키
    private final String processingKey; // 작업 처리중인 작업 목록 키
    private final String dlqKey; // 작업 실패 목록 키
    private final String leaseKey; // 작업을 소비할 수 있는 인스턴스 하나를 정하는 임대 락 키

    QueueType(String stagingKey, String pendingKey, String processingKey, String dlqKey, String leaseKey) {
        this.stagingKey = stagingKey;
        this.pendingKey = pendingKey;
        this.processingKey = processingKey;
        this.dlqKey = dlqKey;
        this.leaseKey = leaseKey;
    }
}
