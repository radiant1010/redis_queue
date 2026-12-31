package com.test.redis.demo.queue.provider;

/** This instance no longer owns the job or the queue lease. The current holder decides the outcome. */
public class ClaimLostException extends IllegalStateException {
    public ClaimLostException() { super("Job state conflict: claim or queue lease lost"); }
}
