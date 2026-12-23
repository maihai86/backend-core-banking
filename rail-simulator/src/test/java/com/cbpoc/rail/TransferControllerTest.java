package com.cbpoc.rail;

import java.util.UUID;

import com.cbpoc.rail.TransferController.Status;
import com.cbpoc.rail.TransferController.TransferRequest;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

class TransferControllerTest {

    // Callbacks go to a closed port here: delivery is covered by system-tests.
    final TransferController rail = new TransferController(RestClient.builder(), "http://127.0.0.1:1",
            "http://127.0.0.1:1/token", "c", "s", 1);

    static TransferRequest to(UUID id, String account) {
        return new TransferRequest(id, "BANKX", account, 1, "VND");
    }

    @Test
    void lostTransferIsUnknownUntilItIsSentAgain() throws Exception {
        UUID id = UUID.randomUUID();
        assertThat(rail.accept(to(id, "LOST-1")).getStatusCode().value()).isEqualTo(503);
        assertThat(rail.query(id).getStatusCode().value()).isEqualTo(404);
        assertThat(rail.accept(to(id, "LOST-1")).getStatusCode().value()).isEqualTo(200);
        assertThat(rail.query(id).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void lateTransferIsPendingTwiceThenSuccess() throws Exception {
        UUID id = UUID.randomUUID();
        rail.accept(to(id, "LATE-1"));
        assertThat(rail.query(id).getBody().status()).isEqualTo(Status.PENDING);
        assertThat(rail.query(id).getBody().status()).isEqualTo(Status.PENDING);
        assertThat(rail.query(id).getBody().status()).isEqualTo(Status.SUCCESS);
        assertThat(rail.statement()).singleElement().satisfies(l -> assertThat(l.ref()).isEqualTo(id.toString()));
    }
}
