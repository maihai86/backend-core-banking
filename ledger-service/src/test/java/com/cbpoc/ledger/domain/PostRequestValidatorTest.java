package com.cbpoc.ledger.domain;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.cbpoc.ledger.domain.Side.CR;
import static com.cbpoc.ledger.domain.Side.DR;
import static org.assertj.core.api.Assertions.assertThat;

class PostRequestValidatorTest {

    static final LedgerAccount CASA_A = account(10, "2101:CASA:A", AccountType.LIABILITY, "VND");
    static final LedgerAccount CASA_B = account(11, "2101:CASA:B", AccountType.LIABILITY, "VND");
    static final LedgerAccount FEE = account(12, "4101:Fee-Income", AccountType.INCOME, "VND");
    static final Map<String, LedgerAccount> ACCOUNTS =
            Map.of(CASA_A.code(), CASA_A, CASA_B.code(), CASA_B, FEE.code(), FEE);

    static LedgerAccount account(long id, String code, AccountType type, String currency) {
        return new LedgerAccount(id, code, type, type.normalSide(), currency, null, false, 1, "ACTIVE");
    }

    static PostRequest request(List<PostingLine> lines) {
        return new PostRequest(UUID.randomUUID(), "INTERNAL_TRANSFER", null, LocalDate.of(2026, 12, 12),
                null, "unit-test", lines);
    }

    static PostingLine line(String code, Side side, long amount) {
        return new PostingLine(code, side, amount, "VND", null);
    }

    @Test
    void e2TransferWithFeeIsValid() {
        var e2 = request(List.of(line("2101:CASA:A", DR, 201_000), line("2101:CASA:B", CR, 200_000),
                line("4101:Fee-Income", CR, 1_000)));
        assertThat(PostRequestValidator.validate(e2, ACCOUNTS)).isEmpty();
    }

    @Test
    void singleLineIsRejected() {
        assertThat(PostRequestValidator.validate(request(List.of(line("2101:CASA:A", DR, 1))), ACCOUNTS))
                .contains("entry needs at least 2 lines");
    }

    @Test
    void unbalancedEntryIsRejected() {
        var r = request(List.of(line("2101:CASA:A", DR, 201_000), line("2101:CASA:B", CR, 200_000)));
        assertThat(PostRequestValidator.validate(r, ACCOUNTS)).hasValueSatisfying(
                msg -> assertThat(msg).startsWith("entry not balanced in VND"));
    }

    @Test
    void nonPositiveAmountIsRejected() {
        var r = request(List.of(line("2101:CASA:A", DR, 0), line("2101:CASA:B", CR, 0)));
        assertThat(PostRequestValidator.validate(r, ACCOUNTS)).contains("amount must be > 0 on 2101:CASA:A");
    }

    @Test
    void unknownAccountIsRejected() {
        var r = request(List.of(line("2101:CASA:Z", DR, 5), line("2101:CASA:B", CR, 5)));
        assertThat(PostRequestValidator.validate(r, ACCOUNTS)).contains("unknown account 2101:CASA:Z");
    }

    @Test
    void lineCurrencyMustMatchAccountCurrency() {
        var r = request(List.of(new PostingLine("2101:CASA:A", DR, 5, "USD", null), line("2101:CASA:B", CR, 5)));
        assertThat(PostRequestValidator.validate(r, ACCOUNTS))
                .contains("currency USD does not match account 2101:CASA:A (VND)");
    }

    @Test
    void unsupportedCurrencyIsRejected() {
        var r = request(List.of(new PostingLine("2101:CASA:A", DR, 5, "XYZ", null), line("2101:CASA:B", CR, 5)));
        assertThat(PostRequestValidator.validate(r, ACCOUNTS)).contains("unsupported currency XYZ");
    }

    @Test
    void bucketHintMustBeWithinBucketCount() {
        var r = request(List.of(new PostingLine("2101:CASA:A", DR, 5, "VND", 1), line("2101:CASA:B", CR, 5)));
        assertThat(PostRequestValidator.validate(r, ACCOUNTS)).contains("bucketHint out of range for 2101:CASA:A");
    }

    @Test
    void requiredHeaderFieldsAreChecked() {
        var noTx = new PostRequest(null, "X", null, LocalDate.now(), null, "u",
                List.of(line("2101:CASA:A", DR, 5), line("2101:CASA:B", CR, 5)));
        assertThat(PostRequestValidator.validate(noTx, ACCOUNTS)).contains("transactionId is required");
        var noUser = new PostRequest(UUID.randomUUID(), "X", null, LocalDate.now(), null, " ",
                List.of(line("2101:CASA:A", DR, 5), line("2101:CASA:B", CR, 5)));
        assertThat(PostRequestValidator.validate(noUser, ACCOUNTS)).contains("createdBy is required");
    }

    @Test
    void amountOverflowIsRejectedNotThrown() {
        var r = request(List.of(line("2101:CASA:A", DR, Long.MAX_VALUE), line("2101:CASA:A", DR, 1),
                line("2101:CASA:B", CR, 1)));
        assertThat(PostRequestValidator.validate(r, ACCOUNTS)).contains("amount overflow");
    }
}
