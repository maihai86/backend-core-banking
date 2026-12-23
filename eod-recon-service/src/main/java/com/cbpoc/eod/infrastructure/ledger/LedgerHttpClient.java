package com.cbpoc.eod.infrastructure.ledger;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import com.cbpoc.eod.application.EodException;
import com.cbpoc.eod.application.Ledger;
import com.cbpoc.eod.domain.LedgerEntry;
import com.cbpoc.eod.domain.Movement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse;

/** 2xx = done now or earlier; 409 and 422 = a definite no with a reason; everything else is unknown and only retried. */
@Component
public class LedgerHttpClient implements Ledger {

    record ReverseRequest(UUID transactionId, String orderRef) {
    }

    record EntryResponse(Long entryId) {
    }

    record CutOffResponse(LocalDate nextDay) {
    }

    record Problem(String errorCode, String detail) {
    }

    private final RestClient http;

    public LedgerHttpClient(RestClient.Builder builder, @Value("${cbpoc.ledger.base-url}") String baseUrl,
                            ClientHttpRequestInterceptor ledgerAuth) {
        this.http = builder.baseUrl(baseUrl).requestInterceptor(ledgerAuth).build();
    }

    @Override
    public LocalDate cutOff(LocalDate day, LocalDate nextDay) {
        return call(http.post().uri("/ledger/business-days/{day}/cut-off?nextDay={next}", day, nextDay),
                r -> r.bodyTo(CutOffResponse.class)).nextDay();
    }

    @Override
    public void close(LocalDate day) {
        call(http.post().uri("/ledger/business-days/{day}/close", day), r -> null);
    }

    @Override
    public List<Movement> movements(LocalDate day, String accountPrefix, Movement after) {
        String uri = "/ledger/business-days/{day}/movements?accountPrefix={prefix}";
        var request = after == null ? http.get().uri(uri, day, accountPrefix)
                : http.get().uri(uri + "&afterCode={code}&afterValueDate={date}", day, accountPrefix,
                        after.accountCode(), after.valueDate());
        return List.of(call(request, r -> r.bodyTo(Movement[].class)));
    }

    @Override
    public void reverseOrder(long entryId, UUID transactionId, String orderRef) {
        call(http.post().uri("/ledger/entries/{id}/reversals", entryId).contentType(MediaType.APPLICATION_JSON)
                .body(new ReverseRequest(transactionId, orderRef)), r -> null);
    }

    @Override
    public long post(LedgerEntry entry) {
        return call(http.post().uri("/ledger/entries").contentType(MediaType.APPLICATION_JSON).body(entry),
                r -> r.bodyTo(EntryResponse.class)).entryId();
    }

    private static <T> T call(RestClient.RequestHeadersSpec<?> request, Function<ConvertibleClientHttpResponse, T> body) {
        return request.exchange((sent, response) -> {
            int status = response.getStatusCode().value();
            if (status >= 200 && status < 300) {
                return body.apply(response);
            }
            if (status == 409 || status == 422) {
                var problem = response.bodyTo(Problem.class);
                if (problem != null && problem.errorCode() != null) {
                    throw new EodException("LEDGER_" + problem.errorCode(), problem.detail());
                }
            }
            throw new IllegalStateException("unexpected ledger response " + status);
        });
    }
}
