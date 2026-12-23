package com.cbpoc.platform.testsupport;

import java.time.Duration;

import org.testcontainers.kafka.KafkaContainer;

/** Single place that pins the Kafka image used by tests (KRaft, single broker, topic auto-creation on). */
public final class KafkaContainers {

    public static final String IMAGE = "apache/kafka:4.1.0";

    private KafkaContainers() {
    }

    public static KafkaContainer newKafka() {
        return new KafkaContainer(IMAGE).withStartupTimeout(Duration.ofMinutes(3));
    }
}
