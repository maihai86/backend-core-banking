package com.cbpoc.account.infrastructure.ledger;

import com.cbpoc.platform.auth.ServiceTokens;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestInterceptor;

@Configuration(proxyBeanMethods = false)
class LedgerAuthConfiguration {

    @Bean
    ClientHttpRequestInterceptor ledgerAuth(@Value("${cbpoc.auth.token-uri}") String tokenUri,
                                            @Value("${cbpoc.auth.client-id}") String clientId,
                                            @Value("${cbpoc.auth.client-secret}") String clientSecret) {
        return ServiceTokens.clientCredentials(tokenUri, clientId, clientSecret);
    }
}
