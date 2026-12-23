package com.cbpoc.eod.adapter.web;

import java.time.LocalDate;

import com.cbpoc.eod.application.EodException;
import com.cbpoc.eod.application.EodService;
import com.cbpoc.eod.infrastructure.persistence.EodRepository.Run;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 200: the day is completed, now or since an earlier call. 409: stopped, the reason is in the body; call it again. */
@RestController
public class EodController {

    private final EodService service;

    public EodController(EodService service) {
        this.service = service;
    }

    @PostMapping("/eod/{day}/run")
    public Run run(@PathVariable LocalDate day) {
        return service.run(day);
    }

    @ExceptionHandler(EodException.class)
    ProblemDetail stopped(EodException e) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
        problem.setProperty("errorCode", e.errorCode());
        return problem;
    }
}
