package com.tokenhub.billing;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static com.tokenhub.billing.StopAllocation.*;
import static org.junit.jupiter.api.Assertions.*;

/** Offline evaluation. The only data available to split() are the samples and the aggregate gap. */
class StopAllocationReplayTest {
    private record Window(List<Sample> samples, long total, Map<String, Integer> truth) {}

    private static JsonNode read(String directory, String name) throws IOException {
        return new JsonMapper().readTree(Path.of("docs", "bench", directory, name + ".json").toFile());
    }

    /** Pool two distinct single-call minutes in each run, hiding the individual billed totals. */
    private static Window replay(boolean v15, boolean shared) throws IOException {
        String dir = v15 ? "settlement-v15" : "stop-v14";
        JsonNode trace = read(dir, "flashx");
        JsonNode bill = read(dir, "bill").get("minutes");
        var samples = new ArrayList<Sample>();
        var truth = new HashMap<String, Integer>();
        for (int i = 0; i < 2; i++) {
            String id = i == 0 ? "A" : "B";
            String label = shared ? "D" : id;
            JsonNode row = v15 ? trace.get("stops").get(shared ? i : i + 2) : trace.get("minutes").get(id);
            if (v15) assertEquals(label, row.get("label").asString());
            int input = row.get(v15 ? "expected_in" : "billed_input").asInt();
            int output = row.get(v15 ? "expected_out" : "billed_output").asInt();
            samples.add(new Sample(id, input, output, trace.get("max_tokens").get(label).asInt(), 0));
            JsonNode minute = bill.get(label);
            assertTrue(minute.get("settled").asBoolean());
            assertEquals(shared ? 2 : 1, minute.get("calls").asInt());
            if (!shared) truth.put(id, minute.get("tokens").asInt());
        }
        long sum = shared ? bill.get("D").get("tokens").asLong() : truth.values().stream().mapToLong(i -> i).sum();
        return new Window(samples, sum, truth);
    }

    /** Synthetic sensitivity test. The weight signal is either noisy or independent of the missing tail. */
    private static List<Window> synthetic(int width, boolean correlated) {
        var rng = new Random(20261228 + width);
        var windows = new ArrayList<Window>();
        for (int minute = 0; minute < 100; minute++) {
            var samples = new ArrayList<Sample>();
            var truth = new HashMap<String, Integer>();
            long total = 0;
            for (int i = 0; i < width; i++) {
                String id = "r" + i;
                int input = rng.nextInt(1, 201);
                int limit = rng.nextBoolean() ? 24 : 128;
                int seen = rng.nextInt(1, limit + 1);
                int tail = rng.nextInt(1, 25);
                int noisy = Math.max(1, tail + rng.nextInt(-4, 5));
                int independent = rng.nextInt(1, 25);
                int actual = input + Math.min(limit, seen + tail);
                total += actual;
                samples.add(new Sample(id, input, seen, limit, correlated ? noisy : independent));
                truth.put(id, actual);
            }
            windows.add(new Window(samples, total, truth));
        }
        return windows;
    }

    private record Metrics(long gap, long overLimit, long abs, long over, long maxOver, long known) {}

    private static Metrics evaluate(List<Window> windows, Method method) {
        long gap = 0, overLimit = 0, abs = 0, over = 0, maxOver = 0, known = 0;
        for (Window w : windows) {
            long baseline = w.samples.stream().mapToLong(s -> (long)s.input() + s.output()).sum();
            var r = split(w.samples, w.total - baseline, method);
            long assigned = 0;
            for (Sample s : w.samples) {
                long output = s.output() + r.extra().get(s.id());
                long estimated = s.input() + output;
                assigned += estimated;
                if (output > s.maxOutput()) overLimit++;
                if (!w.truth.containsKey(s.id())) continue;
                long error = estimated - w.truth.get(s.id());
                known++;
                abs += Math.abs(error);
                if (error > 0) over++;
                maxOver = Math.max(maxOver, error);
            }
            assertEquals(w.total, assigned + r.unallocated());
            gap += Math.abs(r.unallocated());
        }
        return new Metrics(gap, overLimit, abs, over, maxOver, known);
    }

    private static void report(String scenario, List<Window> windows) {
        for (Method m : Method.values()) {
            Metrics x = evaluate(windows, m);
            if (m == Method.CAPPED || m == Method.WEIGHTED) assertEquals(0, x.overLimit);
            String detail = x.known == 0 ? "— | — | —" : String.format(Locale.ROOT, "%.2f | %.2f%% | %d",
                    (double)x.abs / x.known, 100.0 * x.over / x.known, x.maxOver);
            System.out.printf("| %s | %s | %d | %d | %s |%n", scenario, m, x.gap, x.overLimit, detail);
        }
    }

    @Test
    void compareHiddenSingleCallInvoicesAndUnlabelledSharedMinute() throws IOException {
        var hidden = List.of(replay(false, false), replay(true, false));
        var shared = List.of(replay(true, true));
        assertEquals(new Metrics(0, 2, 208, 2, 52, 4), evaluate(hidden, Method.EQUAL));
        assertEquals(new Metrics(24, 0, 24, 0, 0, 4), evaluate(hidden, Method.CAPPED));
        assertEquals(new Metrics(12, 0, 0, 0, 0, 0), evaluate(shared, Method.CAPPED));
        report("V14+V15", hidden);
        report("V15-D", shared);
    }

    @Test
    void syntheticWidthsAndWeightQuality() {
        for (int width : List.of(2, 8, 32)) {
            report("noisy-" + width, synthetic(width, true));
            report("independent-" + width, synthetic(width, false));
        }
    }
}
