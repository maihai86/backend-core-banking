package com.cbpoc.party.adapter.web;

import java.util.UUID;

import com.cbpoc.party.domain.Party;
import com.cbpoc.party.infrastructure.persistence.PartyRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Read-only. There is no endpoint to change kyc_tier: it only changes through events (02). */
@RestController
public class PartyController {

    private final PartyRepository parties;

    public PartyController(PartyRepository parties) {
        this.parties = parties;
    }

    @GetMapping("/parties/by-user/{userId}")
    public ResponseEntity<Party> byUser(@PathVariable UUID userId) {
        return ResponseEntity.of(parties.findByUserId(userId));
    }
}
