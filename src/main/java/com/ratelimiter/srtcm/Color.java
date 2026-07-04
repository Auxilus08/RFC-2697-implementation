package com.ratelimiter.srtcm;

/**
 * Packet color used by srTCM (RFC 2697).
 *
 * GREEN  — serviced from the committed bucket (Tc).
 * YELLOW — serviced from the excess bucket (Te) when Tc lacks tokens.
 * RED    — not serviced; packet is non-conforming.
 */
public enum Color {
    GREEN,
    YELLOW,
    RED
}
