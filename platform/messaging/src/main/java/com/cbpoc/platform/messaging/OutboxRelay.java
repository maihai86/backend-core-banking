package com.cbpoc.platform.messaging;

import java.util.concurrent.TimeUnit;

import org.jooq.DSLContext;
import org.jooq.Record;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes unpublished outbox rows in id order. At-least-once: a crash between send and commit re-sends, consumers
 * dedupe. The advisory lock keeps one active relay per database, which preserves per-key order (05: SKIP LOCKED with
 * several pollers does not).
 */
public class OutboxRelay {

    static final long RELAY_LOCK_KEY = 7_340_100L;
    static final int BATCH = 100;

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final DSLContext dsl;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;

    public OutboxRelay(DSLContext dsl, TransactionTemplate tx, KafkaTemplate<String, String> kafka) {
        this.dsl = dsl;
        this.tx = tx;
        this.kafka = kafka;
    }

    @Scheduled(fixedDelayString = "${cbpoc.outbox.poll-interval-ms:500}")
    public void poll() {
        publishBatch();
    }

    /** Returns how many rows were published. Stops at the first failed send so later rows never overtake it. */
    public int publishBatch() {
        Integer published = tx.execute(status -> {
            boolean leader = Boolean.TRUE.equals(
                    dsl.fetchValue("SELECT pg_try_advisory_xact_lock(?)", RELAY_LOCK_KEY));
            if (!leader) {
                return 0;
            }
            int count = 0;
            for (Record row : dsl.fetch("""
                    SELECT id, topic, key, payload::text AS body FROM outbox
                    WHERE published_at IS NULL ORDER BY id LIMIT ?
                    """, BATCH)) {
                Long id = row.get("id", Long.class);
                if (!send(id, row.get("topic", String.class), row.get("key", String.class),
                        row.get("body", String.class))) {
                    break;
                }
                dsl.execute("UPDATE outbox SET published_at = now() WHERE id = ?", id);
                count++;
            }
            return count;
        });
        return published == null ? 0 : published;
    }

    private boolean send(Long id, String topic, String key, String body) {
        try {
            kafka.send(topic, key, body).get(10, TimeUnit.SECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("outbox row {} not published to {}, will retry: {}", id, topic, e.toString());
            return false;
        }
    }
}
