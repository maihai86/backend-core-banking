package com.cbpoc.account.infrastructure.messaging;

import com.cbpoc.account.application.AccountOpened;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration(proxyBeanMethods = false)
class Topics {

    @Bean
    NewTopic accountOpened() {
        return TopicBuilder.name(AccountOpened.TOPIC).partitions(3).replicas(1).build();
    }
}
