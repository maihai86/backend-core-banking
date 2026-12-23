package com.cbpoc.account.application;

import com.cbpoc.account.domain.Account;

/** Port to the ledger. Must be idempotent by ledger account code; throws when the ledger did not confirm. */
public interface LedgerAccounts {

    void open(Account account);
}
