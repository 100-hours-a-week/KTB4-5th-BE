package com.dameokja.backend.push.application;

import com.dameokja.backend.push.infrastructure.PushBatchJobRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 발송 작업마다 수락 결과를 짧은 트랜잭션으로 저장하면 DB 왕복과 커밋이 작업 수만큼 생긴다.
 * 수락 결과를 잠시 모아 한 트랜잭션·한 번의 JDBC 배치로 저장한다.
 * 묶음 저장이 실패하면 같은 결과를 작업마다 단건 경로로 다시 저장한다.
 */
@Slf4j
@Component
public class PushAcceptRecorder {
    private final PushBatchJobRepository batchRepository;
    private final PushNotificationUpdater pushNotificationUpdater;
    private final TransactionTemplate transaction;
    private final int maxBatchSize;
    private final Duration flushInterval;
    private final BlockingQueue<AcceptedPushJob> pending = new LinkedBlockingQueue<>();
    private volatile boolean running;
    private Thread writer;

    public PushAcceptRecorder(PushBatchJobRepository batchRepository, PushNotificationUpdater pushNotificationUpdater,
            PlatformTransactionManager transactionManager,
            @Value("${push.dispatch.accept-batch.max-size:200}") int maxBatchSize,
            @Value("${push.dispatch.accept-batch.flush-interval:20ms}") Duration flushInterval) {
        this.batchRepository = batchRepository;
        this.pushNotificationUpdater = pushNotificationUpdater;
        this.transaction = new TransactionTemplate(transactionManager);
        this.maxBatchSize = maxBatchSize;
        this.flushInterval = flushInterval;
    }

    @PostConstruct
    void start() {
        running = true;
        writer = Thread.ofPlatform().name("push-accept-recorder").daemon().start(this::writeLoop);
    }

    public void record(LeasedJob job, LocalDateTime acceptedAt) {
        if (!running) {
            // 종료 중에는 모으지 않고 바로 저장해 결과를 잃지 않는다.
            pushNotificationUpdater.accept(job, acceptedAt);
            return;
        }
        pending.add(new AcceptedPushJob(job, acceptedAt));
    }

    private void writeLoop() {
        List<AcceptedPushJob> batch = new ArrayList<>(maxBatchSize);
        while (running || !pending.isEmpty()) {
            try {
                AcceptedPushJob first = pending.poll(flushInterval.toMillis(), TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                collectUntilFullOrDue(batch);
                flush(List.copyOf(batch));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            } finally {
                batch.clear();
            }
        }
        drainRemaining();
    }

    private void collectUntilFullOrDue(List<AcceptedPushJob> batch) throws InterruptedException {
        long dueAt = System.nanoTime() + flushInterval.toNanos();
        while (batch.size() < maxBatchSize) {
            long remaining = dueAt - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            AcceptedPushJob next = pending.poll(remaining, TimeUnit.NANOSECONDS);
            if (next == null) {
                return;
            }
            batch.add(next);
        }
    }

    void flush(List<AcceptedPushJob> batch) {
        if (batch.isEmpty()) {
            return;
        }
        try {
            transaction.executeWithoutResult(status -> batchRepository.acceptLeasedPushJobs(batch));
        } catch (RuntimeException exception) {
            log.warn("푸시 수락 결과 묶음 저장에 실패해 작업마다 다시 저장합니다. count={}", batch.size(), exception);
            batch.forEach(this::recordOne);
        }
    }

    private void recordOne(AcceptedPushJob accepted) {
        try {
            pushNotificationUpdater.accept(accepted.job(), accepted.acceptedAt());
        } catch (RuntimeException exception) {
            // 저장하지 못한 작업은 선점이 끝난 뒤 다시 선점되어 재발송될 수 있다(기존 단건 경로와 같은 한계).
            log.error("푸시 수락 결과를 저장하지 못했습니다. pushNotificationId={}", accepted.job().jobId(), exception);
        }
    }

    private void drainRemaining() {
        List<AcceptedPushJob> rest = new ArrayList<>();
        pending.drainTo(rest);
        for (int from = 0; from < rest.size(); from += maxBatchSize) {
            flush(rest.subList(from, Math.min(rest.size(), from + maxBatchSize)));
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        if (writer != null) {
            writer.join(Duration.ofSeconds(10));
        }
        // 멈추는 사이에 들어온 결과까지 저장한다.
        drainRemaining();
    }
}
