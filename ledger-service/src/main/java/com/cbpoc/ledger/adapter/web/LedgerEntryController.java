package com.cbpoc.ledger.adapter.web;

import com.cbpoc.ledger.application.PostingService;
import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostResult;
import com.cbpoc.ledger.domain.PostingLine;
import com.cbpoc.ledger.domain.Side;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * POST /ledger/entries (Payment -> Ledger, synchronous, idempotent by transactionId; 08 §3).
 * 201 Posted · 200 Duplicate (callers treat it exactly like Posted, 03) · 409 Conflict · 422 InsufficientFunds / Rejected.
 */
@RestController
@RequestMapping("/ledger/entries")
public class LedgerEntryController {

    public record LineDto(String accountCode, Side side, long amount, String currency, Integer bucketHint) {
    }

    /** No reversesEntryId: an E8 reversal is only created via POST /ledger/entries/{id}/reversals. */
    public record PostEntryRequest(UUID transactionId, String entryType, String orderRef, LocalDate valueDate,
                                   List<LineDto> lines) {
    }

    public record ReverseEntryRequest(UUID transactionId, String orderRef) {
    }

    public record EntryResponse(String status, long entryId, Map<String, Long> available) {
    }

    private static final int UNPROCESSABLE = 422;

    private final PostingService service;

    public LedgerEntryController(PostingService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<?> post(@RequestBody PostEntryRequest body, @AuthenticationPrincipal Jwt caller,
                                  Authentication authentication) {
        requireEodFor(isBankInternal(body.entryType()), authentication);
        // Without this a caller could post an "OUTBOUND_REVERSE" that mirrors nothing.
        if (body.entryType() != null && (body.entryType().endsWith("_REVERSE") || body.entryType().equals("REVERSAL"))) {
            return toResponse(new PostResult.Rejected("use POST /ledger/entries/{id}/reversals"));
        }
        List<PostingLine> lines = body.lines() == null ? List.of() : body.lines().stream()
                .map(l -> new PostingLine(l.accountCode(), l.side(), l.amount(), l.currency(), l.bucketHint()))
                .toList();
        return toResponse(service.post(new PostRequest(body.transactionId(), body.entryType(), body.orderRef(),
                body.valueDate(), null, clientOf(caller), lines)));
    }

    @PostMapping("/{entryId}/reversals")
    public ResponseEntity<?> reverse(@PathVariable long entryId, @RequestBody ReverseEntryRequest body,
                                     @AuthenticationPrincipal Jwt caller, Authentication authentication) {
        requireEodFor(service.entryType(entryId).filter(LedgerEntryController::isBankInternal).isPresent(),
                authentication);
        return toResponse(body.orderRef() == null
                ? service.reverse(entryId, body.transactionId(), clientOf(caller))
                : service.reverseOrder(entryId, body.orderRef(), body.transactionId(), clientOf(caller)));
    }

    /** Interest and suspense: ledger:post alone (Payment) would bypass the four-eyes release of eod-recon-service. */
    private static boolean isBankInternal(String entryType) {
        return entryType != null && (entryType.startsWith("INTEREST_") || entryType.startsWith("SUSPENSE_"));
    }

    private static void requireEodFor(boolean bankInternal, Authentication caller) {
        if (bankInternal && caller.getAuthorities().stream().noneMatch(a -> "SCOPE_ledger:eod".equals(a.getAuthority()))) {
            throw new AccessDeniedException("entry type needs scope ledger:eod");
        }
    }

    /** created_by is audit evidence, so it comes from the verified token and never from the body. */
    private static String clientOf(Jwt caller) {
        return caller.getClaimAsString("azp");
    }

    static ResponseEntity<?> toResponse(PostResult result) {
        return switch (result) {
            case PostResult.Posted p -> ResponseEntity.status(HttpStatus.CREATED)
                    .body(new EntryResponse("POSTED", p.entryId(), p.newAvailable()));
            case PostResult.Duplicate d -> ResponseEntity.ok(new EntryResponse("DUPLICATE", d.originalEntryId(), Map.of()));
            case PostResult.Conflict c -> problem(HttpStatus.CONFLICT.value(), "CONFLICT",
                    "transaction_id reused with different payload", Map.<String, Object>of("originalEntryId", c.originalEntryId()));
            case PostResult.InsufficientFunds f -> problem(UNPROCESSABLE, "INSUFFICIENT_FUNDS",
                    "insufficient funds on " + f.accountCode(), Map.<String, Object>of("accountCode", f.accountCode()));
            case PostResult.Rejected r -> problem(UNPROCESSABLE, "REJECTED", r.reason(), Map.of());
        };
    }

    private static ResponseEntity<ProblemDetail> problem(int status, String errorCode, String detail,
                                                         Map<String, Object> properties) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(status), detail);
        p.setProperty("errorCode", errorCode);
        properties.forEach(p::setProperty);
        return ResponseEntity.status(status).body(p);
    }
}
