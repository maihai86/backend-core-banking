package com.cbpoc.eod.application;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

import com.cbpoc.eod.domain.RailOrder;

/** Port to payment-service, read only. source is the id of the bank or rail as Payment knows it. */
public interface Payments {

    List<RailOrder> byRefs(String source, Collection<String> refs);

    /** All orders of these value dates, open ones included. */
    List<RailOrder> byValueDate(String source, LocalDate from, LocalDate to);
}
