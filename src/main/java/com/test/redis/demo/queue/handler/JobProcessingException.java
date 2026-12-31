package com.test.redis.demo.queue.handler;

/** 운영 메타데이터에 안전하게 기록할 수 있는 실패 코드 예외 (사용자 입력값은 포함하지 않는다). */
public class JobProcessingException extends IllegalArgumentException {
    public enum Code {
        // 영구 실패: 데이터나 코드를 고치기 전에는 다시 실행해도 실패한다.
        MISSING_STAGING(false), EMPTY_DATA(false), INVALID_USER(false), UPSTREAM_4XX(false), HANDLER_NOT_FOUND(false),
        // 일시 실패: 연동 대상이 복구되면 같은 데이터로 성공할 수 있다.
        UPSTREAM_TIMEOUT(true), UPSTREAM_5XX(true),
        // 원인 미상: 영구 실패로 단정할 수 없어 재처리를 허용한다.
        HANDLER_RETURNED_FALSE(true);

        private final boolean retryable;

        Code(boolean retryable) { this.retryable = retryable; }

        public boolean isRetryable() { return retryable; }
    }

    private final Code code;

    public JobProcessingException(Code code) {
        super(code.name());
        this.code = code;
    }

    public Code getCode() { return code; }

    /** 예외 메시지에는 입력값이 섞일 수 있어, 분류되지 않은 예외는 클래스 이름만 사용한다. */
    public static String reasonOf(Exception e) {
        return e instanceof JobProcessingException failure ? failure.code.name() : e.getClass().getSimpleName();
    }

    /** 분류되지 않은 예외는 영구 실패로 단정할 수 없어 재처리를 허용한다. */
    public static boolean isRetryable(Exception e) {
        return !(e instanceof JobProcessingException failure) || failure.code.retryable;
    }
}
