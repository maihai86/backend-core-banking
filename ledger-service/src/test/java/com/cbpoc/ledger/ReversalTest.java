package com.cbpoc.ledger;

import com.cbpoc.ledger.application.LedgerAccountService;
import com.cbpoc.ledger.application.PostingService;
import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostResult;
import com.cbpoc.ledger.domain.PostingLine;
import com.cbpoc.ledger.domain.Side;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.cbpoc.ledger.Fixtures.CLEARING;
import static com.cbpoc.ledger.Fixtures.FEE;
import static com.cbpoc.ledger.Fixtures.NAPAS;
import static com.cbpoc.ledger.Fixtures.line;
import static com.cbpoc.ledger.Fixtures.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ReversalTest {

    @Autowired PostingService posting;
    @Autowired LedgerAccountService accounts;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    Fixtures fx;

    @BeforeEach
    void setUp() {
        fx = new Fixtures(accounts, posting, jdbc);
    }

    private long postE2(String a, String b) {
        return ((PostResult.Posted) posting.post(transfer(UUID.randomUUID(), a, b, 200_000, 1_000))).entryId();
    }

    @Test
    void e8ReversalRestoresBalancesAndKeepsBothEntries() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        long feeBefore = fx.booked(FEE);
        long e2 = postE2(a, b);

        var result = posting.reverse(e2, UUID.randomUUID(), "ops-maker");

        assertThat(result).isInstanceOfSatisfying(PostResult.Posted.class, p ->
                assertThat(jdbc.queryForObject("SELECT reverses_entry_id FROM journal_entries WHERE id = ?",
                        Long.class, p.entryId())).isEqualTo(e2));
        assertThat(fx.available(a)).isEqualTo(1_000_000);
        assertThat(fx.available(b)).isZero();
        assertThat(fx.booked(FEE)).isEqualTo(feeBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE id = ?", Integer.class, e2)).isEqualTo(1);
    }

    @Test
    void retryingTheSameReversalIsDuplicate() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        long e2 = postE2(a, b);
        UUID tx = UUID.randomUUID();

        var first = (PostResult.Posted) posting.reverse(e2, tx, "ops-maker");
        assertThat(posting.reverse(e2, tx, "ops-maker")).isEqualTo(new PostResult.Duplicate(first.entryId()));
    }

    @Test
    void anEntryIsReversedAtMostOnce() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        long e2 = postE2(a, b);

        assertThat(posting.reverse(e2, UUID.randomUUID(), "ops-maker")).isInstanceOf(PostResult.Posted.class);
        assertThat(posting.reverse(e2, UUID.randomUUID(), "ops-maker"))
                .isEqualTo(new PostResult.Rejected("entry " + e2 + " already reversed"));
    }

    @Test
    void reversalFailsWhenTheCreditedCustomerAlreadySpentTheMoney() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        String c = fx.newCasa("C");
        fx.fund(a, 1_000_000);
        long e2 = postE2(a, b);
        assertThat(posting.post(transfer(UUID.randomUUID(), b, c, 150_000, 0))).isInstanceOf(PostResult.Posted.class);

        assertThat(posting.reverse(e2, UUID.randomUUID(), "ops-maker")).isEqualTo(new PostResult.InsufficientFunds(b));
    }

    @Test
    void unknownEntryIsRejected() {
        assertThat(posting.reverse(Long.MAX_VALUE, UUID.randomUUID(), "ops-maker"))
                .isEqualTo(new PostResult.Rejected("entry " + Long.MAX_VALUE + " not found"));
    }

    @Test
    void reversalOverHttp() throws Exception {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        long e2 = postE2(a, b);

        mvc.perform(post("/ledger/entries/{id}/reversals", e2).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"transactionId\":\"" + UUID.randomUUID() + "\",\"createdBy\":\"ops-maker\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("POSTED"));
    }

    private static PostRequest outbound(String type, String order, Long reverses, List<PostingLine> lines) {
        return new PostRequest(UUID.randomUUID(), type, order, LocalDate.now(), reverses, "test", lines);
    }

    /** 01 E3/E5: order-bound money is reversed only by the order's _REVERSE step, so step 3 (SETTLE xor REVERSE) applies. */
    @Test
    void orderBoundEntryCannotBeReversedOutsideItsOrder() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        fx.fund(b, 1_000_000);
        String o1 = "ORD-" + UUID.randomUUID();
        String o2 = "ORD-" + UUID.randomUUID();
        // Clearing is funded by both orders, so a balance check alone could not tell "O1 already reversed".
        long init1 = ((PostResult.Posted) posting.post(outbound("OUTBOUND_INIT", o1, null,
                List.of(line(a, Side.DR, 502_000), line(CLEARING, Side.CR, 500_000), line(FEE, Side.CR, 2_000))))).entryId();
        posting.post(outbound("OUTBOUND_INIT", o2, null,
                List.of(line(b, Side.DR, 500_000), line(CLEARING, Side.CR, 500_000))));

        assertThat(posting.reverse(init1, UUID.randomUUID(), "ops-maker")).isEqualTo(new PostResult.Rejected(
                "entry " + init1 + " belongs to order " + o1 + "; reverse it through the order's OUTBOUND_REVERSE step"));

        var e5 = outbound("OUTBOUND_REVERSE", o1, init1,
                List.of(line(CLEARING, Side.DR, 500_000), line(FEE, Side.DR, 2_000), line(a, Side.CR, 502_000)));
        assertThat(posting.post(e5)).isInstanceOf(PostResult.Posted.class);
        assertThat(posting.post(outbound("OUTBOUND_SETTLE", o1, null,
                List.of(line(CLEARING, Side.DR, 500_000), line(NAPAS, Side.CR, 500_000)))))
                .isEqualTo(new PostResult.Rejected("order " + o1 + " already has OUTBOUND_REVERSE"));
        assertThat(fx.available(a)).isEqualTo(1_000_000);
    }

    @Test
    void aReversalCannotItselfBeReversed() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        long e2 = postE2(a, b);
        long r = ((PostResult.Posted) posting.reverse(e2, UUID.randomUUID(), "ops-maker")).entryId();

        assertThat(posting.reverse(r, UUID.randomUUID(), "ops-maker"))
                .isEqualTo(new PostResult.Rejected("entry " + r + " is itself a reversal"));
    }

    @Test
    void postWithReversesEntryIdMustMirrorTheOriginal() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        long e2 = postE2(a, b);   // DR a 201_000 / CR b 200_000 / CR fee 1_000
        var partial = new PostRequest(UUID.randomUUID(), "REVERSAL", null, LocalDate.now(), e2, "test",
                List.of(line(b, Side.DR, 200_000), line(a, Side.CR, 200_000)));

        assertThat(posting.post(partial))
                .isEqualTo(new PostResult.Rejected("lines are not an exact mirror of entry " + e2));
        assertThat(fx.available(b)).isEqualTo(200_000);
    }

    @Test
    void postReversingAnUnknownEntryIsRejected() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000);
        var req = new PostRequest(UUID.randomUUID(), "REVERSAL", null, LocalDate.now(), Long.MAX_VALUE, "test",
                List.of(line(a, Side.DR, 10), line(b, Side.CR, 10)));
        assertThat(posting.post(req)).isEqualTo(new PostResult.Rejected("entry " + Long.MAX_VALUE + " not found"));
    }

    @Test
    void publicPostEndpointIgnoresReversesEntryId() throws Exception {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        long e2 = postE2(a, b);
        UUID tx = UUID.randomUUID();

        mvc.perform(post("/ledger/entries").contentType(MediaType.APPLICATION_JSON).content("""
                        {"transactionId":"%s","entryType":"INTERNAL_TRANSFER","valueDate":"%s","createdBy":"api",
                         "reversesEntryId":%d,
                         "lines":[{"accountCode":"%s","side":"DR","amount":10,"currency":"VND"},
                                  {"accountCode":"%s","side":"CR","amount":10,"currency":"VND"}]}
                        """.formatted(tx, LocalDate.now(), e2, b, a)))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT reverses_entry_id FROM journal_entries WHERE transaction_id = ?",
                Long.class, tx)).isNull();
    }

    @Test
    void orderReversalOverHttpMirrorsE3AndExcludesSettle() throws Exception {
        String a = fx.newCasa("A");
        fx.fund(a, 1_000_000);
        String order = UUID.randomUUID().toString();
        long init = ((PostResult.Posted) posting.post(new PostRequest(UUID.randomUUID(), "OUTBOUND_INIT", order,
                LocalDate.now(), null, "t", List.of(line(a, Side.DR, 502_000), line(CLEARING, Side.CR, 500_000),
                line(FEE, Side.CR, 2_000))))).entryId();
        String body = "{\"transactionId\":\"%s\",\"orderRef\":\"%s\"}";

        mvc.perform(post("/ledger/entries/{id}/reversals", init).contentType(MediaType.APPLICATION_JSON)
                .content(body.formatted(UUID.randomUUID(), "another-order"))).andExpect(status().is(422));
        mvc.perform(post("/ledger/entries/{id}/reversals", init).contentType(MediaType.APPLICATION_JSON)
                .content(body.formatted(UUID.randomUUID(), order))).andExpect(status().isCreated());

        assertThat(fx.available(a)).isEqualTo(1_000_000);
        assertThat(jdbc.queryForObject("SELECT entry_type FROM journal_entries WHERE reverses_entry_id = ?",
                String.class, init)).isEqualTo("OUTBOUND_REVERSE");
        assertThat(posting.post(new PostRequest(UUID.randomUUID(), "OUTBOUND_SETTLE", order, LocalDate.now(), null, "t",
                List.of(line(CLEARING, Side.DR, 500_000), line(NAPAS, Side.CR, 500_000)))))
                .isInstanceOf(PostResult.Rejected.class);
    }

    @Test
    void publicPostEndpointRefusesReverseSteps() throws Exception {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000);
        mvc.perform(post("/ledger/entries").contentType(MediaType.APPLICATION_JSON).content("""
                {"transactionId":"%s","entryType":"OUTBOUND_REVERSE","orderRef":"o","valueDate":"%s",
                 "lines":[{"accountCode":"%s","side":"DR","amount":10,"currency":"VND"},
                          {"accountCode":"%s","side":"CR","amount":10,"currency":"VND"}]}
                """.formatted(UUID.randomUUID(), LocalDate.now(), a, b))).andExpect(status().is(422));
        assertThat(fx.available(a)).isEqualTo(1_000);
    }
}
