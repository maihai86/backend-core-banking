package com.cbpoc.payment.infrastructure.rail;

import java.util.UUID;

import com.cbpoc.payment.application.Rail;
import com.cbpoc.payment.domain.PaymentOrder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class RailHttpClient implements Rail {

    record TransferRequest(UUID endToEndId, String creditorBank, String creditorAccountNo, long amount,
                           String currency) {
    }

    private final RestClient http;

    public RailHttpClient(RestClient.Builder builder, @Value("${cbpoc.rail.base-url}") String baseUrl) {
        this.http = builder.baseUrl(baseUrl).build();
    }

    @Override
    public Answer send(PaymentOrder o) {
        return call(http.post().uri("/transfers").contentType(MediaType.APPLICATION_JSON)
                .body(new TransferRequest(o.id(), o.creditorBank(), o.creditorAccountNo(), o.amount(), o.currency())));
    }

    @Override
    public Answer query(UUID orderId) {
        return call(http.get().uri("/transfers/{id}", orderId));
    }

    /** Only a well-formed 200 is an answer, and only 404 means "never seen". Anything else is "unknown". */
    private static Answer call(RestClient.RequestHeadersSpec<?> request) {
        return request.exchange((sent, response) -> {
            int status = response.getStatusCode().value();
            if (status == 404) {
                return new Answer(Status.NOT_FOUND, null);
            }
            Answer answer = status == 200 ? response.bodyTo(Answer.class) : null;
            if (answer == null || answer.status() == null) {
                throw new IllegalStateException("unusable rail response " + status);
            }
            return answer;
        });
    }
}
