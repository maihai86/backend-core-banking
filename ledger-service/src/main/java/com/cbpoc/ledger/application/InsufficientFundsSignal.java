package com.cbpoc.ledger.application;

/** Rolls back the posting transaction; post() answers InsufficientFunds(accountCode). */
class InsufficientFundsSignal extends RuntimeException {

    private final String accountCode;

    InsufficientFundsSignal(String accountCode) {
        super("insufficient funds on " + accountCode, null, false, false);
        this.accountCode = accountCode;
    }

    String accountCode() {
        return accountCode;
    }
}
