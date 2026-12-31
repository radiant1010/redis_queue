package com.test.redis.demo.queue.handler.user;

import com.test.redis.demo.config.queue.StagingManageService;
import com.test.redis.demo.queue.handler.JobProcessingException;
import com.test.redis.demo.queue.handler.JobProcessingException.Code;
import com.test.redis.demo.user.dto.UserDTO;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MockUserAddHandlerTest {
    @SuppressWarnings("unchecked")
    @Test
    void failedNotificationDoesNotChangeTerminalJobFailure() {
        StagingManageService<UserDTO> staging = mock(StagingManageService.class);
        UserJobClient client = mock(UserJobClient.class);
        FailureNotification notification = mock(FailureNotification.class);
        when(staging.getStagedData("job")).thenReturn(List.of(new UserDTO("fail@example.invalid", "Fixture")));
        doThrow(new JobProcessingException(Code.UPSTREAM_4XX)).when(client).execute(eq("job"), anyList());
        doThrow(new IllegalStateException("mail down")).when(notification).notifyFailure(anyString(), anyString());
        assertThatThrownBy(() -> new MockUserAddHandler(staging, client, notification).process("job"))
                .hasMessage("UPSTREAM_4XX"); // DLQ에 표시되는 실패 코드
        verify(notification, times(1)).notifyFailure("job", "UPSTREAM_4XX");
    }

    @SuppressWarnings("unchecked")
    @Test
    void unclassifiedClientErrorKeepsItsOriginSoTheLogCanPointToIt() {
        UserJobClient client = mock(UserJobClient.class);
        FailureNotification notification = mock(FailureNotification.class);
        var unexpected = new IllegalStateException("rejected private@example.com");
        doThrow(unexpected).when(client).execute(eq("job"), any());
        assertThatThrownBy(() -> new MockUserAddHandler(mock(StagingManageService.class), client, notification).process("job"))
                .isSameAs(unexpected);
        verify(notification).notifyFailure("job", "IllegalStateException");
    }

    @SuppressWarnings("unchecked")
    @Test
    void shutdownInterruptionDoesNotProduceFailureMail() {
        StagingManageService<UserDTO> staging = mock(StagingManageService.class);
        UserJobClient client = mock(UserJobClient.class);
        FailureNotification notification = mock(FailureNotification.class);
        doAnswer(invocation -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }).when(client).execute(eq("job"), any());
        try {
            assertThatThrownBy(() -> new MockUserAddHandler(staging, client, notification).process("job"))
                    .hasMessage("CLIENT_INTERRUPTED");
            verifyNoInteractions(notification);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void recoverFixtureFailsOnceAndSucceedsWhenTheSameJobIsRetried() {
        MockUserJobClient client = new MockUserJobClient(0);
        List<UserDTO> users = List.of(new UserDTO("recover@example.invalid", "Fixture"));
        assertFailure(client, "job", users, Code.UPSTREAM_TIMEOUT, true);
        assertThatCode(() -> client.execute("job", users)).doesNotThrowAnyException();
        assertFailure(client, "other-job", users, Code.UPSTREAM_TIMEOUT, true);
    }

    @Test
    void mockClientClassifiesTransientAndPermanentFailures() {
        MockUserJobClient client = new MockUserJobClient(0);
        assertFailure(client, "job", List.of(new UserDTO("fail@example.invalid", "Fixture")), Code.UPSTREAM_5XX, true);
        assertFailure(client, "job", List.of(new UserDTO("reject@example.invalid", "Fixture")), Code.UPSTREAM_4XX, false);
        assertFailure(client, "job", null, Code.MISSING_STAGING, false);
        assertFailure(client, "job", List.of(), Code.EMPTY_DATA, false);
    }

    private static void assertFailure(UserJobClient client, String jobId, List<UserDTO> users, Code code, boolean retryable) {
        assertThatThrownBy(() -> client.execute(jobId, users))
                .isInstanceOfSatisfying(JobProcessingException.class, e -> assertThat(e.getCode()).isEqualTo(code));
        assertThat(code.isRetryable()).isEqualTo(retryable);
    }
}
