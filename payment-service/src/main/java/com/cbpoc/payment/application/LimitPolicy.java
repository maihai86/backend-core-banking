package com.cbpoc.payment.application;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.cbpoc.payment.domain.OrderType;
import com.cbpoc.payment.domain.PaymentOrder;
import com.cbpoc.payment.domain.TierLimits;
import com.cbpoc.payment.infrastructure.persistence.AccountDirectory;
import com.cbpoc.payment.infrastructure.persistence.LimitRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Counters an order uses. Call both methods in the transaction that changes the order's status. */
@Component
public class LimitPolicy {

    /** Owner of bank-wide counters. */
    static final UUID BANK = new UUID(0, 0);

    private record Counter(UUID owner, String period, long limit, String rejectCode) {
    }

    private final AccountDirectory accounts;
    private final LimitRepository limits;
    private final long napasPrefund;

    public LimitPolicy(AccountDirectory accounts, LimitRepository limits,
                       @Value("${cbpoc.payment.napas-prefund-per-day}") long napasPrefund) {
        this.accounts = accounts;
        this.limits = limits;
        this.napasPrefund = napasPrefund;
    }

    /** Null when everything is reserved, otherwise the reject code with nothing reserved. */
    String reserve(PaymentOrder o) {
        if (o.type() == OrderType.INBOUND) {
            return null;
        }
        TierLimits tier = TierLimits.of(accounts.tierOf(o.debtorPartyId()));
        if (o.amount() > tier.perTransaction()) {
            return "LIMIT_PER_TRANSACTION";
        }
        var reserved = new ArrayList<Counter>();
        for (Counter c : counters(o, tier)) {
            if (!limits.reserve(c.owner(), c.period(), o.amount(), c.limit())) {
                reserved.forEach(r -> limits.release(r.owner(), r.period(), o.amount()));
                return c.rejectCode();
            }
            reserved.add(c);
        }
        return null;
    }

    /** Periods come from the order, not from now(): a release after midnight frees the right day. */
    void release(PaymentOrder o) {
        if (o.type() != OrderType.INBOUND) {
            counters(o, new TierLimits(0, 0, 0)).forEach(c -> limits.release(c.owner(), c.period(), o.amount()));
        }
    }

    /** Always the same order (day, month, bank), so concurrent orders cannot deadlock. */
    private List<Counter> counters(PaymentOrder o, TierLimits tier) {
        String date = o.valueDate().toString();
        var day = new Counter(o.debtorPartyId(), "D:" + date, tier.perDay(), "LIMIT_PER_DAY");
        var month = new Counter(o.debtorPartyId(), "M:" + date.substring(0, 7), tier.perMonth(), "LIMIT_PER_MONTH");
        return o.type() == OrderType.OUTBOUND
                ? List.of(day, month, new Counter(BANK, "PREFUND:NAPAS:" + date, napasPrefund, "PREFUND_EXCEEDED"))
                : List.of(day, month);
    }
}
