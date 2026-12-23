package com.cbpoc.ledger.adapter.web;

import com.cbpoc.ledger.application.BusinessDayService;
import com.cbpoc.ledger.application.BusinessDayService.DayNotClosedException;
import com.cbpoc.ledger.application.BusinessDayService.Result;
import com.cbpoc.ledger.domain.ValueDateMovement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/** Used by eod-recon-service only (scope ledger:eod). Every call can be repeated. */
@RestController
@RequestMapping("/ledger/business-days/{day}")
public class BusinessDayController {

    private static final Logger log = LoggerFactory.getLogger(BusinessDayController.class);
    static final int MAX_PAGE = 1000;

    public record CutOffResponse(LocalDate nextDay) {
    }

    private final BusinessDayService service;

    public BusinessDayController(BusinessDayService service) {
        this.service = service;
    }

    @PostMapping("/cut-off")
    public ResponseEntity<?> cutOff(@PathVariable LocalDate day, @RequestParam LocalDate nextDay) {
        return toResponse(day, service.cutOff(day, nextDay));
    }

    @PostMapping("/close")
    public ResponseEntity<?> close(@PathVariable LocalDate day) {
        return toResponse(day, service.close(day));
    }

    @GetMapping("/movements")
    public List<ValueDateMovement> movements(@PathVariable LocalDate day, @RequestParam String accountPrefix,
                                             @RequestParam(defaultValue = "") String afterCode,
                                             @RequestParam(defaultValue = "1900-01-01") LocalDate afterValueDate,
                                             @RequestParam(defaultValue = "1000") int limit) {
        return service.movements(day, accountPrefix, afterCode, afterValueDate, Math.clamp(limit, 1, MAX_PAGE));
    }

    @ExceptionHandler(DayNotClosedException.class)
    ResponseEntity<ProblemDetail> notClosed(DayNotClosedException e) {
        return problem(HttpStatus.CONFLICT, "DAY_NOT_CLOSED", e.getMessage());
    }

    private static ResponseEntity<?> toResponse(LocalDate day, Result result) {
        return switch (result) {
            case Result.CutOff c -> ResponseEntity.ok(new CutOffResponse(c.nextDay()));
            case Result.Done d -> ResponseEntity.noContent().build();
            case Result.Refused r -> problem(HttpStatus.UNPROCESSABLE_CONTENT, "REJECTED", r.reason());
            case Result.CheckFailed f -> {
                log.error("EOD self-check of {} failed, the day stays CLOSING: {}", day, f.problems());
                yield problem(HttpStatus.UNPROCESSABLE_CONTENT, "SELF_CHECK_FAILED", String.join("; ", f.problems()));
            }
        };
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String errorCode, String detail) {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        p.setProperty("errorCode", errorCode);
        return ResponseEntity.status(status).body(p);
    }
}
