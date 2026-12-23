package com.cbpoc.platform.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.databind.json.JsonMapper;

/** Services opt in with {@code @Import(MessagingConfiguration.class)}. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class MessagingConfiguration {

    public static final String DLT_SUFFIX = ".dlt";

    @Bean
    Outbox outbox(DSLContext dsl, JsonMapper json) {
        return new Outbox(dsl, json);
    }

    @Bean
    OutboxRelay outboxRelay(DSLContext dsl, TransactionTemplate tx, KafkaTemplate<String, String> kafka) {
        return new OutboxRelay(dsl, tx, kafka);
    }

    @Bean
    ProcessedMessages processedMessages(DSLContext dsl) {
        return new ProcessedMessages(dsl);
    }

    @Bean
    EventReader eventReader(JsonMapper json) {
        return new EventReader(json);
    }

    /**
     * Invalid messages go to {@code <topic>.dlt} at once. Everything else (database down, ...) is retried for ever with
     * backoff: blocking the partition is safer than skipping a valid KYC event.
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka) {
        var recoverer = new DeadLetterPublishingRecoverer(kafka,
                (record, ex) -> new TopicPartition(record.topic() + DLT_SUFFIX, -1));
        var backOff = new ExponentialBackOff(1_000L, 2.0);
        backOff.setMaxInterval(30_000L);
        var handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(InvalidMessageException.class);
        handler.setRetryListeners(new LoggingRetryListener());
        return handler;
    }

    /** Without this an endless retry is silent. Logs the position and the cause, never the payload (PII). */
    static class LoggingRetryListener implements RetryListener {

        private static final Logger log = LoggerFactory.getLogger(LoggingRetryListener.class);

        @Override
        public void failedDelivery(ConsumerRecord<?, ?> record, Exception ex, int deliveryAttempt) {
            log.warn("delivery {} of {}-{}@{} failed: {}", deliveryAttempt, record.topic(), record.partition(),
                    record.offset(), describe(ex));
        }

        /** A parse error's own cause may quote the offending value, so stop at InvalidMessageException. */
        private static String describe(Exception ex) {
            for (Throwable t = ex; t != null; t = t.getCause()) {
                if (t instanceof InvalidMessageException) {
                    return t.toString();
                }
            }
            return NestedExceptionUtils.getMostSpecificCause(ex).toString();
        }

        @Override
        public void recovered(ConsumerRecord<?, ?> record, Exception ex) {
            log.error("{}-{}@{} sent to {}{}", record.topic(), record.partition(), record.offset(), record.topic(),
                    DLT_SUFFIX);
        }
    }
}
