package com.cbpoc.account.infrastructure.ledger;

import java.util.UUID;

import com.cbpoc.account.domain.Account;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class LedgerHttpClientTest {

    static final UUID ID = UUID.fromString("11111111-2222-4333-8444-555555555555");
    static final Account ACCOUNT = new Account(ID, UUID.randomUUID(), Account.CASA_PRODUCT, "VND",
            Account.casaLedgerCode(ID), "PENDING", 0);

    final RestClient.Builder builder = RestClient.builder();
    final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    final LedgerHttpClient client = new LedgerHttpClient(builder, "http://ledger",
            (request, body, execution) -> execution.execute(request, body));

    @Test
    void putsAnIdempotentCasaRequest() {
        server.expect(requestTo("http://ledger/ledger-accounts/2101%3ACASA%3A" + ID))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(content().json("""
                        {"type":"LIABILITY","currency":"VND","ownerRef":"%s","allowNegative":false}
                        """.formatted(ID)))
                .andRespond(withStatus(HttpStatus.CREATED));

        client.open(ACCOUNT);
        server.verify();
    }

    @Test
    void anythingButSuccessThrows() {
        server.expect(requestTo("http://ledger/ledger-accounts/2101%3ACASA%3A" + ID))
                .andRespond(withStatus(HttpStatus.CONFLICT));

        assertThatExceptionOfType(RestClientResponseException.class).isThrownBy(() -> client.open(ACCOUNT));
    }
}
