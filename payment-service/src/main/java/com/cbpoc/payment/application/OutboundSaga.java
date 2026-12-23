package com.cbpoc.payment.application;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import com.cbpoc.payment.application.PaymentException.Reason;
import com.cbpoc.payment.application.Rail.Answer;
import com.cbpoc.payment.application.Rail.Status;
import com.cbpoc.payment.domain.LedgerEntry;
import com.cbpoc.payment.domain.OrderStatus;
import com.cbpoc.payment.domain.OrderType;
import com.cbpoc.payment.domain.PaymentOrder;
import com.cbpoc.payment.infrastructure.persistence.PaymentRepository;
import com.cbpoc.platform.messaging.Outbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * IN_CLEARING / UNKNOWN_AT_RAIL -> COMPLETED (E4) | REVERSED (E5). Only an explicit SUCCESS or FAILED from the rail ends
 * an order. Silence never does: refunding a customer whom the rail has already paid out loses real money.
 */
@Service
public class OutboundSaga {

    private static final Logger log = LoggerFactory.getLogger(OutboundSaga.class);
    private static final int BATCH = 20;

    private final PaymentRepository orders;
    private final LimitPolicy limits;
    private final Ledger ledger;
    private final Rail rail;
    private final Outbox outbox;
    private final TransactionTemplate tx;
    private final List<Long> backoffSeconds;
    private final long alertAfterSeconds;

    public OutboundSaga(PaymentRepository orders, LimitPolicy limits, Ledger ledger, Rail rail, Outbox outbox,
                        TransactionTemplate tx, @Value("${cbpoc.rail.backoff-seconds}") List<Long> backoffSeconds,
                        @Value("${cbpoc.rail.alert-after-seconds}") long alertAfterSeconds) {
        this.orders = orders;
        this.limits = limits;
        this.ledger = ledger;
        this.rail = rail;
        this.outbox = outbox;
        this.tx = tx;
        this.backoffSeconds = backoffSeconds;
        this.alertAfterSeconds = alertAfterSeconds;
    }

    /** One slow transfer must not hold up the others, so each due order gets its own virtual thread. */
    @Scheduled(fixedDelayString = "${cbpoc.rail.poll-interval-ms}")
    public void poll() {
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (UUID id : orders.findDueAtRail(BATCH)) {
                workers.submit(() -> {
                    try {
                        step(id);
                    } catch (RuntimeException e) {
                        log.warn("outbound {} not finished, will retry: {}", id, e.toString());
                    }
                });
            }
        }
    }

    /**
     * The claim is committed before the rail is called, so after a crash attempt 2 asks instead of sending again. Only
     * NOT_FOUND leads to another send, with the same end-to-end id.
     */
    void step(UUID id) {
        int attempt = orders.claimForRail(id, backoffSeconds);
        if (attempt == 0) {
            return; // another worker has it, or it is finished
        }
        PaymentOrder order = orders.find(id).orElseThrow();
        Answer answer;
        try {
            answer = attempt == 1 ? rail.send(order) : rail.query(id);
            if (answer.status() == Status.NOT_FOUND) {
                answer = rail.send(order);
            }
        } catch (RuntimeException e) {
            log.warn("rail gave no answer for {} (attempt {}): {}", id, attempt, e.toString());
            answer = new Answer(Status.PENDING, null);
        }
        if (answer.status() == Status.SUCCESS || answer.status() == Status.FAILED) {
            resolve(id, answer);
            return;
        }
        orders.unknownAtRail(id);
        if (orders.ageSeconds(id) > alertAfterSeconds) {
            log.error("outbound {} has no outcome after {} s, money is still in clearing", id, alertAfterSeconds);
        }
    }

    /** Applies a definite outcome, from a callback or from a query. Safe to repeat and to run concurrently. */
    public void resolve(UUID id, Answer answer) {
        PaymentOrder order = orders.find(id).filter(o -> o.type() == OrderType.OUTBOUND)
                .orElseThrow(() -> new PaymentException(Reason.PAYMENT_NOT_FOUND, "payment not found"));
        if (order.status().awaitsLedger()) {
            throw new PaymentException(Reason.IN_PROGRESS, "payment is not in clearing yet");
        }
        OrderStatus wanted = answer.status() == Status.SUCCESS ? OrderStatus.COMPLETED : OrderStatus.REVERSED;
        if (!order.status().awaitsRail()) {
            checkAgreement(order, wanted);
            return;
        }
        Ledger.Result result;
        try {
            result = wanted == OrderStatus.COMPLETED
                    ? ledger.post(LedgerEntry.settle(order))
                    : ledger.reverseOrder(order.entryId(), LedgerEntry.reversalId(order), order.id().toString());
        } catch (RuntimeException e) {
            throw new PaymentException(Reason.OUTCOME_UNKNOWN, "ledger did not confirm", e);
        }
        tx.executeWithoutResult(status -> {
            if (result instanceof Ledger.Result.Posted p && orders.finishOutbound(id, wanted, p.entryId(), answer.code())) {
                if (wanted == OrderStatus.REVERSED) {
                    limits.release(order);
                }
                var event = PaymentEvent.of(wanted == OrderStatus.COMPLETED ? PaymentEvent.COMPLETED
                        : PaymentEvent.REVERSED, order, p.entryId());
                outbox.append(event.eventType(), event.key(), event);
            } else {
                // Lost the race, or the ledger refused because the opposite outcome is already booked.
                checkAgreement(orders.lock(id), wanted);
            }
        });
    }

    /** The first booked outcome wins. A contradiction is money at risk: record it for people, never correct it here. */
    private void checkAgreement(PaymentOrder order, OrderStatus wanted) {
        if (order.status() != wanted) {
            orders.flagBreak(order.id(), "rail outcome " + wanted + " contradicts " + order.status());
            log.error("RECON BREAK: rail says {} for payment {} which is {}", wanted, order.id(), order.status());
        }
    }
}
