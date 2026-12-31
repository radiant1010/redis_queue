package com.test.redis.demo.queue.handler.user;

import com.test.redis.demo.config.queue.StagingManageService;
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
        doThrow(new IllegalStateException("exhausted")).when(client).execute(eq("job"), anyList());
        doThrow(new IllegalStateException("mail down")).when(notification).notifyFailure(anyString(), anyString());
        assertThatThrownBy(() -> new MockUserAddHandler(staging, client, notification).process("job"))
                .hasMessage("CLIENT_CALL_FAILED"); // This code becomes the failure reason shown in the DLQ.
        verify(notification, times(1)).notifyFailure(eq("job"), anyString());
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
        assertThatThrownBy(() -> client.execute("job", users)).hasMessage("MOCK_RETRIES_EXHAUSTED");
        assertThatCode(() -> client.execute("job", users)).doesNotThrowAnyException();
        assertThatThrownBy(() -> client.execute("other-job", users)).hasMessage("MOCK_RETRIES_EXHAUSTED");
    }
}
