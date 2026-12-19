package com.dameokja.backend.notification.infrastructure.kafka;

import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "notification.expiration-kafka.enabled", havingValue = "true")
public class ExpirationCheckKafkaConfiguration {
    private static final String DLT_SUFFIX = ".DLT";
    private static final long RETRIES = 3;

    @Bean(defaultCandidate = false)
    KafkaTemplate<Object, Object> expirationDltTemplate(ProducerFactory<Object, Object> producerFactory) {
        return new KafkaTemplate<>(producerFactory, Map.of(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
    }

    @Bean
    ConcurrentKafkaListenerContainerFactory<Object, Object> expirationCheckListenerFactory(
            ConcurrentKafkaListenerContainerFactoryConfigurer configurer, ConsumerFactory<Object, Object> consumerFactory,
            @Qualifier("expirationDltTemplate") KafkaTemplate<Object, Object> dltTemplate,
            @Value("${notification.expiration-kafka.retry-interval-ms:5000}") long retryIntervalMs) {
        var factory = new ConcurrentKafkaListenerContainerFactory<Object, Object>();
        configurer.configure(factory, consumerFactory);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        var recoverer = new DeadLetterPublishingRecoverer(dltTemplate,
                (record, failure) -> new TopicPartition(record.topic() + DLT_SUFFIX, record.partition()));
        recoverer.setVerifyPartition(false);
        // 실패 기록을 DLT에 보관하지 못하면 원본의 소비 위치를 유지한다.
        recoverer.setFailIfSendResultIsError(true);
        var errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(retryIntervalMs, RETRIES));
        errorHandler.setClassifications(Map.of(Exception.class, true), true);
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler expirationCheckTaskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("expiration-check-publisher-");
        return scheduler;
    }
}
