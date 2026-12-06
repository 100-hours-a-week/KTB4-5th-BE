package com.dameokja.backend.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.dameokja.backend.notification.infrastructure.ExpirationCheckRepository;
import com.dameokja.backend.notification.infrastructure.kafka.ExpirationCheckKafkaConfiguration;
import com.dameokja.backend.notification.infrastructure.kafka.ExpirationCheckKafkaListener;
import com.dameokja.backend.notification.infrastructure.kafka.ExpirationCheckPublisher;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.kafka.KafkaContainer;

@Import({ExpirationCheckRepository.class, ExpirationCheckProcessor.class, ExpirationCheckKafkaConfiguration.class,
        ExpirationCheckKafkaListener.class, ExpirationCheckPublisher.class})
@ImportAutoConfiguration(KafkaAutoConfiguration.class)
@TestPropertySource(properties = {"notification.expiration-kafka.enabled=true", "spring.kafka.listener.auto-startup=true"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExpirationCheckDltIntegrationTest extends NotificationGenerationTestSupport {
    private static final String TOPIC = "test.dameokja.inventory.expiration-check.requested.v1";
    private static final String GROUP = "test-expiration-check";
    private static final TopicPartition PARTITION = new TopicPartition(TOPIC, 0);
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.1");

    @Autowired private ExpirationCheckRepository checks;
    @Autowired private ExpirationCheckPublisher publisher;
    @MockitoSpyBean(name = "expirationDltTemplate")
    private KafkaTemplate<Object, Object> rawKafka;

    @DynamicPropertySource
    static void kafka(DynamicPropertyRegistry registry) throws Exception {
        KAFKA.start();
        try (AdminClient admin = admin()) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1), new NewTopic(TOPIC + ".DLT", 1, (short) 1))).all().get(20, TimeUnit.SECONDS);
        }
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("notification.expiration-kafka.topic", () -> TOPIC);
        registry.add("notification.expiration-kafka.group-id", () -> GROUP);
    }

    @AfterEach
    void clearReservations() {
        jdbc.execute("DROP TRIGGER IF EXISTS reject_expiration_publish");
        jdbc.update("DELETE FROM expiration_checks WHERE refrigerator_id BETWEEN ? AND ?", FRIDGE, FRIDGE + 7);
        jdbc.execute("DROP TRIGGER IF EXISTS fail_first_fridge");
    }

    @Test
    void failedFridgeGoesToDltAndReplayStoresOneNotification() throws Exception {
        try (var dlt = dltConsumer()) {
            long initialOffset = committedOffset();
            for (int trial = 1; trial <= 3; trial++) {
                exerciseFailureAndRecovery(dlt, trial, initialOffset + (trial - 1) * 4L);
            }
        }
    }

    @Test
    void dltPublicationFailureKeepsOriginalOffsetAndBlocksFollowingRecord() throws Exception {
        long first = FRIDGE + 6;
        long second = first + 1;
        prepareFridges(first, second);
        blockFirstFridge(first);
        long initialOffset = committedOffset();
        AtomicInteger failures = rejectDltPublications();
        try (var dlt = dltConsumer()) {
            publish(first);
            publish(second);
            await().atMost(Duration.ofSeconds(25)).until(() -> failures.get() > 0);
            assertThat(committedOffset()).isEqualTo(initialOffset);
            assertThat(messages(second)).isEmpty();
            reset(rawKafka);
            awaitCommittedOffset(initialOffset + 2);
            assertThat(readFailure(dlt, first).key()).isEqualTo(Long.toString(first));
            assertThat(messages(first)).isEmpty();
            assertThat(messages(second)).hasSize(1);
        } finally {
            reset(rawKafka);
            jdbc.execute("DROP TRIGGER IF EXISTS fail_first_fridge");
        }
    }

    private AtomicInteger rejectDltPublications() {
        var failures = new AtomicInteger();
        doAnswer(invocation -> {
            failures.incrementAndGet();
            return CompletableFuture.failedFuture(new IllegalStateException("DLT unavailable"));
        }).when(rawKafka).send(ArgumentMatchers.<ProducerRecord<Object, Object>>any());
        return failures;
    }

    private long committedOffset() throws Exception {
        try (AdminClient admin = admin()) {
            var offset = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata()
                    .get(5, TimeUnit.SECONDS).get(PARTITION);
            return offset == null ? 0 : offset.offset();
        }
    }

    private void exerciseFailureAndRecovery(KafkaConsumer<String, String> dlt, int trial, long initialOffset) throws Exception {
        long first = FRIDGE + (trial - 1) * 2L;
        long second = first + 1;
        prepareFridges(first, second);
        blockFirstFridge(first);
        ConsumerRecord<String, String> failure;
        try {
            long start = System.nanoTime();
            publish(first);
            publish(second);
            awaitCommittedOffset(initialOffset + 2);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(messages(first)).isEmpty();
            assertThat(messages(second)).hasSize(1);
            failure = readFailure(dlt, first);
            assertThat(failure.partition()).isZero();
            assertThat(elapsed).isGreaterThanOrEqualTo(15_000L);
            System.out.printf("DLT_PROBE trial=%d A=0 B=1 elapsed_ms=%d dlt_partition=%d dlt_offset=%d%n",
                    trial, elapsed, failure.partition(), failure.offset());
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS fail_first_fridge");
        }
        replayAndCheck(failure, first, initialOffset + 3);
        replayAndCheck(failure, first, initialOffset + 4);
        System.out.printf("REPLAY_PROBE trial=%d A=1 recipient=1 push_job=1 committed=%d%n", trial, initialOffset + 4);
    }

    private void prepareFridges(long first, long second) {
        if (first != FRIDGE) {
            refrigerator(first);
            member(first, first, true);
        }
        refrigerator(second);
        member(second, second, true);
        ingredient(first, first, "우유", 0, first);
        ingredient(second, second, "달걀", 0, second);
        jdbc.update("INSERT INTO notification_preferences(user_id, type, is_enabled) VALUES (?, 'EXPIRATION', true)", first);
        jdbc.update("INSERT INTO user_devices(endpoint,p256dh_key,auth_secret_encrypted,encryption_key_version,"
                + "vapid_key_version,status,created_at,updated_at,user_id) "
                + "VALUES (?,'p256dh','secret','v1','v1','ACTIVE',NOW(6),NOW(6),?)", "https://example.test/" + first, first);
    }

    private void blockFirstFridge(long first) {
        jdbc.execute("CREATE TRIGGER fail_first_fridge BEFORE INSERT ON notifications FOR EACH ROW "
                + "BEGIN IF NEW.refrigerator_id = " + first + " THEN SIGNAL SQLSTATE '45000' "
                + "SET MESSAGE_TEXT='first_fridge_write_failure'; END IF; END");
    }

    private void publish(long refrigerator) {
        checks.reserve(TODAY, refrigerator);
        publisher.publishPending();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(isPublished(refrigerator)).isTrue());
    }

    private KafkaConsumer<String, String> dltConsumer() {
        var consumer = new KafkaConsumer<String, String>(Map.of(
                "bootstrap.servers", KAFKA.getBootstrapServers()), new StringDeserializer(), new StringDeserializer());
        consumer.assign(List.of(new TopicPartition(TOPIC + ".DLT", 0)));
        consumer.seekToEnd(consumer.assignment());
        consumer.position(new TopicPartition(TOPIC + ".DLT", 0));
        return consumer;
    }

    private ConsumerRecord<String, String> readFailure(KafkaConsumer<String, String> dlt, long first) {
        var records = dlt.poll(Duration.ofSeconds(5));
        assertThat(records.count()).isOne();
        var record = records.iterator().next();
        assertThat(record.key()).isEqualTo(Long.toString(first));
        return record;
    }

    private void replayAndCheck(ConsumerRecord<String, String> record, long fridge, long offset) throws Exception {
        rawKafka.send(TOPIC, record.partition(), record.key(), record.value()).get(5, TimeUnit.SECONDS);
        awaitCommittedOffset(offset);
        assertThat(messages(fridge)).hasSize(1);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM notification_recipients r JOIN notifications n USING(notification_id)
                WHERE n.refrigerator_id=?
                """, Integer.class, fridge)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM push_notifications WHERE refrigerator_id=?", Integer.class, fridge)).isOne();
    }

    private boolean isPublished(long refrigerator) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT published_at IS NOT NULL FROM expiration_checks WHERE refrigerator_id=? AND business_date=?
                """, Boolean.class, refrigerator, TODAY));
    }

    private void awaitCommittedOffset(long expected) throws Exception {
        try (AdminClient admin = admin()) {
            await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
                var committed = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata()
                        .get(5, TimeUnit.SECONDS).get(PARTITION);
                assertThat(committed).isNotNull();
                assertThat(committed.offset()).isEqualTo(expected);
            });
        }
    }

    private static AdminClient admin() {
        return AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()));
    }
}
