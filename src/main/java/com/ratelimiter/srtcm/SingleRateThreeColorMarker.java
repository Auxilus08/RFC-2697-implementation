package com.ratelimiter.srtcm;

import java.time.Clock;
import java.time.Instant;

/**
 * Single-rate three-color marker (srTCM) in color-blind mode.
 *
 * Marks packets GREEN, YELLOW, or RED using two token buckets (committed and excess).
 * CIR, CBS and EBS are set at construction. Methods are synchronized for simple
 * thread-safety so the marker can be used from multiple threads in tests or demos.
 *
 * See RFC 2697 for the formal specification.
 */
public class SingleRateThreeColorMarker {

    /* ---------- immutable configuration ---------- */

    /** Committed Information Rate in bytes per second. */
    private final long cir;

    /** Committed Burst Size (capacity of bucket C) in bytes. */
    private final long cbs;

    /** Excess Burst Size (capacity of bucket E) in bytes. */
    private final long ebs;

    /** Clock used to measure elapsed time (injectable for testing). */
    private final Clock clock;

    /* ---------- mutable state (guarded by `this`) ---------- */

    /** Current token count in the committed bucket. */
    private long tc;

    /** Current token count in the excess bucket. */
    private long te;

    /**
     * Instant of the last refill. Fractional accrual is preserved: whole tokens
     * are computed from elapsed nanoseconds and lastRefillInstant is advanced
     * only by the time corresponding to those whole tokens; leftover nanoseconds
     * remain for the next refill.
     */
    private Instant lastRefillInstant;

    /**
     * Sub-nanosecond remainder tracking is not needed because {@link Instant}
     * already has nanosecond precision. Instead we track remainder implicitly:
     * we only advance {@code lastRefillInstant} by the time that was actually
     * "consumed" to produce whole tokens. See {@link #refill()}.
     */

    /* ---------- constructors ---------- */

    /**
     * Creates a new srTCM marker.
     *
     * <p><b>Initial state (per spec):</b> both buckets start full —
     * {@code Tc = CBS} and {@code Te = EBS}.</p>
     *
     * @param cirBytesPerSecond Committed Information Rate (bytes/sec), must be &gt; 0
     * @param cbsBytes          Committed Burst Size (bytes), must be &gt; 0
     * @param ebsBytes          Excess Burst Size (bytes), must be &gt; 0
     * @param clock             clock instance for time measurement
     * @throws IllegalArgumentException if any parameter is &le; 0
     */
    public SingleRateThreeColorMarker(long cirBytesPerSecond, long cbsBytes, long ebsBytes, Clock clock) {
        if (cirBytesPerSecond <= 0) {
            throw new IllegalArgumentException("CIR must be > 0, got: " + cirBytesPerSecond);
        }
        if (cbsBytes <= 0) {
            throw new IllegalArgumentException("CBS must be > 0, got: " + cbsBytes);
        }
        if (ebsBytes <= 0) {
            throw new IllegalArgumentException("EBS must be > 0, got: " + ebsBytes);
        }
        if (clock == null) {
            throw new IllegalArgumentException("Clock must not be null");
        }

        this.cir = cirBytesPerSecond;
        this.cbs = cbsBytes;
        this.ebs = ebsBytes;
        this.clock = clock;

        // Initial state: both buckets full.
        this.tc = cbs;
        this.te = ebs;
        this.lastRefillInstant = clock.instant();
    }

    /**
     * Convenience constructor that uses {@link Clock#systemUTC()} as the clock.
     *
     * @see #SingleRateThreeColorMarker(long, long, long, Clock)
     */
    public SingleRateThreeColorMarker(long cirBytesPerSecond, long cbsBytes, long ebsBytes) {
        this(cirBytesPerSecond, cbsBytes, ebsBytes, Clock.systemUTC());
    }

    /* ---------- public API ---------- */

    /**
     * Marks a packet of the given size, returning its color under Color-Blind mode.
     *
     * <p><b>Refill rule:</b> Before marking, elapsed time since the last update is
     * used to accrue tokens at rate {@code CIR}. Accrued tokens fill bucket C
     * (up to CBS) first; overflow then fills bucket E (up to EBS). Excess is
     * discarded. Fractional-token remainders are preserved by advancing the
     * internal timestamp only by the time actually consumed.</p>
     *
     * <p><b>Marking rule (Color-Blind):</b></p>
     * <ol>
     *   <li>If {@code Tc − B ≥ 0} → <b>GREEN</b>, decrement Tc by B.</li>
     *   <li>Else if {@code Te − B ≥ 0} → <b>YELLOW</b>, decrement Te by B.</li>
     *   <li>Else → <b>RED</b>, neither Tc nor Te changes.</li>
     * </ol>
     *
     * @param packetSizeBytes size of the packet in bytes, must be &gt; 0
     * @return the color assigned to the packet
     * @throws IllegalArgumentException if {@code packetSizeBytes} &le; 0
     */
    public synchronized Color mark(int packetSizeBytes) {
        if (packetSizeBytes <= 0) {
            throw new IllegalArgumentException("Packet size must be > 0, got: " + packetSizeBytes);
        }

        refill();

        // Marking rule — Color-Blind mode.
        if (tc >= packetSizeBytes) {
            tc -= packetSizeBytes;
            return Color.GREEN;
        } else if (te >= packetSizeBytes) {
            te -= packetSizeBytes;
            return Color.YELLOW;
        } else {
            // RED: neither bucket is decremented.
            return Color.RED;
        }
    }

    /**
     * Marks a packet using <b>Color-Aware</b> mode.
     *
     * <p>The packet arrives with a pre-assigned color ({@code preColor}). The rules are:</p>
     * <ul>
     *   <li>A pre-marked {@link Color#GREEN} packet is tested against Tc first (→ GREEN),
     *       then Te (→ YELLOW), then RED — identical to Color-Blind mode.</li>
     *   <li>A pre-marked {@link Color#YELLOW} packet is tested <em>only</em> against Te:
     *       if {@code Te − B ≥ 0} it stays YELLOW ({@code Te -= B}), otherwise it is
     *       demoted to RED (no bucket changes). It is <em>never</em> promoted to GREEN.</li>
     *   <li>A pre-marked {@link Color#RED} packet always stays RED; no bucket changes.</li>
     * </ul>
     *
     * @param packetSizeBytes size of the packet in bytes, must be &gt; 0
     * @param preColor        the pre-assigned color of the packet
     * @return the (possibly demoted) color assigned to the packet
     * @throws IllegalArgumentException if {@code packetSizeBytes} &le; 0 or {@code preColor} is null
     */
    public synchronized Color mark(int packetSizeBytes, Color preColor) {
        if (packetSizeBytes <= 0) {
            throw new IllegalArgumentException("Packet size must be > 0, got: " + packetSizeBytes);
        }
        if (preColor == null) {
            throw new IllegalArgumentException("Pre-color must not be null");
        }

        refill();

        return switch (preColor) {
            case GREEN -> {
                // Same as Color-Blind: try Tc, then Te, then RED.
                if (tc >= packetSizeBytes) {
                    tc -= packetSizeBytes;
                    yield Color.GREEN;
                } else if (te >= packetSizeBytes) {
                    te -= packetSizeBytes;
                    yield Color.YELLOW;
                } else {
                    yield Color.RED;
                }
            }
            case YELLOW -> {
                // Only check Te. Never promoted to GREEN.
                if (te >= packetSizeBytes) {
                    te -= packetSizeBytes;
                    yield Color.YELLOW;
                } else {
                    yield Color.RED;
                }
            }
            case RED -> Color.RED; // Always stays RED, no bucket change.
        };
    }

    /* ---------- internals ---------- */

    /** Refills buckets; preserves fractional-token remainder by advancing
     *  lastRefillInstant only for whole tokens. Called while synchronized. */
    private void refill() {
        Instant now = clock.instant();

        // Compute elapsed time in nanoseconds.
        long elapsedNanos = java.time.Duration.between(lastRefillInstant, now).toNanos();
        if (elapsedNanos <= 0) {
            // Clock hasn't moved forward (or moved backward) — nothing to accrue.
            return;
        }

        // Tokens accrued = elapsedNanos * CIR / 1_000_000_000.
        // Use long arithmetic; for very large CIR × elapsedNanos we might overflow,
        // but for production-reasonable values (CIR < 10 Gbps, intervals < minutes)
        // this is safe. A BigDecimal path could be added if needed.
        long accruedTokens = elapsedNanos * cir / 1_000_000_000L;

        if (accruedTokens <= 0) {
            // Not enough time has passed to accrue even one token — carry forward.
            return;
        }

        // Compute the nanoseconds "consumed" by those whole tokens, so we keep
        // the remainder for next time.
        long consumedNanos = accruedTokens * 1_000_000_000L / cir;
        lastRefillInstant = lastRefillInstant.plusNanos(consumedNanos);

        // Fill Tc first, up to CBS.
        long spaceInC = cbs - tc;
        long toC = Math.min(accruedTokens, spaceInC);
        tc += toC;
        long remaining = accruedTokens - toC;

        // Spill into Te, up to EBS.
        if (remaining > 0) {
            long spaceInE = ebs - te;
            long toE = Math.min(remaining, spaceInE);
            te += toE;
            // Any further remaining tokens are discarded.
        }
    }

    /* ---------- package-private accessors for testing ---------- */

    /** Returns current Tc value (for testing). */
    synchronized long getTc() { return tc; }

    /** Returns current Te value (for testing). */
    synchronized long getTe() { return te; }
}
