package com.test.redis.demo.queue.consumer;

// 큐 소비 및 정상 종료(Graceful Shutdown) 제어 인터페이스
public interface JobConsumer {
    void start();
    void consume();
    void stop();
    default void abort() { stop(); }
}
