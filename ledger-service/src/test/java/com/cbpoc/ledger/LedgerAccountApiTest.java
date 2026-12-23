package com.cbpoc.ledger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LedgerAccountApiTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    static String body(String type, String currency, String owner, boolean allowNegative) {
        return """
                {"type":"%s","currency":"%s","ownerRef":"%s","allowNegative":%s}
                """.formatted(type, currency, owner, allowNegative);
    }

    @Test
    void createsCasaThenIsIdempotentThenRejectsDifferentAttributes() throws Exception {
        String code = "2101:CASA:api-" + UUID.randomUUID().toString().substring(0, 8);

        mvc.perform(put("/ledger-accounts/{code}", code).contentType(MediaType.APPLICATION_JSON)
                        .content(body("LIABILITY", "VND", "api", false)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.normalSide").value("CR"))
                .andExpect(jsonPath("$.bucketCount").value(1))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mvc.perform(put("/ledger-accounts/{code}", code).contentType(MediaType.APPLICATION_JSON)
                        .content(body("LIABILITY", "VND", "api", false)))
                .andExpect(status().isOk());

        mvc.perform(put("/ledger-accounts/{code}", code).contentType(MediaType.APPLICATION_JSON)
                        .content(body("LIABILITY", "VND", "someone-else", false)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_MISMATCH"));

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM balances b JOIN ledger_accounts a ON a.id = b.ledger_account_id
                WHERE a.code = ? AND b.bucket_no = 0 AND b.booked = 0 AND b.available = 0
                """, Integer.class, code)).isEqualTo(1);
    }

    @Test
    void unsupportedCurrencyIsBadRequest() throws Exception {
        mvc.perform(put("/ledger-accounts/{code}", "2101:CASA:xyz").contentType(MediaType.APPLICATION_JSON)
                        .content(body("LIABILITY", "XYZ", "x", false)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("unsupported currency XYZ"));
    }

    @ParameterizedTest
    @CsvSource({
            "2101:CASA:evil, LIABILITY, true",
            "1101:Settlement-Evil, ASSET, false",
            "2101:CASA:evil, ASSET, false"})
    void onlyNonNegativeCustomerCasaCanBeOpenedOverHttp(String code, String type, boolean allowNegative)
            throws Exception {
        mvc.perform(put("/ledger-accounts/{code}", code).contentType(MediaType.APPLICATION_JSON)
                        .content(body(type, "VND", "evil", allowNegative)))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.errorCode").value("ACCOUNT_NOT_OPENABLE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_accounts WHERE owner_ref = 'evil'", Integer.class))
                .isZero();
    }
}
