package com.cbpoc.ledger.application;

import com.cbpoc.ledger.domain.AccountType;
import com.cbpoc.ledger.domain.LedgerAccount;
import com.cbpoc.ledger.infrastructure.persistence.LedgerAccountRepository;
import com.cbpoc.platform.money.Currency;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;

/** Opens ledger accounts. P1: always bucket_count = 1 (multi-bucket hot accounts come in a later phase). */
@Service
public class LedgerAccountService {

    private final LedgerAccountRepository repo;
    private final TransactionTemplate tx;

    public LedgerAccountService(LedgerAccountRepository repo, TransactionTemplate tx) {
        this.repo = repo;
        this.tx = tx;
    }

    public OpenResult open(String code, AccountType type, String currency, String ownerRef, boolean allowNegative) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("code is required");
        }
        if (type == null) {
            throw new IllegalArgumentException("type is required");
        }
        Currency.of(currency);
        return tx.execute(status -> {
            boolean created = repo.insertIfAbsent(code, type, currency, ownerRef, allowNegative);
            LedgerAccount acc = repo.findByCode(code).orElseThrow();
            if (created) {
                return new OpenResult.Created(acc);
            }
            boolean same = acc.type() == type
                    && acc.currency().equals(currency)
                    && acc.allowNegative() == allowNegative
                    && Objects.equals(acc.ownerRef(), ownerRef);
            return same ? new OpenResult.Existing(acc)
                        : new OpenResult.Mismatch("account " + code + " exists with different attributes");
        });
    }
}
