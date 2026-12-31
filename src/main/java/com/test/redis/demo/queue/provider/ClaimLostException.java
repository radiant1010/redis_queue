package com.test.redis.demo.queue.provider;

/** 작업 소유권(Claim) 또는 큐 Lease를 잃었을 때 발생한다. */
public class ClaimLostException extends IllegalStateException {
    public ClaimLostException() { super("Job state conflict: claim or queue lease lost"); }
}
