package com.cbpoc.ledger.adapter.web;

import com.cbpoc.ledger.application.LedgerAccountService;
import com.cbpoc.ledger.application.OpenResult;
import com.cbpoc.ledger.domain.AccountType;
import com.cbpoc.ledger.domain.LedgerAccount;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/ledger-accounts")
public class LedgerAccountController {

    public record OpenLedgerAccountRequest(AccountType type, String currency, String ownerRef, boolean allowNegative) {
    }

    public record LedgerAccountResponse(long id, String code, String type, String normalSide, String currency,
                                        String ownerRef, boolean allowNegative, int bucketCount, String status) {
        static LedgerAccountResponse from(LedgerAccount a) {
            return new LedgerAccountResponse(a.id(), a.code(), a.type().name(), a.normalSide().name(), a.currency(),
                    a.ownerRef(), a.allowNegative(), a.bucketCount(), a.status());
        }
    }

    private final LedgerAccountService service;

    public LedgerAccountController(LedgerAccountService service) {
        this.service = service;
    }

    @PutMapping("/{code}")
    public ResponseEntity<?> open(@PathVariable String code, @RequestBody OpenLedgerAccountRequest body) {
        // Internal accounts (settlement, fee income, ...) come from migrations. Over HTTP only a customer CASA that
        // cannot go negative may be opened, otherwise any caller could create money.
        if (!code.startsWith("2101:CASA:") || body.type() != AccountType.LIABILITY || body.allowNegative()) {
            ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT,
                    "only LIABILITY accounts 2101:CASA:<owner> with allowNegative=false can be opened here");
            p.setProperty("errorCode", "ACCOUNT_NOT_OPENABLE");
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(p);
        }
        return switch (service.open(code, body.type(), body.currency(), body.ownerRef(), body.allowNegative())) {
            case OpenResult.Created c -> ResponseEntity.status(HttpStatus.CREATED).body(LedgerAccountResponse.from(c.account()));
            case OpenResult.Existing e -> ResponseEntity.ok(LedgerAccountResponse.from(e.account()));
            case OpenResult.Mismatch m -> {
                ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, m.reason());
                p.setProperty("errorCode", "ACCOUNT_MISMATCH");
                yield ResponseEntity.status(HttpStatus.CONFLICT).body(p);
            }
        };
    }
}
