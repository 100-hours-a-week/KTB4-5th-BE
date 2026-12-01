package com.dameokja.backend.push.infrastructure;

import com.dameokja.backend.push.domain.PushEndpointPolicy;
import java.io.IOException;
import java.net.MalformedURLException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import nl.martijndwars.webpush.AbstractPushService;
import nl.martijndwars.webpush.Encoding;
import nl.martijndwars.webpush.Encrypted;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.Utils;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.bouncycastle.jce.interfaces.ECPublicKey;
import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.jws.JsonWebSignature;
import org.jose4j.jwt.JwtClaims;
import org.jose4j.jwt.NumericDate;
import org.jose4j.lang.JoseException;

// 라이브러리의 전송(PushService.sendAsync)은 전송마다 HTTP 클라이언트와 I/O 스레드를 새로 만든다.
// 그래서 암호화만 라이브러리에 맡기고, 요청 조립과 전송은 공유 HttpClient로 한다.
// 라이브러리 Notification은 알림 Entity와 이름이 같으므로 이 클래스 밖으로 노출하지 않는다.
public class WebPushRequestFactory extends AbstractPushService<WebPushRequestFactory> {
    // 라이브러리와 같은 VAPID JWT 유효기간이다.
    static final Duration TOKEN_LIFETIME = Duration.ofHours(12);
    // 유효기간이 충분히 남았을 때 새로 서명해, 발송 중 만료된 토큰을 쓰지 않게 한다.
    static final Duration TOKEN_REFRESH_INTERVAL = Duration.ofHours(1);
    // 구독 주소는 사용자가 보내므로 허용된 하위 도메인이 많아질 수 있다. 캐시가 계속 커지지 않게 상한을 둔다.
    static final int MAX_CACHED_ORIGINS = 1_000;

    private final Map<String, VapidToken> tokensByOrigin = new ConcurrentHashMap<>();
    private final Clock clock;
    private final String encodedPublicKey;
    private final String cryptoKeyHeader;

    public WebPushRequestFactory(String publicKey, String privateKey) throws GeneralSecurityException {
        this(publicKey, privateKey, Clock.systemUTC());
    }

    WebPushRequestFactory(String publicKey, String privateKey, Clock clock) throws GeneralSecurityException {
        super(publicKey, privateKey);
        // 라이브러리 prepareRequest는 요청마다 키 쌍을 검증한다. 키는 바뀌지 않으므로 생성 시 한 번만 검증한다.
        if (!Utils.verifyKeyPair(getPrivateKey(), getPublicKey())) {
            throw new IllegalStateException("VAPID 공개키와 비공개키가 짝이 맞지 않습니다.");
        }
        this.clock = clock;
        this.encodedPublicKey = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Utils.encode((ECPublicKey) getPublicKey()));
        this.cryptoKeyHeader = "p256ecdsa=" + Base64.getUrlEncoder()
                .encodeToString(Utils.encode((ECPublicKey) getPublicKey()));
    }

    // 발송을 시작하기 전(빈 생성 시)에만 호출한다. 발송 중에 바꾸면 진행 중인 서명이 옛 값으로 캐시될 수 있다.
    @Override
    public WebPushRequestFactory setSubject(String subject) {
        super.setSubject(subject);
        // sub 클레임이 바뀌면 이전 설정으로 서명한 토큰을 쓰지 않는다. 값을 바꾼 뒤 비워야 옛 값으로 다시 채워지지 않는다.
        tokensByOrigin.clear();
        return this;
    }

    HttpPost create(WebPushTarget target, String payloadJson, Duration ttl, Duration timeout)
            throws GeneralSecurityException, IOException, JoseException {
        // 등록 전에 저장된 구독도 발송 시 같은 목적지 정책으로 차단한다.
        if (!PushEndpointPolicy.isAllowed(target.endpoint())) {
            throw new IllegalArgumentException("허용되지 않은 푸시 구독 주소입니다.");
        }
        Notification notification = toNotification(target, payloadJson, ttl);
        if (notification.isGcm()) {
            // 라이브러리도 GCM API 키 없이는 보내지 않는다. 이 서비스는 GCM 키를 쓰지 않는다.
            throw new IllegalStateException("GCM 구독 주소는 지원하지 않습니다.");
        }
        // 라이브러리 기본값(aesgcm)은 초안 규격이므로 표준(RFC 8291)인 aes128gcm을 쓴다.
        // 본문 암호화는 메시지마다 임시 키를 만들어야 하므로 재사용하지 않는다.
        Encrypted encrypted = encrypt(notification.getPayload(), notification.getUserPublicKey(),
                notification.getUserAuth(), Encoding.AES128GCM);

        HttpPost request = new HttpPost(toRequestUrl(notification.getEndpoint()));
        request.setConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.of(timeout))
                .setResponseTimeout(Timeout.of(timeout)).setRedirectsEnabled(false).build());
        request.setEntity(new ByteArrayEntity(encrypted.getCiphertext(), null));
        request.setHeader("TTL", String.valueOf(notification.getTTL()));
        request.setHeader("Content-Type", "application/octet-stream");
        request.setHeader("Content-Encoding", "aes128gcm");
        request.setHeader("Authorization", authorization(notification));
        request.setHeader("Crypto-Key", cryptoKeyHeader);
        return request;
    }

    // VAPID JWT는 푸시 서비스 주소(origin)와 서버 키로만 정해지므로, 같은 주소로 가는 요청끼리 재사용한다.
    // 갱신 시점에 동시 발송 작업들이 각자 서명하지 않도록 주소별로 한 번만 서명한다.
    private String authorization(Notification notification) throws MalformedURLException, JoseException {
        String origin = notification.getOrigin();
        Instant now = clock.instant();
        if (tokensByOrigin.size() >= MAX_CACHED_ORIGINS) {
            evict(now);
        }
        try {
            VapidToken token = tokensByOrigin.compute(origin, (key, cached) ->
                    cached == null || cached.needsRefresh(now) ? new VapidToken(sign(key, now), now) : cached);
            return "vapid t=" + token.value() + ", k=" + encodedPublicKey;
        } catch (SigningFailure failure) {
            // 발송기가 서명 실패를 전송 실패로 분류하도록 원래 예외로 되돌린다.
            throw failure.getCause();
        }
    }

    int cachedOriginCount() {
        return tokensByOrigin.size();
    }

    private void evict(Instant now) {
        tokensByOrigin.values().removeIf(token -> token.needsRefresh(now));
        if (tokensByOrigin.size() >= MAX_CACHED_ORIGINS) {
            tokensByOrigin.clear();
        }
    }

    private String sign(String origin, Instant signedAt) {
        JwtClaims claims = new JwtClaims();
        claims.setAudience(origin);
        // 갱신 판단과 같은 시계로 만료 시각을 정한다.
        claims.setExpirationTime(NumericDate.fromSeconds(signedAt.plus(TOKEN_LIFETIME).getEpochSecond()));
        if (getSubject() != null) {
            claims.setSubject(getSubject());
        }
        JsonWebSignature jws = new JsonWebSignature();
        jws.setHeader("typ", "JWT");
        jws.setHeader("alg", "ES256");
        jws.setPayload(claims.toJson());
        jws.setKey(getPrivateKey());
        jws.setAlgorithmHeaderValue(AlgorithmIdentifiers.ECDSA_USING_P256_CURVE_AND_SHA256);
        try {
            return jws.getCompactSerialization();
        } catch (JoseException exception) {
            throw new SigningFailure(exception);
        }
    }

    // 라이브러리와 같이 FCM 레거시 주소를 Web Push 주소로 바꾼다.
    private String toRequestUrl(String endpoint) {
        if (endpoint.startsWith("https://fcm.googleapis.com")) {
            return endpoint.replace("fcm/send", "wp");
        }
        return endpoint;
    }

    private Notification toNotification(WebPushTarget target, String payloadJson, Duration ttl)
            throws GeneralSecurityException {
        return new Notification(target.endpoint(), target.p256dhKey(), target.authSecret(),
                payloadJson.getBytes(StandardCharsets.UTF_8), Math.toIntExact(ttl.toSeconds()));
    }

    // compute 안에서는 검사 예외를 던질 수 없어 잠시 감싼다.
    private static final class SigningFailure extends RuntimeException {
        SigningFailure(JoseException cause) {
            super(cause);
        }

        @Override
        public synchronized JoseException getCause() {
            return (JoseException) super.getCause();
        }
    }

    private record VapidToken(String value, Instant signedAt) {
        boolean needsRefresh(Instant now) {
            return !now.isBefore(signedAt.plus(TOKEN_REFRESH_INTERVAL));
        }
    }
}
