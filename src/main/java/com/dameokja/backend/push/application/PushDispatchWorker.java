package com.dameokja.backend.push.application;

import com.dameokja.backend.global.util.BusinessTime;
import com.dameokja.backend.push.domain.LeaseDuration;
import com.dameokja.backend.push.domain.PushNotification;
import com.dameokja.backend.push.domain.PushNotificationErrorCode;
import com.dameokja.backend.push.domain.PushNotificationKind;
import com.dameokja.backend.push.infrastructure.PushBatchJobRepository;
import com.dameokja.backend.push.infrastructure.PushNotificationRepository;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PushDispatchWorker {
    private final PushLeaseService leaseService;
    private final PushNotificationRepository repository;
    private final PushNotificationUpdater pushNotificationUpdater;
    private final PushSendService pushSendService;
    private final Clock clock;
    private final WorkerSlots slots;
    @Value("${push.dispatch.lease-duration}")
    private final Duration leaseDuration;
    private final PushBatchJobRepository batchRepository;
    private final PushAcceptRecorder acceptRecorder;
    // 묶음 발송기(선점 묶음 자격·구독 조회 1회 + 수락 결과 묶음 저장)를 끄면 모든 작업을 단건 경로로 보낸다.
    @Value("${push.dispatch.batch.enabled:true}")
    private final boolean batchEnabled;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public synchronized List<LeasedJob> poll() {
        int freeSlotCount = slots.freeSlotCount();
        List<LeasedJob> leasedJobs = leaseJobs(freeSlotCount);
        slots.occupy(leasedJobs.size());
        Map<Long, PushSendTarget> targets = findSendTargets(leasedJobs);
        leasedJobs.forEach(job -> start(job, targets.get(job.jobId())));
        return leasedJobs;
    }

    // 선점한 작업들의 발송 자격·구독을 쿼리 한 번으로 읽는다. 결과에 없는 작업은 단건 경로가 사유를 판단한다.
    private Map<Long, PushSendTarget> findSendTargets(List<LeasedJob> leasedJobs) {
        if (!batchEnabled || leasedJobs.isEmpty()) {
            return Map.of();
        }
        try {
            String leaseToken = leasedJobs.getFirst().leaseToken();
            return batchRepository.findSendableInboxTargets(leasedJobs, leaseToken, BusinessTime.now(clock)).stream()
                    .collect(Collectors.toMap(PushSendTarget::jobId, Function.identity()));
        } catch (RuntimeException exception) {
            log.warn("푸시 발송 대상 묶음 조회에 실패해 작업마다 조회합니다. count={}", leasedJobs.size(), exception);
            return Map.of();
        }
    }

    public List<LeasedJob> leaseJobs(int maxJobCount) {
        return leaseService.lease(maxJobCount, new LeaseDuration(leaseDuration));
    }

    private void start(LeasedJob job, PushSendTarget target) {
        try {
            executor.execute(() -> run(job, target));
        } catch (RejectedExecutionException exception) {
            // 작업이 시작되지 못했으므로 미리 늘린 슬롯 수를 여기서 되돌린다.
            slots.release();
            log.error("푸시 작업을 실행기에 등록하지 못했습니다. pushNotificationId={}", job.jobId(), exception);
        }
    }

    private void run(LeasedJob job, PushSendTarget target) {
        try {
            if (target == null) {
                sendAndRecord(job);
            } else {
                sendAndRecord(target);
            }
        } catch (RuntimeException exception) {
            log.error("푸시 발송 작업을 처리하지 못했습니다. pushNotificationId={}", job.jobId(), exception);
        } finally {
            slots.release();
        }
    }

    private void sendAndRecord(PushSendTarget target) {
        LeasedJob leasedJob = target.leasedJob();
        LocalDateTime sendAt = BusinessTime.now(clock);
        if (!sendAt.isBefore(target.leaseUntil())) {
            return;
        }
        if (!sendAt.isBefore(target.expiresAt())) {
            pushNotificationUpdater.expire(leasedJob, sendAt);
            return;
        }
        PushSendResult result = send(target, sendAt);
        LocalDateTime completedAt = BusinessTime.now(clock);
        switch (result) {
            case ACCEPTED -> acceptRecorder.record(leasedJob, completedAt);
            case UNAVAILABLE -> pushNotificationUpdater.cancel(leasedJob,
                    PushNotificationErrorCode.SUBSCRIPTION_UNAVAILABLE, completedAt);
            // 재시도 규칙은 엔티티가 계산하므로 실패한 작업만 단건으로 다시 읽는다.
            case FAILED -> repository.findLeasedPushJob(leasedJob.jobId(), leasedJob.leaseToken(), completedAt)
                    .ifPresent(job -> pushNotificationUpdater.fail(leasedJob, job, completedAt));
        }
    }

    private PushSendResult send(PushSendTarget target, LocalDateTime sendAt) {
        Duration ttl = Duration.between(sendAt, target.expiresAt());
        try {
            return pushSendService.send(target, ttl);
        } catch (RuntimeException exception) {
            log.warn("푸시를 전송하지 못했습니다. pushNotificationId={}", target.jobId(), exception);
            return PushSendResult.FAILED;
        }
    }

    private void sendAndRecord(LeasedJob leasedJob) {
        repository.findLeasedPushJob(leasedJob.jobId(), leasedJob.leaseToken(), BusinessTime.now(clock))
                .ifPresent(job -> sendAndRecord(leasedJob, job));
    }

    private void sendAndRecord(LeasedJob leasedJob, PushNotification job) {
        if (!canSend(leasedJob, job)) {
            return;
        }
        LocalDateTime sendAt = BusinessTime.now(clock);
        if (!sendAt.isBefore(job.getLeaseUntil())) {
            return;
        }
        // 자격 조회에 걸린 시간까지 반영해 전송 직전의 남은 발송 기한을 판단한다.
        if (job.isExpired(sendAt)) {
            pushNotificationUpdater.expire(leasedJob, sendAt);
            return;
        }
        PushSendResult result = send(job, sendAt);
        recordResult(leasedJob, job, result);
    }

    private boolean canSend(LeasedJob leasedJob, PushNotification job) {
        LocalDateTime checkedAt = BusinessTime.now(clock);
        if (job.isExpired(checkedAt)) {
            pushNotificationUpdater.expire(leasedJob, checkedAt);
            return false;
        }
        if (!job.matchesSubscription(job.getUserDevice())) {
            pushNotificationUpdater.cancel(leasedJob, PushNotificationErrorCode.SUBSCRIPTION_UNAVAILABLE, checkedAt);
            return false;
        }
        if (!canReceive(job)) {
            pushNotificationUpdater.cancel(leasedJob, PushNotificationErrorCode.RECIPIENT_UNAVAILABLE, BusinessTime.now(clock));
            return false;
        }
        return true;
    }

    private boolean canReceive(PushNotification job) {
        if (job.getKind() == PushNotificationKind.ANALYSIS) {
            return repository.canReceiveAnalysisPush(job.getId());
        }
        return repository.canReceiveExpirationPush(job.getUser().getId(), job.getRefrigerator().getId());
    }

    private PushSendResult send(PushNotification job, LocalDateTime sendAt) {
        Duration ttl = Duration.between(sendAt, job.getExpiresAt());
        try {
            return pushSendService.send(job, ttl);
        } catch (RuntimeException exception) {
            log.warn("푸시를 전송하지 못했습니다. pushNotificationId={}", job.getId(), exception);
            return PushSendResult.FAILED;
        }
    }

    private void recordResult(LeasedJob leasedJob, PushNotification job, PushSendResult result) {
        LocalDateTime completedAt = BusinessTime.now(clock);
        switch (result) {
            case ACCEPTED -> pushNotificationUpdater.accept(leasedJob, completedAt);
            case UNAVAILABLE -> pushNotificationUpdater.cancel(leasedJob,
                    PushNotificationErrorCode.SUBSCRIPTION_UNAVAILABLE, completedAt);
            case FAILED -> pushNotificationUpdater.fail(leasedJob, job, completedAt);
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }
}
