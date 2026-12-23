package com.cbpoc.platform.money;

/** ISO 4217 currencies used by the POC. Exponent = number of minor-unit digits. */
public enum Currency {
    VND(0),
    USD(2);

    private final int exponent;

    Currency(int exponent) {
        this.exponent = exponent;
    }

    public int exponent() {
        return exponent;
    }

    public static Currency of(String code) {
        if (code == null) {
            throw new IllegalArgumentException("currency code is required");
        }
        for (Currency c : values()) {
            if (c.name().equals(code)) {
                return c;
            }
        }
        throw new IllegalArgumentException("unsupported currency " + code);
    }
}
