package com.tokenhub.billing;

import java.math.BigInteger;
import java.util.*;

/**
 * Simulated cost attribution only. A supplier aggregate does not establish individual usage.
 * A signed remainder is deliberately retained, even when the local total exceeds the invoice.
 */
public final class StopAllocation {
    private StopAllocation() {}

    public enum Method { LOCAL, EQUAL, CAPPED, WEIGHTED }

    /** A zero weight is missing telemetry, not a request that deserves zero share. */
    public record Sample(String id, int input, int output, int maxOutput, long weight) {
        public Sample {
            if (id == null || id.isBlank() || input < 0 || output < 0 || maxOutput < output || weight < 0)
                throw new IllegalArgumentException("Invalid stop sample");
        }
    }

    public record Result(Map<String, Integer> extra, long unallocated) {}

    private record Slot(String id, int cap, BigInteger weight) {}
    private record Fraction(String id, BigInteger remainder) {}

    /**
     * residual = supplier tokens - known usage - sum of local input and output.
     * Sort by cap/weight, exhaust capped rows, then apportion the rest by largest
     * fractional remainder. Exact arithmetic and ID tie breaks make retries order independent.
     * O(n log n), independent of the number of tokens to distribute.
     */
    public static Result split(List<Sample> samples, long residual, Method method) {
        Objects.requireNonNull(method);
        boolean weighted = method == Method.WEIGHTED && samples.stream().allMatch(s -> s.weight > 0);
        var result = new TreeMap<String, Integer>();
        var slots = new ArrayList<Slot>();
        var totalWeight = BigInteger.ZERO;
        for (Sample s : samples) {
            if (result.put(s.id, 0) != null) throw new IllegalArgumentException("Duplicate stop ID");
            // EQUAL is a deliberately uncapped experimental control, bounded only by integer storage.
            int cap = (method == Method.EQUAL ? Integer.MAX_VALUE : s.maxOutput) - s.output;
            if (cap > 0 && residual > 0 && method != Method.LOCAL) {
                BigInteger weight = weighted ? BigInteger.valueOf(s.weight) : BigInteger.ONE;
                slots.add(new Slot(s.id, cap, weight));
                totalWeight = totalWeight.add(weight);
            }
        }
        slots.sort((a, b) -> BigInteger.valueOf(a.cap).multiply(b.weight)
                .compareTo(BigInteger.valueOf(b.cap).multiply(a.weight)));
        int first = 0;
        long left = residual;
        for (Slot slot : slots) {
            if (BigInteger.valueOf(left).multiply(slot.weight)
                    .compareTo(totalWeight.multiply(BigInteger.valueOf(slot.cap))) < 0) break;
            result.put(slot.id, slot.cap);
            left -= slot.cap;
            totalWeight = totalWeight.subtract(slot.weight);
            first++;
        }

        if (first < slots.size()) {
            var pool = BigInteger.valueOf(left);
            var fractions = new ArrayList<Fraction>();
            for (Slot slot : slots.subList(first, slots.size())) {
                BigInteger[] qr = pool.multiply(slot.weight).divideAndRemainder(totalWeight);
                int units = qr[0].intValueExact();
                result.put(slot.id, units);
                left -= units;
                fractions.add(new Fraction(slot.id, qr[1]));
            }
            fractions.sort(Comparator.comparing(Fraction::remainder).reversed().thenComparing(Fraction::id));
            for (int i = 0; i < left; i++) result.merge(fractions.get(i).id, 1, Math::addExact);
            left = 0;
        }
        return new Result(Collections.unmodifiableMap(result), left);
    }
}
