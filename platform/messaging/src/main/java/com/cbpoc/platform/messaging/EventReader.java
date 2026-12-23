package com.cbpoc.platform.messaging;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Parses a raw JSON event value. Unknown fields are ignored (05: consumers ignore fields they do not know). */
public class EventReader {

    private final JsonMapper json;

    public EventReader(JsonMapper json) {
        this.json = json;
    }

    public <T> T read(String body, Class<T> type) {
        T event;
        try {
            event = json.readValue(body, type);
        } catch (JacksonException e) {
            // Do not attach the body: it may contain PII.
            throw new InvalidMessageException("cannot parse " + type.getSimpleName(), e);
        }
        if (event == null) {
            throw new InvalidMessageException("empty " + type.getSimpleName());
        }
        return event;
    }
}
