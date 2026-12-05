package ru.cherdakmd.chrdkregister.api;

import java.util.UUID;

/** Test-only reflection target; this is not the Core implementation. */
public record BankCharge(String source, UUID lineage, long sequence, UUID transaction, UUID payer,
                         long price, long debit, long cash, long change, String inventoryHash,
                         String stateHash, boolean minor, int rateBps) {
    public enum Status { MISSING, COMMITTED, UNAVAILABLE, CONFLICT }
}
