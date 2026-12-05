package ru.cherdakmd.chrdkregister.api;

/** Test-only reflection target; not a real payment hash. */
public final class AuctionPayment {
    public static String hash(String before, String after) { return before + ":" + after; }
    private AuctionPayment() { }
}
