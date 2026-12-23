package com.cbpoc.ledger;

import java.time.Instant;
import java.util.UUID;

import com.cbpoc.platform.testsupport.TestJwts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real signed tokens through the real decoder. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerSecurityTest {

    @DynamicPropertySource
    static void localKey(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> "");
        registry.add("spring.security.oauth2.resourceserver.jwt.public-key-location", TestJwts::publicKeyLocation);
    }

    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    static String token(String client, String scope) {
        return TestJwts.token("svc", client, "ledger", scope);
    }

    ResultActions open(String code, String token) throws Exception {
        return mvc.perform(put("/ledger-accounts/{code}", code).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"LIABILITY\",\"currency\":\"VND\",\"ownerRef\":\"s\",\"allowNegative\":false}"));
    }

    ResultActions deposit(UUID tx, String code, String token) throws Exception {
        return mvc.perform(post("/ledger/entries").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(LedgerEntryApiTest.depositJson(tx, code, 10, 10)));
    }

    @Test
    void eachServiceCanOnlyDoItsOwnJobAndIsRecordedAsTheAuthor() throws Exception {
        String code = "2101:CASA:" + UUID.randomUUID();
        String account = token("account-service", "ledger:accounts");
        String payment = token("payment-service", "ledger:post");
        UUID tx = UUID.randomUUID();

        open(code, payment).andExpect(status().isForbidden());
        open(code, account).andExpect(status().isCreated());
        deposit(tx, code, account).andExpect(status().isForbidden());
        // The body still claims createdBy=api-test: it must be ignored.
        deposit(tx, code, payment).andExpect(status().isCreated());

        assertThat(jdbc.queryForObject("SELECT created_by FROM journal_entries WHERE transaction_id = ?", String.class,
                tx)).isEqualTo("payment-service");
    }

    @Test
    void missingExpiredForeignOrTamperedTokensAreUnauthorized() throws Exception {
        String code = "2101:CASA:" + UUID.randomUUID();
        String good = token("payment-service", "ledger:post");

        mvc.perform(post("/ledger/entries").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        deposit(UUID.randomUUID(), code, TestJwts.token("svc", "payment-service", "ledger", "ledger:post",
                Instant.now().minusSeconds(300))).andExpect(status().isUnauthorized());
        deposit(UUID.randomUUID(), code, TestJwts.token("u", "channel-demo", "payment-service", "ledger:post"))
                .andExpect(status().isUnauthorized());
        String[] parts = good.split("\\.");
        String forged = TestJwts.token("svc", "x", "ledger", "ledger:post ledger:accounts").split("\\.")[1];
        deposit(UUID.randomUUID(), code, parts[0] + "." + forged + "." + parts[2])
                .andExpect(status().isUnauthorized());
    }

    @Test
    void paymentCannotTouchSuspenseOrInterest() throws Exception {
        String code = "2101:CASA:" + UUID.randomUUID();
        open(code, token("account-service", "ledger:accounts")).andExpect(status().isCreated());
        String payment = token("payment-service", "ledger:post");
        String eod = token("eod-recon-service", "ledger:post ledger:eod");
        UUID tx = UUID.randomUUID();
        String park = """
                {"transactionId":"%s","entryType":"SUSPENSE_PARK","orderRef":"b-%s","valueDate":"2026-12-23","lines":[
                 {"accountCode":"1101:Settlement-Bank","side":"DR","amount":5,"currency":"VND"},
                 {"accountCode":"2901:Suspense","side":"CR","amount":5,"currency":"VND"}]}
                """.formatted(tx, tx);
        mvc.perform(post("/ledger/entries").header("Authorization", "Bearer " + payment)
                .contentType(MediaType.APPLICATION_JSON).content(park)).andExpect(status().isForbidden());
        mvc.perform(post("/ledger/entries").header("Authorization", "Bearer " + eod)
                .contentType(MediaType.APPLICATION_JSON).content(park)).andExpect(status().isCreated());

        Long id = jdbc.queryForObject("SELECT id FROM journal_entries WHERE transaction_id = ?", Long.class, tx);
        String reverse = "{\"transactionId\":\"%s\",\"orderRef\":\"b-%s\"}".formatted(UUID.randomUUID(), tx);
        mvc.perform(post("/ledger/entries/{id}/reversals", id).header("Authorization", "Bearer " + payment)
                .contentType(MediaType.APPLICATION_JSON).content(reverse)).andExpect(status().isForbidden());
        mvc.perform(post("/ledger/entries/{id}/reversals", id).header("Authorization", "Bearer " + eod)
                .contentType(MediaType.APPLICATION_JSON).content(reverse)).andExpect(status().isCreated());
        // Reversed, so it can no longer be released: SETTLE xor REVERSE.
        mvc.perform(post("/ledger/entries").header("Authorization", "Bearer " + eod)
                .contentType(MediaType.APPLICATION_JSON).content(park.replace(tx + "\",\"entryType\":\"SUSPENSE_PARK",
                        UUID.randomUUID() + "\",\"entryType\":\"SUSPENSE_SETTLE")))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void onlyTheEodScopeOperatesTheBusinessDay() throws Exception {
        // 2000-01-01 is no business day: 422 proves the call got through security, 403 that it did not.
        var close = "/ledger/business-days/2000-01-01/close";
        mvc.perform(post(close).header("Authorization", "Bearer " + token("payment-service", "ledger:post")))
                .andExpect(status().isForbidden());
        mvc.perform(post(close).header("Authorization", "Bearer " + token("eod-recon-service", "ledger:eod")))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void onlyHealthIsPublic() throws Exception {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
    }
}
