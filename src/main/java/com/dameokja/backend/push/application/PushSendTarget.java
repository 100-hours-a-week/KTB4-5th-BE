package com.dameokja.backend.push.application;

import java.time.LocalDateTime;

// 묶음 발송기가 선점한 작업마다 한 번에 읽어 오는 발송 정보다. 발송 자격·구독 일치는 조회 조건으로 이미 확인했다.
public record PushSendTarget(
        Long jobId,
        String leaseToken,
        String payload,
        LocalDateTime expiresAt,
        LocalDateTime leaseUntil,
        Long userDeviceId,
        Long subscriptionVersion,
        String endpoint,
        String p256dhKey,
        byte[] authSecretEncrypted) {

    public LeasedJob leasedJob() {
        return new LeasedJob(jobId, leaseToken);
    }
}
