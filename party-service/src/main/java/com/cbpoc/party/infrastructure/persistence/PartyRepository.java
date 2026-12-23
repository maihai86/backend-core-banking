package com.cbpoc.party.infrastructure.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import com.cbpoc.party.domain.KycTier;
import com.cbpoc.party.domain.Party;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

@Repository
public class PartyRepository {

    private static final String SELECT = "SELECT id, user_id, kyc_tier, status FROM parties WHERE user_id = ?";

    private final DSLContext dsl;

    public PartyRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public void insertIfAbsent(UUID userId) {
        dsl.execute("INSERT INTO parties (id, user_id) VALUES (?, ?) ON CONFLICT (user_id) DO NOTHING",
                UUID.randomUUID(), userId);
    }

    public Optional<Party> findByUserId(UUID userId) {
        return Optional.ofNullable(dsl.fetchOne(SELECT, userId)).map(PartyRepository::toDomain);
    }

    /** Call inside a transaction, after insertIfAbsent. */
    public Party lockByUserId(UUID userId) {
        return toDomain(dsl.fetchSingle(SELECT + " FOR UPDATE", userId));
    }

    public void updateTier(UUID id, KycTier tier, Instant changedAt) {
        dsl.execute("UPDATE parties SET kyc_tier = ?, kyc_tier_changed_at = ?::timestamptz WHERE id = ?",
                tier.name(), OffsetDateTime.ofInstant(changedAt, ZoneOffset.UTC), id);
    }

    private static Party toDomain(Record r) {
        return new Party(r.get("id", UUID.class), r.get("user_id", UUID.class),
                KycTier.valueOf(r.get("kyc_tier", String.class)), r.get("status", String.class));
    }
}
