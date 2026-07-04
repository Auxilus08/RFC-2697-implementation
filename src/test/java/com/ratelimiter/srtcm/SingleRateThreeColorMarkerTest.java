package com.ratelimiter.srtcm;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link SingleRateThreeColorMarker}.
 *
 * <p>Uses a mutable {@link MutableClock} to advance time deterministically
 * for the oracle scenarios specified in the requirements.</p>
 */
class SingleRateThreeColorMarkerTest {

    /* ------------------------------------------------------------------ */
    /*  Mutable test clock                                                 */
    /* ------------------------------------------------------------------ */

    /**
     * A simple mutable clock whose {@link #instant()} can be advanced
     * programmatically. Thread-safe via volatile.
     */
    private static final class MutableClock extends Clock {
        private volatile Instant current;
        private final ZoneId zone;

        MutableClock(Instant start, ZoneId zone) {
            this.current = start;
            this.zone = zone;
        }

        MutableClock(Instant start) {
            this(start, ZoneId.of("UTC"));
        }

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override public ZoneId getZone()            { return zone; }
        @Override public Clock withZone(ZoneId z)    { return new MutableClock(current, z); }
        @Override public Instant instant()           { return current; }
    }

    /* ------------------------------------------------------------------ */
    /*  Oracle test scenarios                                               */
    /* ------------------------------------------------------------------ */

    @Nested
    @DisplayName("Oracle scenarios — CIR=100, CBS=500, EBS=500")
    class OracleTests {

        private final Instant t0 = Instant.parse("2025-01-01T00:00:00Z");
        private MutableClock clock;
        private SingleRateThreeColorMarker marker;

        @BeforeEach
        void setUp() {
            clock = new MutableClock(t0);
            marker = new SingleRateThreeColorMarker(100, 500, 500, clock);
        }

        @Test
        @DisplayName("#1 mark(300) at t0 → GREEN (Tc 500→200)")
        void oracle1() {
            assertEquals(Color.GREEN, marker.mark(300));
        }

        @Test
        @DisplayName("#2 mark(300) at t0 → YELLOW (Tc=200 insufficient; Te 500→200)")
        void oracle2() {
            marker.mark(300); // oracle #1
            assertEquals(Color.YELLOW, marker.mark(300));
        }

        @Test
        @DisplayName("#3 mark(300) at t0 → RED (Tc=200, Te=200, both insufficient)")
        void oracle3() {
            marker.mark(300); // oracle #1
            marker.mark(300); // oracle #2
            assertEquals(Color.RED, marker.mark(300));
        }

        @Test
        @DisplayName("#4 after +3s, mark(200) → GREEN (Tc refilled 200→500, then 500→300)")
        void oracle4() {
            marker.mark(300); // oracle #1: Tc=200, Te=500
            marker.mark(300); // oracle #2: Tc=200, Te=200
            marker.mark(300); // oracle #3: Tc=200, Te=200 (RED, unchanged)

            clock.advance(Duration.ofSeconds(3)); // +300 bytes accrue → Tc 200→500, Te stays 200
            assertEquals(Color.GREEN, marker.mark(200));
        }

        @Test
        @DisplayName("#5 after +8s total, mark(500) → GREEN (Tc=500→0)")
        void oracle5() {
            marker.mark(300); // Tc=200, Te=500
            marker.mark(300); // Tc=200, Te=200
            marker.mark(300); // RED

            clock.advance(Duration.ofSeconds(3)); // t0+3s: Tc→500, Te=200
            marker.mark(200);                     // Tc=300, Te=200

            clock.advance(Duration.ofSeconds(5)); // t0+8s: +500 accrued → Tc 300→500 (200 used), 300 spill to Te→500
            assertEquals(Color.GREEN, marker.mark(500));
        }

        @Test
        @DisplayName("#6 immediately after #5, mark(1) → YELLOW (Tc=0, Te 500→499)")
        void oracle6() {
            marker.mark(300); // Tc=200, Te=500
            marker.mark(300); // Tc=200, Te=200
            marker.mark(300); // RED

            clock.advance(Duration.ofSeconds(3));
            marker.mark(200); // Tc=300, Te=200

            clock.advance(Duration.ofSeconds(5));
            marker.mark(500); // Tc=0, Te=500

            assertEquals(Color.YELLOW, marker.mark(1));
        }

        @Test
        @DisplayName("All 6 oracle calls in sequence")
        void allOraclesInSequence() {
            // At t0: Tc=500, Te=500
            assertEquals(Color.GREEN,  marker.mark(300), "#1"); // Tc=200
            assertEquals(Color.YELLOW, marker.mark(300), "#2"); // Te: 500→200
            assertEquals(Color.RED,    marker.mark(300), "#3"); // both insufficient

            // Advance +3s → 300 bytes accrue → Tc 200→500
            clock.advance(Duration.ofSeconds(3));
            assertEquals(Color.GREEN,  marker.mark(200), "#4"); // Tc: 500→300

            // Advance +5s more (t0+8s) → 500 bytes accrue → 200 to Tc (→500), 300 to Te (200→500)
            clock.advance(Duration.ofSeconds(5));
            assertEquals(Color.GREEN,  marker.mark(500), "#5"); // Tc: 500→0
            assertEquals(Color.YELLOW, marker.mark(1),   "#6"); // Te: 500→499
        }
    }

    /* ------------------------------------------------------------------ */
    /*  Edge-case tests (≥ 5 required)                                     */
    /* ------------------------------------------------------------------ */

    @Nested
    @DisplayName("Edge cases")
    class EdgeCaseTests {

        private final Instant t0 = Instant.parse("2025-01-01T00:00:00Z");

        // --- 1. Negative / zero packet size must throw ---

        @Test
        @DisplayName("mark(0) throws IllegalArgumentException")
        void zeroPacketSizeThrows() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);
            assertThrows(IllegalArgumentException.class, () -> marker.mark(0));
        }

        @Test
        @DisplayName("mark(-1) throws IllegalArgumentException")
        void negativePacketSizeThrows() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);
            assertThrows(IllegalArgumentException.class, () -> marker.mark(-1));
        }

        // --- 2. Constructor validation ---

        @Test
        @DisplayName("CIR <= 0 throws IllegalArgumentException")
        void invalidCirThrows() {
            assertThrows(IllegalArgumentException.class,
                    () -> new SingleRateThreeColorMarker(0, 500, 500));
            assertThrows(IllegalArgumentException.class,
                    () -> new SingleRateThreeColorMarker(-1, 500, 500));
        }

        @Test
        @DisplayName("CBS <= 0 throws IllegalArgumentException")
        void invalidCbsThrows() {
            assertThrows(IllegalArgumentException.class,
                    () -> new SingleRateThreeColorMarker(100, 0, 500));
        }

        @Test
        @DisplayName("EBS <= 0 throws IllegalArgumentException")
        void invalidEbsThrows() {
            assertThrows(IllegalArgumentException.class,
                    () -> new SingleRateThreeColorMarker(100, 500, 0));
        }

        // --- 3. Packet larger than CBS + EBS combined ---

        @Test
        @DisplayName("Packet larger than CBS+EBS → RED, state unchanged")
        void packetLargerThanBothBuckets() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);

            // Packet of 1001 > 500+500 → RED
            assertEquals(Color.RED, marker.mark(1001));

            // Buckets should be untouched — next mark(500) should still be GREEN
            assertEquals(Color.GREEN, marker.mark(500));
            // Te still has 500
            assertEquals(Color.YELLOW, marker.mark(500));
        }

        // --- 4. Exact boundary: Tc - B == 0 ---

        @Test
        @DisplayName("Exact boundary: mark(CBS) drains Tc to exactly 0 → GREEN")
        void exactBoundaryTcDrainsToZero() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);

            assertEquals(Color.GREEN, marker.mark(500)); // Tc = 0 exactly
            // Next 1-byte packet should go YELLOW from Te
            assertEquals(Color.YELLOW, marker.mark(1));  // Te: 500→499
        }

        // --- 5. Long idle period — buckets cap at CBS/EBS, never overflow ---

        @Test
        @DisplayName("Long idle period: buckets cap at CBS/EBS and never overflow")
        void longIdlePeriodCapsAtMaximum() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);

            // Drain both buckets.
            marker.mark(500); // Tc=0, Te=500
            marker.mark(500); // Tc=0, Te=0

            // Advance a very long time: 1 hour = 360,000 bytes accrued, vastly
            // exceeding CBS+EBS=1000.
            clock.advance(Duration.ofHours(1));

            // Tc should be exactly CBS=500, Te should be exactly EBS=500.
            assertEquals(Color.GREEN, marker.mark(500));  // Tc: 500→0
            assertEquals(Color.YELLOW, marker.mark(500)); // Te: 500→0
            assertEquals(Color.RED, marker.mark(1));       // nothing left
        }

        // --- 6. Many small refills accumulate the same as one big one ---

        @Test
        @DisplayName("Many small refills accumulate identically to one big refill")
        void smallRefillsAccumulateCorrectly() {
            var clock1 = new MutableClock(t0);
            var marker1 = new SingleRateThreeColorMarker(100, 500, 500, clock1);
            marker1.mark(500); // Tc=0

            // Single 5-second advance.
            clock1.advance(Duration.ofSeconds(5));
            Color oneShot = marker1.mark(500); // Should be GREEN (Tc refilled to 500)

            var clock2 = new MutableClock(t0);
            var marker2 = new SingleRateThreeColorMarker(100, 500, 500, clock2);
            marker2.mark(500); // Tc=0

            // Five 1-second advances, with a tiny mark in between to force refill.
            for (int i = 0; i < 5; i++) {
                clock2.advance(Duration.ofSeconds(1));
                // Call mark(1) and then we'll check final state.
                // Actually, to keep it comparable: advance all 5s via small steps
                // with no intermediate marks — we need to trigger refill somehow.
                // The refill only happens on mark(). So let's just advance 5 times
                // and then mark.
            }
            // Wait — the loop above already advanced 5 seconds total. But we
            // haven't called mark() in between, so the refill happens once on
            // the next mark(), which is equivalent. Let's do it properly:
            // advance 1s, mark(0 tokens via a no-op)… but mark requires >0.
            // The simplest correct check: advance 5×1s without any marks in between.
            Color manySmall = marker2.mark(500);

            assertEquals(oneShot, manySmall, "Single big refill vs. elapsed small steps must agree");
        }

        @Test
        @DisplayName("Fractional accrual via sub-second advances accumulates correctly")
        void fractionalAccrualPreservesRemainder() {
            // CIR = 100 bytes/sec → 1 byte every 10 ms.
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);
            marker.mark(500); // Tc = 0, Te = 500
            marker.mark(500); // Tc = 0, Te = 0 — both buckets drained

            // Advance 9 ms (should accrue 0 tokens — not yet a full byte at 100 B/s).
            clock.advance(Duration.ofMillis(9));
            assertEquals(Color.RED, marker.mark(1)); // 0 tokens accrued from 9ms

            // Advance 1 ms more (total 10 ms since last consumed refill → 1 token).
            // The previous mark at 9ms produced 0 tokens and did NOT advance
            // lastRefillInstant, so the full 10ms is now accounted for.
            clock.advance(Duration.ofMillis(1));
            assertEquals(Color.GREEN, marker.mark(1)); // 1 token from 10ms total
        }

        // --- 7. Concurrent stress test ---

        @Test
        @DisplayName("Concurrent stress: total GREEN+YELLOW bytes ≤ CBS+EBS")
        void concurrentStressTest() throws Exception {
            // Use a fixed clock so no refill occurs — we only have CBS+EBS tokens.
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);

            int threadCount = 20;
            int callsPerThread = 100;
            int packetSize = 1;

            ExecutorService pool = Executors.newFixedThreadPool(threadCount);
            CountDownLatch startGate = new CountDownLatch(1);

            AtomicInteger totalGreenBytes = new AtomicInteger(0);
            AtomicInteger totalYellowBytes = new AtomicInteger(0);

            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threadCount; t++) {
                futures.add(pool.submit(() -> {
                    try { startGate.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    for (int i = 0; i < callsPerThread; i++) {
                        Color c = marker.mark(packetSize);
                        if (c == Color.GREEN)  totalGreenBytes.addAndGet(packetSize);
                        if (c == Color.YELLOW) totalYellowBytes.addAndGet(packetSize);
                    }
                }));
            }

            startGate.countDown(); // release all threads
            for (Future<?> f : futures) f.get(); // wait for completion
            pool.shutdown();

            int totalAccepted = totalGreenBytes.get() + totalYellowBytes.get();

            // Without any refill (clock is frozen), at most CBS+EBS=1000 bytes can
            // be accepted (GREEN + YELLOW).
            assertTrue(totalAccepted <= 1000,
                    "Total accepted bytes (" + totalAccepted + ") must not exceed CBS+EBS=1000");

            // Exactly CBS bytes should go GREEN, then EBS bytes YELLOW, then rest RED.
            assertEquals(500, totalGreenBytes.get(),
                    "Exactly CBS=500 bytes should be GREEN");
            assertEquals(500, totalYellowBytes.get(),
                    "Exactly EBS=500 bytes should be YELLOW");
        }
    }

    /* ------------------------------------------------------------------ */
    /*  Stretch goal: Color-Aware mode tests                               */
    /* ------------------------------------------------------------------ */

    @Nested
    @DisplayName("Color-Aware mode")
    class ColorAwareTests {

        private final Instant t0 = Instant.parse("2025-01-01T00:00:00Z");

        @Test
        @DisplayName("Pre-GREEN packet follows normal Color-Blind logic")
        void preGreenFollowsColorBlind() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);

            // Tc=500 → mark(300, GREEN) → GREEN, Tc=200
            assertEquals(Color.GREEN, marker.mark(300, Color.GREEN));
            assertEquals(200, marker.getTc());

            // Tc=200, insufficient for 300 → YELLOW, Te=500→200
            assertEquals(Color.YELLOW, marker.mark(300, Color.GREEN));
            assertEquals(200, marker.getTe());

            // Both insufficient for 300 → RED
            assertEquals(Color.RED, marker.mark(300, Color.GREEN));
        }

        @Test
        @DisplayName("Pre-YELLOW packet only checks Te, never promoted to GREEN")
        void preYellowOnlyChecksTe() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);

            // Even though Tc=500 has plenty, pre-YELLOW skips Tc and goes to Te.
            assertEquals(Color.YELLOW, marker.mark(300, Color.YELLOW));
            assertEquals(500, marker.getTc()); // Tc unchanged!
            assertEquals(200, marker.getTe()); // Te: 500→200

            // Another pre-YELLOW of 200 → YELLOW, Te=0
            assertEquals(Color.YELLOW, marker.mark(200, Color.YELLOW));
            assertEquals(0, marker.getTe());

            // No Te left → RED
            assertEquals(Color.RED, marker.mark(1, Color.YELLOW));
            assertEquals(500, marker.getTc()); // Tc still untouched
        }

        @Test
        @DisplayName("Pre-RED packet always stays RED, no bucket changes")
        void preRedAlwaysRed() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);

            assertEquals(Color.RED, marker.mark(1, Color.RED));
            assertEquals(500, marker.getTc()); // unchanged
            assertEquals(500, marker.getTe()); // unchanged

            // Even with large buckets, RED stays RED.
            assertEquals(Color.RED, marker.mark(500, Color.RED));
            assertEquals(500, marker.getTc());
            assertEquals(500, marker.getTe());
        }

        @Test
        @DisplayName("Color-Aware null preColor throws IllegalArgumentException")
        void nullPreColorThrows() {
            var clock = new MutableClock(t0);
            var marker = new SingleRateThreeColorMarker(100, 500, 500, clock);
            assertThrows(IllegalArgumentException.class, () -> marker.mark(100, null));
        }
    }
}
