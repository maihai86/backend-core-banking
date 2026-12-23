package com.cbpoc.payment.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

import com.cbpoc.payment.application.PaymentException.Reason;
import com.cbpoc.payment.domain.LedgerEntry;
import com.cbpoc.payment.domain.OrderStatus;
import com.cbpoc.payment.domain.OrderType;
import com.cbpoc.payment.domain.PaymentOrder;
import com.cbpoc.payment.infrastructure.persistence.AccountDirectory;
import com.cbpoc.payment.infrastructure.persistence.PaymentRepository;
import com.cbpoc.platform.messaging.Outbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * RECEIVED -> VALIDATED -> POSTED | IN_CLEARING | REJECTED; {@link OutboundSaga} takes over at IN_CLEARING. Every step is durable before the next one starts and safe to repeat, so
 * the client's retry and the recovery job both just call {@link #drive}.
 */
@Service
public class PaymentService {

    static final long MAX_AMOUNT = 1_000_000_000_000_000L;
    static final Pattern KEY_FORMAT = Pattern.compile("[\\x21-\\x7E]{1,128}");
    static final Pattern BANK_FORMAT = Pattern.compile("[A-Z0-9]{2,20}");
    static final Pattern ACCOUNT_NO_FORMAT = Pattern.compile("[A-Za-z0-9-]{4,34}");
    static final ZoneId BANK_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository orders;
    private final AccountDirectory accounts;
    private final LimitPolicy limits;
    private final Ledger ledger;
    private final Outbox outbox;
    private final TransactionTemplate tx;
    private final long internalFee;
    private final long outboundFee;
    private final long leaseSeconds;
    private final long recoveryAfterSeconds;

    public PaymentService(PaymentRepository orders, AccountDirectory accounts, LimitPolicy limits, Ledger ledger,
                          Outbox outbox, TransactionTemplate tx,
                          @Value("${cbpoc.payment.internal-fee}") long internalFee,
                          @Value("${cbpoc.payment.outbound-fee}") long outboundFee,
                          @Value("${cbpoc.payment.lease-seconds}") long leaseSeconds,
                          @Value("${cbpoc.payment.recovery-after-seconds}") long recoveryAfterSeconds) {
        this.orders = orders;
        this.accounts = accounts;
        this.limits = limits;
        this.ledger = ledger;
        this.outbox = outbox;
        this.tx = tx;
        this.internalFee = internalFee;
        this.outboundFee = outboundFee;
        this.leaseSeconds = leaseSeconds;
        this.recoveryAfterSeconds = recoveryAfterSeconds;
    }

    /** A customer moves money from an account they own. The key is scoped to the user, so users cannot collide. */
    public PaymentOrder transfer(UUID userId, String key, UUID debtorId, UUID creditorId, long amount,
                                 String currency) {
        if (debtorId.equals(creditorId)) {
            throw new PaymentException(Reason.INVALID_REQUEST, "debtor and creditor must differ");
        }
        var debtor = ownedAccount(debtorId, userId, currency);
        var creditor = creditorAccount(creditorId, currency);
        return submit(new PaymentOrder(UUID.randomUUID(), "USER:" + userId, key, null, OrderType.INTERNAL, debtor.id(),
                creditor.id(), debtor.partyId(), debtor.ledgerCode(), creditor.ledgerCode(), null, null, amount,
                internalFee, currency, LocalDate.now(BANK_ZONE), OrderStatus.RECEIVED, null, null, null));
    }

    /** A customer sends money to another bank. Accepted once it is in clearing; the outcome follows later. */
    public PaymentOrder transferOut(UUID userId, String key, UUID debtorId, String creditorBank,
                                    String creditorAccountNo, long amount, String currency) {
        if (!BANK_FORMAT.matcher(creditorBank).matches() || !ACCOUNT_NO_FORMAT.matcher(creditorAccountNo).matches()) {
            throw new PaymentException(Reason.INVALID_REQUEST, "invalid creditor bank or account number");
        }
        var debtor = ownedAccount(debtorId, userId, currency);
        return submit(new PaymentOrder(UUID.randomUUID(), "USER:" + userId, key, null, OrderType.OUTBOUND, debtor.id(),
                null, debtor.partyId(), debtor.ledgerCode(), null, creditorBank, creditorAccountNo, amount,
                outboundFee, currency, LocalDate.now(BANK_ZONE), OrderStatus.RECEIVED, null, null, null));
    }

    /** A partner bank reports money received. Its own reference is the idempotency key. */
    public PaymentOrder credit(String railClient, String railRef, UUID creditorId, long amount, String currency) {
        var creditor = creditorAccount(creditorId, currency);
        return submit(new PaymentOrder(UUID.randomUUID(), "RAIL:" + railClient, railRef, null, OrderType.INBOUND, null,
                creditor.id(), null, null, creditor.ledgerCode(), null, null, amount, 0, currency,
                LocalDate.now(BANK_ZONE), OrderStatus.RECEIVED, null, null, null));
    }

    /** Same answer for "does not exist" and "not yours": do not reveal other customers' accounts. */
    private AccountDirectory.Account ownedAccount(UUID accountId, UUID userId, String currency) {
        var account = accounts.findOwnedBy(accountId, userId)
                .orElseThrow(() -> new PaymentException(Reason.DEBTOR_NOT_FOUND, "debtor account not found"));
        requireCurrency(account.currency(), currency);
        return account;
    }

    /** Not stored as a rejection: account.opened may simply not have arrived yet, and then a retry must work. */
    private AccountDirectory.Account creditorAccount(UUID accountId, String currency) {
        var account = accounts.find(accountId)
                .orElseThrow(() -> new PaymentException(Reason.CREDITOR_NOT_FOUND, "creditor account not found"));
        requireCurrency(account.currency(), currency);
        return account;
    }

    private PaymentOrder submit(PaymentOrder draft) {
        if (draft.amount() <= 0 || draft.amount() > MAX_AMOUNT) {
            throw new PaymentException(Reason.INVALID_REQUEST, "amount out of range");
        }
        String key = draft.idempotencyKey();
        if (key == null || !KEY_FORMAT.matcher(key).matches()) {
            throw new PaymentException(Reason.INVALID_REQUEST,
                    "idempotency key must be 1 to 128 printable ASCII characters without spaces");
        }
        String hash = sha256(String.join("|", draft.type().name(), String.valueOf(draft.debtorAccountId()),
                String.valueOf(draft.creditorAccountId()), String.valueOf(draft.creditorBank()),
                String.valueOf(draft.creditorAccountNo()), String.valueOf(draft.amount()), draft.currency()));
        // Insert-first: a concurrent request with the same key waits on the unique index, then finds this row (03).
        orders.insertIfAbsent(draft, hash);
        PaymentOrder order = orders.findByKey(draft.clientId(), key);
        if (!order.requestHash().equals(hash)) {
            throw new PaymentException(Reason.IDEMPOTENCY_KEY_REUSED,
                    "idempotency key was used with a different request");
        }
        return drive(order.id());
    }

    /** Gets the first ledger entry confirmed or refused. Returns only orders that have passed that point. */
    PaymentOrder drive(UUID id) {
        PaymentOrder order = tx.execute(status -> prepare(id));
        if (!order.status().awaitsLedger()) {
            return order;
        }
        Ledger.Result result;
        try {
            result = ledger.post(LedgerEntry.first(order));
        } catch (RuntimeException e) {
            // Unknown outcome: it may have been posted. Keep VALIDATED and the lease; never reject, never use a new id.
            throw new PaymentException(Reason.OUTCOME_UNKNOWN, "ledger did not confirm", e);
        }
        return tx.execute(status -> finish(order, result));
    }

    /** Validates once, then leases the order: at most one ledger call per order at any time. */
    private PaymentOrder prepare(UUID id) {
        PaymentOrder order = orders.lock(id);
        if (order.status() == OrderStatus.RECEIVED) {
            String reject = limits.reserve(order);
            if (reject != null) {
                orders.reject(id, OrderStatus.RECEIVED, reject);
                return orders.lock(id);
            }
            orders.validated(id);
            order = orders.lock(id);
        }
        if (order.status().awaitsLedger() && !orders.tryLease(id, leaseSeconds)) {
            throw new PaymentException(Reason.IN_PROGRESS, "payment is being processed");
        }
        return order;
    }

    private PaymentOrder finish(PaymentOrder order, Ledger.Result result) {
        switch (result) {
            case Ledger.Result.Posted p when order.type() == OrderType.OUTBOUND ->
                    // The same row is the instruction to the rail: OutboundSaga picks it up, so nothing can be lost.
                    orders.inClearing(order.id(), p.entryId());
            case Ledger.Result.Posted p -> {
                if (orders.posted(order.id(), p.entryId())) {
                    var event = PaymentEvent.of(PaymentEvent.COMPLETED, order, p.entryId());
                    outbox.append(event.eventType(), event.key(), event);
                }
            }
            case Ledger.Result.Refused r -> {
                if (orders.reject(order.id(), OrderStatus.VALIDATED, r.code())) {
                    limits.release(order);
                }
            }
        }
        PaymentOrder current = orders.lock(order.id());
        boolean ledgerPosted = result instanceof Ledger.Result.Posted;
        if (ledgerPosted == (current.status() == OrderStatus.REJECTED)) {
            log.error("payment {} is {} but the ledger answered {}: needs reconciliation", order.id(),
                    current.status(), result);
        }
        return current;
    }

    /** Finishes orders whose client never came back, or whose ledger outcome is unknown. */
    @Scheduled(fixedDelayString = "${cbpoc.payment.recovery-interval-ms:5000}")
    public void recover() {
        for (UUID id : orders.findStuck(recoveryAfterSeconds, 50)) {
            try {
                PaymentOrder order = drive(id);
                log.info("recovered payment {}: {}", id, order.status());
            } catch (RuntimeException e) {
                log.warn("payment {} still open: {}", id, e.toString());
            }
        }
    }

    public PaymentOrder findOwnedBy(UUID id, UUID userId) {
        return orders.findByIdAndClient(id, "USER:" + userId)
                .orElseThrow(() -> new PaymentException(Reason.PAYMENT_NOT_FOUND, "payment not found"));
    }

    private static void requireCurrency(String accountCurrency, String currency) {
        if (!accountCurrency.equals(currency)) {
            throw new PaymentException(Reason.INVALID_REQUEST, "currency does not match the account");
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
