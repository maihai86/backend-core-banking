package com.cbpoc.ledger.application;

import com.cbpoc.ledger.domain.LedgerAccount;

public sealed interface OpenResult permits OpenResult.Created, OpenResult.Existing, OpenResult.Mismatch {

    record Created(LedgerAccount account) implements OpenResult {
    }

    record Existing(LedgerAccount account) implements OpenResult {
    }

    record Mismatch(String reason) implements OpenResult {
    }
}
