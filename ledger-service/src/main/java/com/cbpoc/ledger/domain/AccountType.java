package com.cbpoc.ledger.domain;

/** Account types of the chart of accounts and the side that increases them (01 "Normal side"). */
public enum AccountType {
    ASSET(Side.DR),
    LIABILITY(Side.CR),
    EQUITY(Side.CR),
    INCOME(Side.CR),
    EXPENSE(Side.DR);

    private final Side normalSide;

    AccountType(Side normalSide) {
        this.normalSide = normalSide;
    }

    public Side normalSide() {
        return normalSide;
    }
}
