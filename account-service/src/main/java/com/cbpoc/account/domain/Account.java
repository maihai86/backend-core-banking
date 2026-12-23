package com.cbpoc.account.domain;

import java.util.UUID;

public record Account(UUID id, UUID partyId, String productCode, String currency, String ledgerAccountCode,
                      String status, int attempts) {

    public static final String CASA_PRODUCT = "CASA-STD";
    public static final int CASA_PRODUCT_VERSION = 1;
    public static final String CASA_CURRENCY = "VND";

    /** Deterministic: every retry asks the ledger for the same code, so it can never create a second account. */
    public static String casaLedgerCode(UUID accountId) {
        return "2101:CASA:" + accountId;
    }
}
