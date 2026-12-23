package com.cbpoc.account.adapter.web;

import java.util.List;
import java.util.UUID;

import com.cbpoc.account.domain.Account;
import com.cbpoc.account.infrastructure.persistence.AccountRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Contract and status only. Balances are read from the ledger. */
@RestController
public class AccountController {

    public record AccountResponse(UUID id, UUID partyId, String productCode, String currency, String ledgerAccountCode,
                                  String status) {
    }

    private final AccountRepository accounts;

    public AccountController(AccountRepository accounts) {
        this.accounts = accounts;
    }

    @GetMapping("/accounts")
    public List<AccountResponse> byParty(@RequestParam UUID partyId) {
        return accounts.findByParty(partyId).stream().map(AccountController::toResponse).toList();
    }

    private static AccountResponse toResponse(Account a) {
        return new AccountResponse(a.id(), a.partyId(), a.productCode(), a.currency(), a.ledgerAccountCode(),
                a.status());
    }
}
