package com.cbpoc.payment.adapter.web;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.cbpoc.payment.infrastructure.persistence.ReconQueries;
import com.cbpoc.payment.infrastructure.persistence.ReconQueries.ReconOrder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read-only view for reconciliation (scope payment:recon). Shows orders that are still open too; events do not. */
@RestController
@RequestMapping("/recon/orders")
public class ReconController {

    public record Lookup(String source, List<String> refs) {
    }

    private final ReconQueries orders;

    public ReconController(ReconQueries orders) {
        this.orders = orders;
    }

    /** Ordered by payment id; pass the last one as `after` to get the next page. */
    @GetMapping
    public List<ReconOrder> byValueDate(@RequestParam String source, @RequestParam LocalDate from,
                                        @RequestParam LocalDate to,
                                        @RequestParam(defaultValue = "00000000-0000-0000-0000-000000000000") UUID after) {
        return orders.byValueDate(source, from, to, after);
    }

    @PostMapping("/lookup")
    public List<ReconOrder> byRef(@RequestBody Lookup body) {
        return orders.byRef(body.source(), body.refs());
    }
}
