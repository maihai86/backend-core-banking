package com.cbpoc.party.application;

import java.time.Instant;
import java.util.UUID;

import com.cbpoc.party.domain.KycTier;
import com.cbpoc.party.domain.Party;
import com.cbpoc.party.domain.RiskLevelAcl;
import com.cbpoc.party.infrastructure.persistence.PartyRepository;
import com.cbpoc.platform.messaging.Outbox;
import com.cbpoc.platform.messaging.ProcessedMessages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PartyOnboardingService {

    static final String KYC_APPROVED_CONSUMER = "party.kyc-approved";

    private static final Logger log = LoggerFactory.getLogger(PartyOnboardingService.class);

    private final PartyRepository parties;
    private final ProcessedMessages processed;
    private final Outbox outbox;

    public PartyOnboardingService(PartyRepository parties, ProcessedMessages processed, Outbox outbox) {
        this.parties = parties;
        this.processed = processed;
        this.outbox = outbox;
    }

    /** Naturally idempotent (UNIQUE user_id), so it needs no processed_messages row. */
    @Transactional
    public void userRegistered(UUID userId) {
        parties.insertIfAbsent(userId);
    }

    /**
     * The two source topics have no mutual order, so the approval may arrive before the registration: create the party
     * here too. The event has no id of its own; a case is approved once, so its id is the dedupe key.
     */
    @Transactional
    public void kycApproved(UUID kycCaseId, UUID userId, String riskLevel, Instant approvedAt) {
        var granted = RiskLevelAcl.tierFor(riskLevel);
        if (!processed.markIfNew(KYC_APPROVED_CONSUMER, kycCaseId.toString())) {
            return;
        }
        parties.insertIfAbsent(userId);
        Party party = parties.lockByUserId(userId);
        if (granted.isEmpty()) {
            log.warn("KYC case {} approved without tier upgrade, manual review needed for party {}", kycCaseId,
                    party.id());
            return;
        }
        KycTier newTier = granted.get();
        // An eKYC approval only ever raises the tier: it must not pull a T2/T3 customer back to T1.
        if (newTier.compareTo(party.kycTier()) <= 0) {
            return;
        }
        parties.updateTier(party.id(), newTier, approvedAt);
        outbox.append(PartyKycTierChanged.TOPIC, party.id().toString(),
                PartyKycTierChanged.of(party.id(), userId, party.kycTier(), newTier, approvedAt));
    }
}
