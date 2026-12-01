package com.dameokja.backend.push.application;

import com.dameokja.backend.push.infrastructure.PushBatchJobRepository;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PushAcceptRecorderTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 8, 0);

    private final PushBatchJobRepository repository = mock(PushBatchJobRepository.class);
    private final PushNotificationUpdater updater = mock(PushNotificationUpdater.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    PushAcceptRecorderTest() {
        TransactionStatus status = new SimpleTransactionStatus();
        when(transactionManager.getTransaction(any())).thenReturn(status);
    }

    @Test
    void savesCollectedResultsInOneBatch() throws Exception {
        PushAcceptRecorder recorder = recorder();
        recorder.start();
        LeasedJob first = new LeasedJob(1L, "token");
        LeasedJob second = new LeasedJob(2L, "token");

        recorder.record(first, NOW);
        recorder.record(second, NOW);

        verify(repository, timeout(2_000)).acceptLeasedPushJobs(List.of(
                new AcceptedPushJob(first, NOW), new AcceptedPushJob(second, NOW)));
        verify(updater, never()).accept(any(LeasedJob.class), any());
        recorder.stop();
    }

    @Test
    void fallsBackToSingleSavesWhenBatchFails() {
        PushAcceptRecorder recorder = recorder();
        when(repository.acceptLeasedPushJobs(anyList())).thenThrow(new IllegalStateException("db"));
        LeasedJob first = new LeasedJob(1L, "token");
        LeasedJob second = new LeasedJob(2L, "token");

        recorder.flush(List.of(new AcceptedPushJob(first, NOW), new AcceptedPushJob(second, NOW)));

        verify(updater).accept(first, NOW);
        verify(updater).accept(second, NOW);
    }

    @Test
    void savesDirectlyAfterStopped() throws Exception {
        PushAcceptRecorder recorder = recorder();
        recorder.start();
        recorder.stop();
        LeasedJob job = new LeasedJob(1L, "token");

        recorder.record(job, NOW);

        verify(updater).accept(job, NOW);
    }

    @Test
    void savesDirectlyWhenTheQueueFallsBehind() {
        PushAcceptRecorder recorder = new PushAcceptRecorder(repository, updater, transactionManager, 1, Duration.ofMillis(50));
        recorder.startWithoutWriterForTest();
        for (long id = 1; id <= 5; id++) {
            recorder.record(new LeasedJob(id, "token"), NOW);
        }
        LeasedJob overflow = new LeasedJob(6L, "token");

        recorder.record(overflow, NOW);

        verify(updater).accept(overflow, NOW);
    }

    private PushAcceptRecorder recorder() {
        return new PushAcceptRecorder(repository, updater, transactionManager, 200, Duration.ofMillis(50));
    }
}
