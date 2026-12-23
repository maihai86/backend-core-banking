package com.cbpoc.payment.infrastructure.messaging;

import com.cbpoc.payment.application.PaymentEvent;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration(proxyBeanMethods = false)
class Topics {

    @Bean
    NewTopic paymentCompleted() {
        return TopicBuilder.name(PaymentEvent.COMPLETED).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic paymentReversed() {
        return TopicBuilder.name(PaymentEvent.REVERSED).partitions(3).replicas(1).build();
    }
}
