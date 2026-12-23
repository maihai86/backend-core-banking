package com.cbpoc.ledger;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDate;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LedgerEntryApiTest {

    @Autowired MockMvc mvc;

    static String depositJson(UUID tx, String casa, long dr, long cr) {
        return """
                {"transactionId":"%s","entryType":"DEPOSIT","valueDate":"%s","createdBy":"api-test",
                 "lines":[{"accountCode":"1101:Settlement-Bank","side":"DR","amount":%d,"currency":"VND"},
                          {"accountCode":"%s","side":"CR","amount":%d,"currency":"VND"}]}
                """.formatted(tx, LocalDate.now(), dr, casa, cr);
    }

    static String transferJson(UUID tx, String from, String to, long amount) {
        return """
                {"transactionId":"%s","entryType":"INTERNAL_TRANSFER","valueDate":"%s","createdBy":"api-test",
                 "lines":[{"accountCode":"%s","side":"DR","amount":%d,"currency":"VND"},
                          {"accountCode":"%s","side":"CR","amount":%d,"currency":"VND"}]}
                """.formatted(tx, LocalDate.now(), from, amount, to, amount);
    }

    String openCasa() throws Exception {
        String code = "2101:CASA:http-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(put("/ledger-accounts/{code}", code).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"LIABILITY\",\"currency\":\"VND\",\"ownerRef\":\"http\",\"allowNegative\":false}"))
                .andExpect(status().isCreated());
        return code;
    }

    ResultActions postEntry(String json) throws Exception {
        return mvc.perform(post("/ledger/entries").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    @Test
    void postedThenDuplicateThenConflict() throws Exception {
        String a = openCasa();
        UUID tx = UUID.randomUUID();

        String postedBody = postEntry(depositJson(tx, a, 1_000, 1_000))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("POSTED"))
                .andExpect(jsonPath("$.available['" + a + "']").value(1_000))
                .andReturn().getResponse().getContentAsString();
        long entryId = JsonPath.<Number>read(postedBody, "$.entryId").longValue();

        postEntry(depositJson(tx, a, 1_000, 1_000))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DUPLICATE"))
                .andExpect(jsonPath("$.entryId").value(entryId));

        postEntry(depositJson(tx, a, 2_000, 2_000))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.errorCode").value("CONFLICT"))
                .andExpect(jsonPath("$.originalEntryId").value(entryId));
    }

    @Test
    void insufficientFundsIs422WithAccountCode() throws Exception {
        String a = openCasa();
        String b = openCasa();
        postEntry(transferJson(UUID.randomUUID(), a, b, 1))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errorCode").value("INSUFFICIENT_FUNDS"))
                .andExpect(jsonPath("$.accountCode").value(a));
    }

    @Test
    void unbalancedEntryIs422Rejected() throws Exception {
        String a = openCasa();
        postEntry(depositJson(UUID.randomUUID(), a, 10, 9))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errorCode").value("REJECTED"))
                .andExpect(jsonPath("$.detail").value("entry not balanced in VND: DR - CR = 1"));
    }
}
