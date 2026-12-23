package com.cbpoc.account.infrastructure.ledger;

import com.cbpoc.account.application.LedgerAccounts;
import com.cbpoc.account.domain.Account;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** PUT /ledger-accounts/{code}: 201 created or 200 already there. Any other status or a timeout throws. */
@Component
public class LedgerHttpClient implements LedgerAccounts {

    record OpenRequest(String type, String currency, String ownerRef, boolean allowNegative) {
    }

    private final RestClient http;

    public LedgerHttpClient(RestClient.Builder builder, @Value("${cbpoc.ledger.base-url}") String baseUrl,
                            ClientHttpRequestInterceptor ledgerAuth) {
        this.http = builder.baseUrl(baseUrl).requestInterceptor(ledgerAuth).build();
    }

    @Override
    public void open(Account account) {
        http.put()
                .uri("/ledger-accounts/{code}", account.ledgerAccountCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new OpenRequest("LIABILITY", account.currency(), account.id().toString(), false))
                .retrieve()
                .toBodilessEntity();
    }
}
