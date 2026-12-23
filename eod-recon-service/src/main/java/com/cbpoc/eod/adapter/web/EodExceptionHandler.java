package com.cbpoc.eod.adapter.web;

import com.cbpoc.eod.application.EodException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class EodExceptionHandler {

    @ExceptionHandler
    ProblemDetail stopped(EodException e) {
        var status = switch (e.errorCode()) {
            case "INVALID_REQUEST" -> HttpStatus.BAD_REQUEST;
            case "SAME_PERSON" -> HttpStatus.FORBIDDEN;
            case "NOT_FOUND" -> HttpStatus.NOT_FOUND;
            default -> HttpStatus.CONFLICT;
        };
        var problem = ProblemDetail.forStatusAndDetail(status, e.getMessage());
        problem.setProperty("errorCode", e.errorCode());
        return problem;
    }
}
