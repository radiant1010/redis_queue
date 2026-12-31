package com.test.redis.demo.queue.handler;

/** 운영 메타데이터에 안전하게 기록할 수 있는 실패 코드 예외 (사용자 입력값은 포함하지 않는다). */
public class JobProcessingException extends IllegalArgumentException {
    public enum Code { MISSING_STAGING, EMPTY_DATA, INVALID_USER, CLIENT_CALL_FAILED }
    private final Code code;

    public JobProcessingException(Code code) {
        super(code.name());
        this.code = code;
    }

    public Code getCode() { return code; }
}
