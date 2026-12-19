package com.dameokja.backend.push.application;

import com.dameokja.backend.global.exception.CustomException;
import com.dameokja.backend.global.security.PushAuthEncryptor;
import com.dameokja.backend.push.domain.PushNotification;
import com.dameokja.backend.push.domain.UserDevice;
import com.dameokja.backend.push.domain.UserDeviceStatus;
import com.dameokja.backend.push.exception.PushExceptionCode;
import com.dameokja.backend.push.infrastructure.UserDeviceRepository;
import com.dameokja.backend.push.infrastructure.WebPushResult;
import com.dameokja.backend.push.infrastructure.WebPushSender;
import com.dameokja.backend.push.infrastructure.WebPushTarget;
import com.dameokja.backend.user.application.access.UserAccessService;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

// 전송은 응답을 최대 10초까지 기다리므로, 그동안 DB 트랜잭션과 커넥션을 잡지 않도록 @Transactional을 두지 않는다.
@Service
@RequiredArgsConstructor
public class PushSendService {
    private final UserDeviceRepository userDeviceRepository;
    private final PushAuthEncryptor pushAuthEncryptor;
    private final WebPushSender webPushSender;
    private final PushSubscriptionService pushSubscriptionService;
    private final UserAccessService userAccessService;

    // 시스템이 알림 대상 기기로 보낼 때 호출하므로 사용자 활성 여부와 소유자를 검증하지 않는다.
    public PushSendResult send(Long userDeviceId, String payloadJson, Duration ttl) {
        return send(getDevice(userDeviceId), payloadJson, ttl);
    }

    public PushSendResult send(PushNotification job, Duration ttl) {
        // 워커 조회 이후 변경된 구독으로 옛 작업의 payload를 보내지 않도록 다시 읽는다.
        return userDeviceRepository.findMatchingSubscription(job.getUserDevice().getId(),
                        job.getSubscriptionVersion(), job.getUser().getId())
                .map(device -> send(job, device, ttl))
                .orElse(PushSendResult.UNAVAILABLE);
    }

    // 묶음 발송기 경로. 자격·구독 일치는 묶음 조회 조건으로 확인했으므로 구독을 다시 읽지 않는다.
    // 묶음 조회와 전송 사이(같은 선점 안, 보통 수 ms)에 바뀐 구독·수신 설정은 이 전송에 반영되지 않는다.
    // 대신 구독 만료 응답은 전송한 구독 버전이 같을 때만 무효화한다.
    public PushSendResult send(PushSendTarget target, Duration ttl) {
        WebPushTarget webPushTarget = new WebPushTarget(target.endpoint(), target.p256dhKey(),
                pushAuthEncryptor.decrypt(target.authSecretEncrypted()));
        WebPushResult result = webPushSender.send(webPushTarget, target.payload(), ttl);
        if (result == WebPushResult.EXPIRED) {
            pushSubscriptionService.invalidate(target.userDeviceId(), target.subscriptionVersion());
        }
        return toSendResult(result);
    }

    // 로컬 수동 검증용 PushTestController(push.test-api.enabled=true)에서만 호출하기 위해 추가했다.
    // 사용자가 요청하는 발송이므로 사용자 활성 여부와 구독 소유자를 검증한다.
    public PushSendResult sendToOwnDevice(Long userId, Long userDeviceId, String payloadJson, Duration ttl) {
        userAccessService.validateActive(userId);
        UserDevice device = getDevice(userDeviceId);
        if (!device.getUser().getId().equals(userId)) {
            throw new CustomException(PushExceptionCode.SUBSCRIPTION_FORBIDDEN);
        }
        return send(device, payloadJson, ttl);
    }

    private UserDevice getDevice(Long userDeviceId) {
        return userDeviceRepository.findById(userDeviceId)
                .orElseThrow(() -> new CustomException(PushExceptionCode.SUBSCRIPTION_NOT_FOUND));
    }

    private PushSendResult send(UserDevice device, String payloadJson, Duration ttl) {
        if (device.getStatus() != UserDeviceStatus.ACTIVE) {
            return PushSendResult.UNAVAILABLE;
        }
        WebPushResult result = webPushSender.send(toTarget(device), payloadJson, ttl);
        if (result == WebPushResult.EXPIRED) {
            pushSubscriptionService.invalidate(device.getId());
        }
        return toSendResult(result);
    }

    private PushSendResult send(PushNotification job, UserDevice device, Duration ttl) {
        WebPushResult result = webPushSender.send(toTarget(device), job.getPayload(), ttl);
        if (result == WebPushResult.EXPIRED) {
            pushSubscriptionService.invalidate(device.getId(), job.getSubscriptionVersion());
        }
        return toSendResult(result);
    }

    private PushSendResult toSendResult(WebPushResult result) {
        return switch (result) {
            case SUCCESS -> PushSendResult.ACCEPTED;
            case EXPIRED -> PushSendResult.UNAVAILABLE;
            case FAILED -> PushSendResult.FAILED;
        };
    }

    private WebPushTarget toTarget(UserDevice device) {
        String authSecret = pushAuthEncryptor.decrypt(device.getAuthSecretEncrypted());
        return new WebPushTarget(device.getEndpoint(), device.getP256dhKey(), authSecret);
    }
}
