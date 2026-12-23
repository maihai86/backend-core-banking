package com.cbpoc.party.domain;

import java.util.UUID;

public record Party(UUID id, UUID userId, KycTier kycTier, String status) {
}
