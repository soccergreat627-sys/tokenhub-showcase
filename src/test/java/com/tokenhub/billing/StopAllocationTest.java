package com.tokenhub.billing;

import org.junit.jupiter.api.Test;

import java.util.*;

import static com.tokenhub.billing.StopAllocation.*;
import static com.tokenhub.billing.StopAllocation.Method.*;
import static org.junit.jupiter.api.Assertions.*;

class StopAllocationTest {
    private static final List<Sample> EXAMPLE = List.of(
            new Sample("A", 100, 90, 100, 2),
            new Sample("B", 100, 200, 500, 3),
            new Sample("C", 100, 260, 500, 4));

    @Test
    void comparesTheFourStrategiesWithoutChangingLocalUsage() {
        assertEquals(new Result(Map.of("A", 0, "B", 0, "C", 0), 90), split(EXAMPLE, 90, LOCAL));
        assertEquals(new Result(Map.of("A", 30, "B", 30, "C", 30), 0), split(EXAMPLE, 90, EQUAL));
        assertEquals(new Result(Map.of("A", 10, "B", 40, "C", 40), 0), split(EXAMPLE, 90, CAPPED));
        assertEquals(new Result(Map.of("A", 10, "B", 34, "C", 46), 0), split(EXAMPLE, 90, WEIGHTED));
        assertThrows(UnsupportedOperationException.class, () -> split(EXAMPLE, 90, CAPPED).extra().clear());
    }

    @Test
    void carriesAllRemaindersIncludingNegativeAndWhenCapacityIsExhausted() {
        for (Method method : Method.values()) {
            assertEquals(new Result(Map.of(), 12), split(List.of(), 12, method));
            for (long residual : new long[]{Long.MIN_VALUE, -1, 0})
                assertEquals(new Result(Map.of("A", 0, "B", 0, "C", 0), residual),
                        split(EXAMPLE, residual, method));
        }
        assertEquals(new Result(Map.of("A", 10, "B", 300, "C", 240), Long.MAX_VALUE - 550),
                split(EXAMPLE, Long.MAX_VALUE, WEIGHTED));
    }

    @Test
    void extremeWeightsAndIdTieBreaksAreExact() {
        var huge = List.of(
                new Sample("Z", 0, 0, Integer.MAX_VALUE, Long.MAX_VALUE),
                new Sample("A", 0, 0, Integer.MAX_VALUE, Long.MAX_VALUE - 1));
        assertEquals(Map.of("Z", 1, "A", 0), split(huge, 1, WEIGHTED).extra());
        assertEquals(Map.of("Z", 0, "A", 1), split(huge, 1, CAPPED).extra());
        var full = split(huge, Long.MAX_VALUE, WEIGHTED);
        assertEquals(Long.MAX_VALUE - 2L * Integer.MAX_VALUE, full.unallocated());
    }

    @Test
    void missingTelemetryFallsBackToCappedAndBadRowsAreRejected() {
        var missing = List.of(EXAMPLE.get(0), EXAMPLE.get(1), new Sample("C", 0, 0, 500, 0));
        assertEquals(split(missing, 90, CAPPED), split(missing, 90, WEIGHTED));
        assertThrows(IllegalArgumentException.class, () -> new Sample("A", 0, 4, 3, 1));
        assertThrows(IllegalArgumentException.class, () -> new Sample("A", 0, 3, 3, -1));
        assertThrows(IllegalArgumentException.class, () -> new Sample(" ", 0, 3, 3, 0));
        assertThrows(IllegalArgumentException.class, () -> split(List.of(EXAMPLE.get(0), EXAMPLE.get(0)), 1, CAPPED));
    }

    @Test
    void shuffledWindowsConserveEveryTokenAndRespectEachHardLimit() {
        var rng = new Random(89217);
        for (int round = 0; round < 500; round++) {
            var rows = new ArrayList<Sample>();
            int count = rng.nextInt(1, 65);
            long capacity = 0;
            for (int i = 0; i < count; i++) {
                int limit = rng.nextInt(1, 4097);
                int output = rng.nextInt(limit + 1);
                rows.add(new Sample("r" + i, 30, output, limit, rng.nextLong(1, Long.MAX_VALUE)));
                capacity += limit - output;
            }
            long gap = rng.nextLong(-1000, 2 * capacity + 1);
            for (Method method : List.of(CAPPED, WEIGHTED)) {
                var result = split(rows, gap, method);
                Collections.shuffle(rows, rng);
                assertEquals(result, split(rows, gap, method));
                assertEquals(gap, result.unallocated() + result.extra().values().stream().mapToLong(i -> i).sum());
                assertEquals(gap - Math.max(0, Math.min(capacity, gap)), result.unallocated());
                for (var row : rows) {
                    int extra = result.extra().get(row.id());
                    assertTrue(extra >= 0 && extra + row.output() <= row.maxOutput());
                }
            }
        }
    }
}
