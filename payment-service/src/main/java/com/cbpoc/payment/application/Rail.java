package com.cbpoc.payment.application;

import java.util.UUID;

import com.cbpoc.payment.domain.PaymentOrder;

/** Port to the external rail. The end-to-end id is the order id, so the rail can recognise a resend. */
public interface Rail {

    enum Status {
        PENDING, SUCCESS, FAILED, NOT_FOUND
    }

    record Answer(Status status, String code) {
    }

    /** Throws when no usable answer came back: the rail may or may not have the transfer. */
    Answer send(PaymentOrder order);

    Answer query(UUID orderId);
}
