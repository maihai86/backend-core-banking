package com.cbpoc.party.infrastructure.messaging;

import com.cbpoc.party.application.PartyKycTierChanged;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration(proxyBeanMethods = false)
class Topics {

    @Bean
    NewTopic partyKycTierChanged() {
        return TopicBuilder.name(PartyKycTierChanged.TOPIC).partitions(3).replicas(1).build();
    }
}
