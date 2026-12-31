package com.test.redis.demo.queue.handler.user;

/** 최종 실패 알림 어댑터 (실서비스 연동 시 사내 메일 서비스 구현체로 교체한다). */
public interface FailureNotification {
    void notifyFailure(String jobId, String reason);
}
