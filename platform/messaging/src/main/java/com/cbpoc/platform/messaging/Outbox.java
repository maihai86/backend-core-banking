package com.cbpoc.platform.messaging;

import org.jooq.DSLContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Appends an event in the caller's transaction, so the state change and the event commit or roll back together. */
public class Outbox {

    private final DSLContext dsl;
    private final JsonMapper json;

    public Outbox(DSLContext dsl, JsonMapper json) {
        this.dsl = dsl;
        this.json = json;
    }

    /** MANDATORY: calling this outside a transaction is the dual-write bug, so it fails instead. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(String topic, String aggregateId, Object event) {
        dsl.execute("INSERT INTO outbox (aggregate_id, topic, key, payload) VALUES (?, ?, ?, ?::jsonb)",
                aggregateId, topic, aggregateId, json.writeValueAsString(event));
    }
}
