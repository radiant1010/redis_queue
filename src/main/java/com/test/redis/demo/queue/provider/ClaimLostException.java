package com.test.redis.demo.queue.provider;

/** 작업 소유권 또는 큐 Lease 락을 상실했을 때 발생한다. */
public class ClaimLostException extends IllegalStateException {
    public ClaimLostException() { super("Job state conflict: claim or queue lease lost"); }
}
