package com.ratelimiter.srtcm;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

/**
 * Small demo that drives the srTCM marker with a made-up traffic pattern
 * and prints each packet's marked color. Handy for quick, manual checks.
 *
 * Traffic pattern used:
 *  - Steady: 10 packets at CIR (100 B/s, 100 B each, 1 s apart)
 *  - Burst:  8 packets of 200 B back-to-back
 *  - Idle:   15 s silence, then 5 packets at 100 B
 */
public class Main {

    /** ANSI escape codes for colored terminal output. */
    private static final String ANSI_GREEN  = "\u001B[32m";
    private static final String ANSI_YELLOW = "\u001B[33m";
    private static final String ANSI_RED    = "\u001B[31m";
    private static final String ANSI_RESET  = "\u001B[0m";
    private static final String ANSI_BOLD   = "\u001B[1m";
    private static final String ANSI_DIM    = "\u001B[2m";

    public static void main(String[] args) {

        // Use a mutable clock for deterministic, instant simulation.
        Instant t0 = Instant.parse("2025-01-01T00:00:00Z");
        SimClock clock = new SimClock(t0);

        long CIR = 100;   // bytes/sec
        long CBS = 500;    // bytes
        long EBS = 500;    // bytes

        SingleRateThreeColorMarker marker =
                new SingleRateThreeColorMarker(CIR, CBS, EBS, clock);

        System.out.println(ANSI_BOLD + "╔══════════════════════════════════════════════════════════════════╗");
        System.out.println("║        RFC 2697 srTCM — Synthetic Traffic Demo                  ║");
        System.out.println("╚══════════════════════════════════════════════════════════════════╝" + ANSI_RESET);
        System.out.printf("%n  CIR = %d B/s   CBS = %d B   EBS = %d B%n%n", CIR, CBS, EBS);
        System.out.println(ANSI_DIM + "  Time(s)  Pkt#  Size(B)  Color     Tc      Te" + ANSI_RESET);
        System.out.println("  ───────  ────  ───────  ──────  ──────  ──────");

        int pkt = 0;

        // ── Phase 1: Steady rate at CIR ──
        header("Phase 1: Steady rate (100 B every 1 s — matches CIR)");
        for (int i = 0; i < 10; i++) {
            if (i > 0) clock.advance(Duration.ofSeconds(1));
            Color c = marker.mark(100);
            pkt++;
            printRow(clock, t0, pkt, 100, c, marker);
        }

        // ── Phase 2: Instant burst ──
        header("Phase 2: Burst (8 × 200 B with no time gap)");
        for (int i = 0; i < 8; i++) {
            Color c = marker.mark(200);
            pkt++;
            printRow(clock, t0, pkt, 200, c, marker);
        }

        // ── Phase 3: Idle gap then resume ──
        header("Phase 3: Idle 15 s, then 5 × 100 B");
        clock.advance(Duration.ofSeconds(15));
        for (int i = 0; i < 5; i++) {
            Color c = marker.mark(100);
            pkt++;
            printRow(clock, t0, pkt, 100, c, marker);
        }

        System.out.println();
        System.out.println(ANSI_BOLD + "  Done — " + pkt + " packets processed." + ANSI_RESET);
    }

    /* ── Helpers ── */

    private static void header(String title) {
        System.out.println();
        System.out.println("  " + ANSI_BOLD + "▸ " + title + ANSI_RESET);
    }

    private static void printRow(SimClock clock, Instant t0, int pkt, int size,
                                 Color color, SingleRateThreeColorMarker marker) {
        double elapsed = Duration.between(t0, clock.instant()).toMillis() / 1000.0;
        String colorStr = switch (color) {
            case GREEN  -> ANSI_GREEN  + "GREEN " + ANSI_RESET;
            case YELLOW -> ANSI_YELLOW + "YELLOW" + ANSI_RESET;
            case RED    -> ANSI_RED    + "RED   " + ANSI_RESET;
        };
        System.out.printf("  %7.1f  %4d  %7d  %s  %6d  %6d%n",
                elapsed, pkt, size, colorStr, marker.getTc(), marker.getTe());
    }

    /** Minimal mutable clock for the demo. */
    private static final class SimClock extends Clock {
        private Instant current;
        SimClock(Instant start) { this.current = start; }
        void advance(Duration d) { current = current.plus(d); }
        @Override public ZoneId getZone()          { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId z)  { return this; }
        @Override public Instant instant()         { return current; }
    }
}
