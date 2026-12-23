package com.cbpoc.party.domain;

import java.util.Optional;

/**
 * Anti-corruption layer (08 section 4): the KYC vocabulary stops here. Values are the member names of the .NET enum
 * KycService.Domain.ValueObjects.RiskLevel, which the producer writes with ToString().
 */
public final class RiskLevelAcl {

    private RiskLevelAcl() {
    }

    /** Tier granted by an approval; empty means "approved, but leave the tier alone" (high risk, PEP). */
    public static Optional<KycTier> tierFor(String riskLevel) {
        return switch (riskLevel) {
            case "Low", "Medium" -> Optional.of(KycTier.T1);
            case "High", "Pep" -> Optional.empty();
            default -> throw new IllegalArgumentException("unknown risk level");
        };
    }
}
