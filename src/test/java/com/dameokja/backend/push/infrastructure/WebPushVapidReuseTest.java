package com.dameokja.backend.push.infrastructure;

import java.security.Security;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebPushVapidReuseTest {
    // 테스트 전용 P-256 키 쌍이다.
    private static final String PUBLIC_KEY =
            "BBsm6R4Q8Y7zDW6IP3LwAqDKguIYBLa83eH8r18Jd9ts8Dyt3xmcoSyL91wjkGIPymgWPJZPeol1iwrLafmJczY";
    private static final String PRIVATE_KEY = "CaYwQ9blK0k4N0J-5tPLIQzYBpSJj24S6sWadUP7wCg";
    private static final String AUTH = "AAAAAAAAAAAAAAAAAAAAAA";

    @BeforeAll
    static void registerBouncyCastle() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    @Test
    void reusesTokenForSameOriginAndEncryptsEachMessage() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        WebPushRequestFactory factory = new WebPushRequestFactory(PUBLIC_KEY, PRIVATE_KEY, clock);

        HttpPost first = create(factory, "https://fcm.googleapis.com/send/a");
        HttpPost second = create(factory, "https://fcm.googleapis.com/send/b");

        assertThat(authorization(second)).isEqualTo(authorization(first));
        assertThat(second.getEntity().getContent().readAllBytes())
                .isNotEqualTo(first.getEntity().getContent().readAllBytes());
    }

    @Test
    void signsSeparateTokenPerOrigin() throws Exception {
        WebPushRequestFactory factory = new WebPushRequestFactory(PUBLIC_KEY, PRIVATE_KEY,
                new MutableClock(Instant.parse("2026-12-01T00:00:00Z")));

        HttpPost fcm = create(factory, "https://fcm.googleapis.com/send/a");
        HttpPost mozilla = create(factory, "https://updates.push.services.mozilla.com/wpush/v2/a");

        assertThat(authorization(mozilla)).isNotEqualTo(authorization(fcm));
    }

    @Test
    void signsAgainAfterRefreshInterval() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        WebPushRequestFactory factory = new WebPushRequestFactory(PUBLIC_KEY, PRIVATE_KEY, clock);
        String first = authorization(create(factory, "https://fcm.googleapis.com/send/a"));

        clock.advance(WebPushRequestFactory.TOKEN_REFRESH_INTERVAL.minusSeconds(1));
        String beforeRefresh = authorization(create(factory, "https://fcm.googleapis.com/send/a"));
        clock.advance(Duration.ofSeconds(1));
        String afterRefresh = authorization(create(factory, "https://fcm.googleapis.com/send/a"));

        assertThat(beforeRefresh).isEqualTo(first);
        assertThat(afterRefresh).isNotEqualTo(first);
    }

    @Test
    void signsAgainWhenSubjectChanges() throws Exception {
        WebPushRequestFactory factory = new WebPushRequestFactory(PUBLIC_KEY, PRIVATE_KEY,
                new MutableClock(Instant.parse("2026-12-01T00:00:00Z")));
        String withoutSubject = authorization(create(factory, "https://fcm.googleapis.com/send/a"));

        factory.setSubject("mailto:push@example.com");

        assertThat(authorization(create(factory, "https://fcm.googleapis.com/send/a"))).isNotEqualTo(withoutSubject);
    }

    @Test
    void keepsCachedOriginsWithinLimit() throws Exception {
        WebPushRequestFactory factory = new WebPushRequestFactory(PUBLIC_KEY, PRIVATE_KEY,
                new MutableClock(Instant.parse("2026-12-01T00:00:00Z")));

        for (int i = 0; i <= WebPushRequestFactory.MAX_CACHED_ORIGINS; i++) {
            create(factory, "https://wns2-" + i + ".notify.windows.com/w/?token=a");
        }

        assertThat(factory.cachedOriginCount()).isLessThanOrEqualTo(WebPushRequestFactory.MAX_CACHED_ORIGINS);
    }

    @Test
    void rejectsMismatchedKeyPairOnCreation() {
        String otherPrivateKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE";

        assertThatThrownBy(() -> new WebPushRequestFactory(PUBLIC_KEY, otherPrivateKey))
                .isInstanceOf(IllegalStateException.class);
    }

    private HttpPost create(WebPushRequestFactory factory, String endpoint) throws Exception {
        return factory.create(new WebPushTarget(endpoint, PUBLIC_KEY, AUTH), "{}", Duration.ofHours(1), Duration.ofSeconds(10));
    }

    private String authorization(HttpPost request) {
        return request.getFirstHeader("Authorization").getValue();
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
