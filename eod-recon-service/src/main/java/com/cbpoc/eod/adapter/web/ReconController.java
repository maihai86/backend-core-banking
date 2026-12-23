package com.cbpoc.eod.adapter.web;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.cbpoc.eod.application.ApprovalService;
import com.cbpoc.eod.application.ReconService;
import com.cbpoc.eod.domain.StatementLine;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository.Approval;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository.Break;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Maker and checker are the subject of the verified token, never a field of the request. */
@RestController
@RequestMapping("/recon")
public class ReconController {

    public record Statement(String source, LocalDate statementDate, List<StatementLine> lines) {
    }

    public record Proposal(UUID creditorAccountId, String reason) {
    }

    public record Rejection(String note) {
    }

    private final ReconService recon;
    private final ApprovalService approvals;
    private final ReconRepository repo;

    public ReconController(ReconService recon, ApprovalService approvals, ReconRepository repo) {
        this.recon = recon;
        this.approvals = approvals;
        this.repo = repo;
    }

    /** Returns every break that is still unresolved. */
    @PostMapping("/statements")
    public List<Break> statement(@RequestBody Statement body, @AuthenticationPrincipal Jwt caller) {
        return recon.reconcile(body.source(), body.statementDate(), body.lines(), caller.getClaimAsString("azp"));
    }

    @GetMapping("/breaks")
    public List<Break> breaks() {
        return repo.unresolved();
    }

    @PostMapping("/breaks/{id}/proposals")
    public Approval propose(@PathVariable long id, @RequestBody Proposal body, @AuthenticationPrincipal Jwt maker) {
        return approvals.propose(id, body.creditorAccountId(), body.reason(), maker.getSubject());
    }

    @GetMapping("/approvals")
    public List<Approval> waiting() {
        return repo.pendingApprovals();
    }

    @PostMapping("/approvals/{id}/approve")
    public Approval approve(@PathVariable long id, @AuthenticationPrincipal Jwt checker) {
        return approvals.approve(id, checker.getSubject());
    }

    @PostMapping("/approvals/{id}/reject")
    public Approval reject(@PathVariable long id, @RequestBody Rejection body, @AuthenticationPrincipal Jwt checker) {
        return approvals.reject(id, checker.getSubject(), body.note());
    }
}
