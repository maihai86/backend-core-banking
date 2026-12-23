package com.cbpoc.ledger.domain;

import com.cbpoc.platform.money.Currency;

import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** Invariant 1 and 6, code layer: checked before any transaction is opened (01 post(): validate()). */
public final class PostRequestValidator {

    private PostRequestValidator() {
    }

    public static Optional<String> validate(PostRequest req, Map<String, LedgerAccount> accounts) {
        if (req.transactionId() == null) {
            return Optional.of("transactionId is required");
        }
        if (req.entryType() == null || req.entryType().isBlank()) {
            return Optional.of("entryType is required");
        }
        if (req.valueDate() == null) {
            return Optional.of("valueDate is required");
        }
        if (req.createdBy() == null || req.createdBy().isBlank()) {
            return Optional.of("createdBy is required");
        }
        if (req.lines() == null || req.lines().size() < 2) {
            return Optional.of("entry needs at least 2 lines");
        }
        var netByCurrency = new TreeMap<String, Long>();
        for (PostingLine l : req.lines()) {
            if (l.side() == null) {
                return Optional.of("line side is required");
            }
            if (l.amount() <= 0) {
                return Optional.of("amount must be > 0 on " + l.accountCode());
            }
            LedgerAccount acc = accounts.get(l.accountCode());
            if (acc == null) {
                return Optional.of("unknown account " + l.accountCode());
            }
            try {
                Currency.of(l.currency());
            } catch (IllegalArgumentException e) {
                return Optional.of(e.getMessage());
            }
            if (!acc.currency().equals(l.currency())) {
                return Optional.of("currency " + l.currency() + " does not match account " + acc.code()
                        + " (" + acc.currency() + ")");
            }
            if (l.bucketHint() != null && (l.bucketHint() < 0 || l.bucketHint() >= acc.bucketCount())) {
                return Optional.of("bucketHint out of range for " + acc.code());
            }
            long signed = l.side() == Side.DR ? l.amount() : -l.amount();
            try {
                netByCurrency.merge(l.currency(), signed, Math::addExact);
            } catch (ArithmeticException e) {
                return Optional.of("amount overflow");
            }
        }
        for (var e : netByCurrency.entrySet()) {
            if (e.getValue() != 0) {
                return Optional.of("entry not balanced in " + e.getKey() + ": DR - CR = " + e.getValue());
            }
        }
        return Optional.empty();
    }
}
