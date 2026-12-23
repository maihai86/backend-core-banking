package com.cbpoc.account.application;

import java.time.Duration;
import java.util.UUID;

import com.cbpoc.account.domain.Account;
import com.cbpoc.account.infrastructure.persistence.AccountRepository;
import com.cbpoc.platform.messaging.Outbox;
import com.cbpoc.platform.messaging.ProcessedMessages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Opening spans two databases, so there is no 2PC: record the intent (PENDING), call the ledger idempotently, then turn
 * ACTIVE. One path does both the first attempt and every retry, so a crash at any point heals on the next poll.
 */
@Service
public class AccountOpeningService {

    static final String TIER_CHANGED_CONSUMER = "account.party-kyc-tier-changed";
    static final Duration MAX_BACKOFF = Duration.ofMinutes(5);

    private static final Logger log = LoggerFactory.getLogger(AccountOpeningService.class);

    private final AccountRepository accounts;
    private final ProcessedMessages processed;
    private final Outbox outbox;
    private final LedgerAccounts ledger;
    private final TransactionTemplate tx;

    public AccountOpeningService(AccountRepository accounts, ProcessedMessages processed, Outbox outbox,
                                 LedgerAccounts ledger, TransactionTemplate tx) {
        this.accounts = accounts;
        this.processed = processed;
        this.outbox = outbox;
        this.ledger = ledger;
        this.tx = tx;
    }

    /** Step 1: the intent. The partial unique index stops a second CASA even when the event id differs. */
    public void requestCasa(UUID eventId, UUID partyId) {
        tx.executeWithoutResult(status -> {
            if (processed.markIfNew(TIER_CHANGED_CONSUMER, eventId.toString())) {
                accounts.insertPendingCasaIfAbsent(partyId);
            }
        });
    }

    /** Steps 2 and 3. The HTTP call runs outside any transaction, so a slow ledger never holds a connection. */
    @Scheduled(fixedDelayString = "${cbpoc.account.activation-interval-ms:1000}")
    public void activatePending() {
        for (Account account : accounts.findDuePending(50)) {
            try {
                ledger.open(account);
            } catch (RuntimeException e) {
                Duration wait = backoff(account.attempts());
                accounts.recordFailure(account.id(), e.toString(), wait);
                log.warn("ledger did not confirm account {}, retry in {}: {}", account.id(), wait, e.toString());
                continue;
            }
            tx.executeWithoutResult(status -> {
                if (accounts.activate(account.id())) {
                    outbox.append(AccountOpened.TOPIC, account.id().toString(), AccountOpened.of(account));
                }
            });
        }
    }

    static Duration backoff(int attempts) {
        Duration wait = Duration.ofSeconds(1L << Math.min(attempts, 10));
        return wait.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : wait;
    }
}
