package com.hatopigeon.cubictimer.stats;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class AverageOf5Test {
    private static long average(long... times) {
        return AverageCalculator.averageOf5(times, false);
    }

    @Test
    public void ignoresTheBestAndTheWorst() {
        assertEquals(12_000, average(1_000, 11_000, 12_000, 13_000, 90_000));
        assertEquals(12_000, average(90_000, 13_000, 1_000, 11_000, 12_000));
    }

    @Test
    public void oneDnfIsTheWorstAndTwoAreADnf() {
        assertEquals(12_000, average(11_000, -1, 12_000, 13_000, 10_000));
        assertEquals(-1, average(11_000, -1, 12_000, 13_000, -1));
    }
}
