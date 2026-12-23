package com.cbpoc.payment.infrastructure.ledger;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.cbpoc.payment.application.Ledger.Result;
import com.cbpoc.payment.domain.LedgerEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class LedgerHttpClientTest {

    static final LedgerEntry ENTRY = new LedgerEntry(UUID.randomUUID(), "DEPOSIT", "order-1",
            LocalDate.of(2026, 12, 22), List.of(new LedgerEntry.Line("a", "DR", 1, "VND"),
            new LedgerEntry.Line("b", "CR", 1, "VND")));

    final RestClient.Builder builder = RestClient.builder();
    final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    final LedgerHttpClient client = new LedgerHttpClient(builder, "http://ledger",
            (request, body, execution) -> execution.execute(request, body));

    void answer(int status, String body) {
        server.expect(requestTo("http://ledger/ledger/entries"))
                .andRespond(withStatus(HttpStatusCode.valueOf(status)).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    @Test
    void sendsTheContractOfLedgerEntryController() {
        server.expect(requestTo("http://ledger/ledger/entries")).andExpect(content().json("""
                {"transactionId":"%s","entryType":"DEPOSIT","orderRef":"order-1","valueDate":"2026-12-22",
                 "lines":[{"accountCode":"a","side":"DR","amount":1,"currency":"VND"},
                          {"accountCode":"b","side":"CR","amount":1,"currency":"VND"}]}
                """.formatted(ENTRY.transactionId())))
                .andRespond(withStatus(HttpStatusCode.valueOf(201)).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"status\":\"POSTED\",\"entryId\":7}"));
        assertThat(client.post(ENTRY)).isEqualTo(new Result.Posted(7));
    }

    @Test
    void reversalNamesTheOrderSoTheLedgerCanApplySettleXorReverse() {
        UUID tx = UUID.randomUUID();
        server.expect(requestTo("http://ledger/ledger/entries/7/reversals")).andExpect(content().json(
                "{\"transactionId\":\"" + tx + "\",\"orderRef\":\"order-1\"}"))
                .andRespond(withStatus(HttpStatusCode.valueOf(201)).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"status\":\"POSTED\",\"entryId\":8}"));
        assertThat(client.reverseOrder(7, tx, "order-1")).isEqualTo(new Result.Posted(8));
    }

    @Test
    void duplicateIsTheSameAsPosted() {
        answer(200, "{\"status\":\"DUPLICATE\",\"entryId\":7}");
        assertThat(client.post(ENTRY)).isEqualTo(new Result.Posted(7));
    }

    @ParameterizedTest
    @CsvSource({"INSUFFICIENT_FUNDS,INSUFFICIENT_FUNDS", "REJECTED,LEDGER_REJECTED"})
    void knownRefusalsAreFinal(String errorCode, String expected) {
        answer(422, "{\"errorCode\":\"" + errorCode + "\"}");
        assertThat(client.post(ENTRY)).isEqualTo(new Result.Refused(expected));
    }

    @ParameterizedTest
    @CsvSource({"500,x", "503,x", "401,x", "403,x", "409,CONFLICT", "422,SOMETHING_NEW", "200,x"})
    void everythingElseIsUnknownAndNeverARefusal(int status, String errorCode) {
        answer(status, "{\"errorCode\":\"" + errorCode + "\"}");
        assertThatThrownBy(() -> client.post(ENTRY)).isInstanceOf(IllegalStateException.class);
    }
}
