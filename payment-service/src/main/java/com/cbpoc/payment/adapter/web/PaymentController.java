package com.cbpoc.payment.adapter.web;

import java.util.UUID;

import com.cbpoc.payment.application.OutboundSaga;
import com.cbpoc.payment.application.PaymentException;
import com.cbpoc.payment.application.PaymentService;
import com.cbpoc.payment.application.Rail;
import com.cbpoc.payment.domain.OrderStatus;
import com.cbpoc.payment.domain.OrderType;
import com.cbpoc.payment.domain.PaymentOrder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PaymentController {

    public record TransferRequest(UUID debtorAccountId, UUID creditorAccountId, Long amount, String currency) {
    }

    public record OutboundRequest(UUID debtorAccountId, String creditorBank, String creditorAccountNo, Long amount,
                                  String currency) {
    }

    public enum RailOutcome {
        SUCCESS, FAILED
    }

    public record RailCallback(UUID endToEndId, RailOutcome status, String code) {
    }

    public record CreditNotification(String railRef, UUID creditorAccountId, Long amount, String currency) {
    }

    public record PaymentResponse(UUID paymentId, String type, String status, UUID debtorAccountId,
                                  UUID creditorAccountId, String creditorBank, String creditorAccountNo, long amount,
                                  long fee, String currency, String rejectCode) {
        static PaymentResponse from(PaymentOrder o) {
            return new PaymentResponse(o.id(), o.type().name(), o.status().name(), o.debtorAccountId(),
                    o.creditorAccountId(), o.creditorBank(), o.creditorAccountNo(), o.amount(), o.fee(), o.currency(), o.rejectCode());
        }
    }

    private final PaymentService payments;
    private final OutboundSaga saga;

    public PaymentController(PaymentService payments, OutboundSaga saga) {
        this.payments = payments;
        this.saga = saga;
    }

    @PostMapping("/payments")
    public ResponseEntity<?> transfer(@AuthenticationPrincipal Jwt caller,
                                      @RequestHeader("Idempotency-Key") String key,
                                      @RequestBody TransferRequest body) {
        if (body.debtorAccountId() == null) {
            throw invalid("debtorAccountId is required");
        }
        requireCommon(body.creditorAccountId(), body.amount(), body.currency());
        return toResponse(payments.transfer(userOf(caller), key, body.debtorAccountId(), body.creditorAccountId(),
                body.amount(), body.currency()));
    }

    /** 202: the money has left the account, the other bank's answer comes later. Poll GET /payments/{id}. */
    @PostMapping("/payments/outbound")
    public ResponseEntity<?> transferOut(@AuthenticationPrincipal Jwt caller,
                                         @RequestHeader("Idempotency-Key") String key,
                                         @RequestBody OutboundRequest body) {
        if (body.debtorAccountId() == null || body.creditorBank() == null || body.creditorAccountNo() == null
                || body.amount() == null || body.currency() == null) {
            throw invalid("debtorAccountId, creditorBank, creditorAccountNo, amount and currency are required");
        }
        return toResponse(payments.transferOut(userOf(caller), key, body.debtorAccountId(), body.creditorBank(),
                body.creditorAccountNo(), body.amount(), body.currency()));
    }

    /** The rail repeats a callback until it gets a 2xx, so 409 and 503 mean "try again later". */
    @PostMapping("/rail/callbacks")
    public ResponseEntity<Void> railCallback(@RequestBody RailCallback body) {
        if (body.endToEndId() == null || body.status() == null) {
            throw invalid("endToEndId and status are required");
        }
        saga.resolve(body.endToEndId(), new Rail.Answer(Rail.Status.valueOf(body.status().name()), body.code()));
        return ResponseEntity.ok().build();
    }

    @GetMapping("/payments/{id}")
    public PaymentResponse get(@AuthenticationPrincipal Jwt caller, @PathVariable UUID id) {
        return PaymentResponse.from(payments.findOwnedBy(id, userOf(caller)));
    }

    @PostMapping("/rail/credits")
    public ResponseEntity<?> credit(@AuthenticationPrincipal Jwt caller, @RequestBody CreditNotification body) {
        requireCommon(body.creditorAccountId(), body.amount(), body.currency());
        return toResponse(payments.credit(caller.getClaimAsString("azp"), body.railRef(), body.creditorAccountId(),
                body.amount(), body.currency()));
    }

    /** Derived from the order alone, so a replay of a finished payment gets the same answer as the first call. */
    private static ResponseEntity<?> toResponse(PaymentOrder order) {
        if (order.status() != OrderStatus.REJECTED) {
            int status = order.type() == OrderType.OUTBOUND ? 202 : 201;
            return ResponseEntity.status(status).body(PaymentResponse.from(order));
        }
        ProblemDetail p = problem(422, order.rejectCode(), "payment rejected");
        p.setProperty("paymentId", order.id());
        return ResponseEntity.status(422).body(p);
    }

    @ExceptionHandler
    ResponseEntity<ProblemDetail> onPaymentException(PaymentException e) {
        int status = switch (e.reason()) {
            case INVALID_REQUEST -> 400;
            case DEBTOR_NOT_FOUND, PAYMENT_NOT_FOUND -> 404;
            case CREDITOR_NOT_FOUND, IDEMPOTENCY_KEY_REUSED -> 422;
            case IN_PROGRESS -> 409;
            case OUTCOME_UNKNOWN -> 503;
        };
        var response = ResponseEntity.status(status);
        if (status == 409 || status == 503) {
            response.header(HttpHeaders.RETRY_AFTER, "5"); // retry with the SAME key
        }
        return response.body(problem(status, e.reason().name(), e.getMessage()));
    }

    private static UUID userOf(Jwt caller) {
        try {
            return UUID.fromString(caller.getSubject());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new AccessDeniedException("token has no user id");
        }
    }

    private static void requireCommon(UUID creditor, Long amount, String currency) {
        if (creditor == null || amount == null || currency == null) {
            throw invalid("creditorAccountId, amount and currency are required");
        }
    }

    private static PaymentException invalid(String message) {
        return new PaymentException(PaymentException.Reason.INVALID_REQUEST, message);
    }

    private static ProblemDetail problem(int status, String errorCode, String detail) {
        ProblemDetail p = ProblemDetail.forStatus(status);
        p.setDetail(detail);
        p.setProperty("errorCode", errorCode);
        return p;
    }
}
