package com.cbpoc.eod.infrastructure.payment;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import com.cbpoc.eod.application.Payments;
import com.cbpoc.eod.domain.RailOrder;
import com.cbpoc.platform.auth.ServiceTokens;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Uses its own client (scope payment:recon): a token that Payment receives must not be one that also opens the ledger.
 * Any answer but 200 throws, and a run without the full picture must not open breaks.
 */
@Component
public class PaymentHttpClient implements Payments {

    record Lookup(String source, List<String> refs) {
    }

    private static final int BATCH = 500;

    private final RestClient http;

    public PaymentHttpClient(RestClient.Builder builder, @Value("${cbpoc.payment.base-url}") String baseUrl,
                             @Value("${cbpoc.auth.token-uri}") String tokenUri,
                             @Value("${cbpoc.recon.client-id}") String clientId,
                             @Value("${cbpoc.recon.client-secret}") String clientSecret) {
        this.http = builder.baseUrl(baseUrl)
                .requestInterceptor(ServiceTokens.clientCredentials(tokenUri, clientId, clientSecret)).build();
    }

    @Override
    public List<RailOrder> byRefs(String source, Collection<String> refs) {
        var all = List.copyOf(refs);
        var found = new ArrayList<RailOrder>();
        for (int i = 0; i < all.size(); i += BATCH) {
            found.addAll(List.of(http.post().uri("/recon/orders/lookup").contentType(MediaType.APPLICATION_JSON)
                    .body(new Lookup(source, all.subList(i, Math.min(i + BATCH, all.size()))))
                    .retrieve().body(RailOrder[].class)));
        }
        return found;
    }

    @Override
    public List<RailOrder> byValueDate(String source, LocalDate from, LocalDate to) {
        var found = new ArrayList<RailOrder>();
        String uri = "/recon/orders?source={source}&from={from}&to={to}";
        RailOrder[] page = http.get().uri(uri, source, from, to).retrieve().body(RailOrder[].class);
        while (page.length > 0) {
            found.addAll(List.of(page));
            page = http.get().uri(uri + "&after={after}", source, from, to, found.getLast().paymentId()).retrieve()
                    .body(RailOrder[].class);
        }
        return found;
    }
}
