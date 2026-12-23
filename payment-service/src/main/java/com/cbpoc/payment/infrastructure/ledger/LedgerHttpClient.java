package com.cbpoc.payment.infrastructure.ledger;

import java.util.Set;
import java.util.UUID;

import com.cbpoc.payment.application.Ledger;
import com.cbpoc.payment.domain.LedgerEntry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** 201 Posted and 200 Duplicate are the same success; only two known 422 codes are a refusal; all else is unknown. */
@Component
public class LedgerHttpClient implements Ledger {

    record ReverseRequest(UUID transactionId, String orderRef) {
    }

    record EntryResponse(Long entryId) {
    }

    record Problem(String errorCode) {
    }

    private static final Set<String> REFUSALS = Set.of("INSUFFICIENT_FUNDS", "REJECTED");

    private final RestClient http;

    public LedgerHttpClient(RestClient.Builder builder, @Value("${cbpoc.ledger.base-url}") String baseUrl,
                            ClientHttpRequestInterceptor ledgerAuth) {
        this.http = builder.baseUrl(baseUrl).requestInterceptor(ledgerAuth).build();
    }

    @Override
    public Result post(LedgerEntry entry) {
        return call(http.post().uri("/ledger/entries").contentType(MediaType.APPLICATION_JSON).body(entry));
    }

    @Override
    public Result reverseOrder(long entryId, UUID transactionId, String orderRef) {
        return call(http.post().uri("/ledger/entries/{id}/reversals", entryId).contentType(MediaType.APPLICATION_JSON)
                .body(new ReverseRequest(transactionId, orderRef)));
    }

    private static Result call(RestClient.RequestBodySpec request) {
        return request
                .exchange((sent, response) -> {
                    int status = response.getStatusCode().value();
                    if (status == 201 || status == 200) {
                        var body = response.bodyTo(EntryResponse.class);
                        if (body != null && body.entryId() != null) {
                            return new Result.Posted(body.entryId());
                        }
                    }
                    if (status == 422) {
                        var problem = response.bodyTo(Problem.class);
                        if (problem != null && problem.errorCode() != null && REFUSALS.contains(problem.errorCode())) {
                            return new Result.Refused(problem.errorCode().equals("REJECTED") ? "LEDGER_REJECTED"
                                    : problem.errorCode());
                        }
                    }
                    throw new IllegalStateException("unexpected ledger response " + status);
                });
    }
}
