package com.cbpoc.eod.application;

import java.util.UUID;

import com.cbpoc.eod.domain.StatementLine.Direction;
import com.cbpoc.eod.domain.SuspenseEntry;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository.Approval;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository.Break;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Four eyes (05): one person proposes who the parked money belongs to, or why a break can be closed; another one decides.
 * Both are taken from their tokens. The checker approves exactly the stored proposal, it cannot be edited.
 */
@Service
public class ApprovalService {

    private final ReconRepository repo;
    private final ReconService recon;
    private final Ledger ledger;
    private final TransactionTemplate tx;

    public ApprovalService(ReconRepository repo, ReconService recon, Ledger ledger, TransactionTemplate tx) {
        this.repo = repo;
        this.recon = recon;
        this.ledger = ledger;
        this.tx = tx;
    }

    /** creditorAccountId: who gets parked money. Null: close a break that needs no entry from here. */
    public Approval propose(long breakId, UUID creditorAccountId, String reason, String maker) {
        if (reason == null || reason.isBlank()) {
            throw new EodException("INVALID_REQUEST", "a reason is required");
        }
        return repo.exclusively(() -> {
            Break b = repo.findBreak(breakId).orElseThrow(() -> new EodException("NOT_FOUND", "no such break"));
            boolean parked = b.status().equals("PARKED");
            boolean waitsForParking = b.type().equals("MISSING_INTERNAL") && b.direction() == Direction.IN;
            if (b.status().equals("RESOLVED") || (!parked && waitsForParking)) {
                throw new EodException("WRONG_STATUS", "break is " + b.status());
            }
            if (parked != (creditorAccountId != null)) {
                throw new EodException("INVALID_REQUEST", parked ? "creditorAccountId is required for parked money"
                        : "only parked money can be released to an account");
            }
            if (repo.hasActiveApproval(breakId)) {
                throw new EodException("ALREADY_PROPOSED", "another proposal is waiting for a decision");
            }
            return repo.propose(breakId, parked ? "SUSPENSE_RELEASE" : "CLOSE_BREAK", creditorAccountId, reason, maker);
        });
    }

    /** Safe to repeat. After an unclear ledger answer the approval stays APPROVED and the next call finishes it. */
    public Approval approve(long id, String checker) {
        return repo.exclusively(() -> {
            Approval a = decidable(id, checker);
            if (a.status().equals("EXECUTED")) {
                return a;
            }
            Break b = repo.findBreak(a.breakId()).orElseThrow();
            if (a.status().equals("PENDING")) {
                if (b.status().equals("RESOLVED")) {
                    repo.decide(id, "REJECTED", checker, "the break was resolved in the meantime");
                    throw new EodException("WRONG_STATUS", "break is already RESOLVED");
                }
                if (a.creditorAccountId() != null && recon.orderHasArrived(b)) {
                    throw new EodException("ORDER_ARRIVED", "the payment exists now, run the reconciliation again");
                }
                repo.decide(id, "APPROVED", checker, null);
            }
            Long entryId = a.creditorAccountId() == null ? null : release(id, a, b);
            tx.executeWithoutResult(status -> {
                repo.resolve(b.id(), entryId, a.reason());
                repo.executed(id);
            });
            return repo.findApproval(id).orElseThrow();
        });
    }

    private long release(long id, Approval a, Break b) {
        try {
            return ledger.post(SuspenseEntry.release(b.id(), a.creditorAccountId(), b.amount(), b.valueDate()));
        } catch (EodException refused) {                 // a definite no, e.g. unknown account: free for a new proposal
            repo.refused(id, refused.getMessage());
            throw refused;
        }
    }

    public Approval reject(long id, String checker, String note) {
        return repo.exclusively(() -> {
            Approval a = decidable(id, checker);
            if (!a.status().equals("PENDING")) {
                throw new EodException("WRONG_STATUS", "proposal is " + a.status());
            }
            repo.decide(id, "REJECTED", checker, note);
            return repo.findApproval(id).orElseThrow();
        });
    }

    private Approval decidable(long id, String checker) {
        Approval a = repo.findApproval(id).orElseThrow(() -> new EodException("NOT_FOUND", "no such proposal"));
        if (a.maker().equals(checker)) {
            throw new EodException("SAME_PERSON", "the maker cannot decide on their own proposal");
        }
        if (a.status().equals("REJECTED")) {
            throw new EodException("WRONG_STATUS", "proposal is REJECTED");
        }
        return a;
    }
}
