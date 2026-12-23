package com.cbpoc.platform.messaging;

import org.jooq.DSLContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Consumer dedupe. Must share the transaction with the handler's side effects. */
public class ProcessedMessages {

    private final DSLContext dsl;

    public ProcessedMessages(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** True the first time (consumer, messageId) is seen. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markIfNew(String consumer, String messageId) {
        return dsl.execute("INSERT INTO processed_messages (consumer, message_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                consumer, messageId) == 1;
    }
}
