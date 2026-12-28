package com.tokenhub.billing;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static com.tokenhub.billing.StopAllocation.Method.*;
import static com.tokenhub.billing.StopAllocation.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Same request as scripts/glm_live.py chat_body('stream'), used by both V14 and V15.
 * No stopped response text survived in the traces. Every output here is synthetic.
 */
class GlmAllocationReplayTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String PROMPT = "List the integers from 1 to 100 separated by spaces. No introduction.";
    private static final String NINETEEN = "1 2 3 4 5 6 7 8 9 10";

    private static JsonNode read(String folder, String file) throws IOException {
        return JSON.readTree(Path.of("docs", "bench", folder, file + ".json").toFile());
    }

    private static Sample sample(String id, String syntheticText, int cap) {
        var messages = JSON.createArrayNode();
        messages.addObject().put("role", "user").put("content", PROMPT);
        var tokens = GlmTokenizer.estimate(messages, syntheticText);
        assertEquals(21, tokens.input());
        return new Sample(id, tokens.input(), tokens.output(), cap, 0);
    }

    private static List<Integer> totals(int aggregate, Sample a, Sample b, Method method) {
        int localA = a.input() + a.output();
        int localB = b.input() + b.output();
        var allocation = split(List.of(a, b), aggregate - localA - localB, method);
        int first = localA + allocation.extra().get(a.id());
        int second = localB + allocation.extra().get(b.id());
        assertEquals(aggregate, first + second + allocation.unallocated());
        return List.of(first, second);
    }

    @Test
    void pooledSingleCallInvoicesSaturateBothCapsUnderCalibratedInputAssumption() throws IOException {
        for (String dir : List.of("stop-v14", "settlement-v15")) {
            var trace = read(dir, "flashx");
            var bill = read(dir, "bill").get("minutes");
            int control = trace.at("/minutes/C/control_usage/prompt_tokens").asInt();
            int capA = trace.at("/max_tokens/A").asInt();
            int capB = trace.at("/max_tokens/B").asInt();
            int trueA = bill.at("/A/tokens").asInt();
            int trueB = bill.at("/B/tokens").asInt();
            int pool = trueA + trueB;
            var a = sample("A", "1", capA);
            var b = sample("B", "1", capB);
            assertEquals(control, a.input());
            assertEquals(1, a.output());
            assertEquals(pool, 2 * control + capA + capB);
            assertEquals(List.of(22, 22), totals(pool, a, b, LOCAL));
            assertEquals(List.of(97, 97), totals(pool, a, b, EQUAL));
            assertEquals(List.of(trueA, trueB), totals(pool, a, b, CAPPED));
            assertEquals(List.of(trueA, trueB),
                    totals(pool, sample("A", NINETEEN, capA), sample("B", "1 2", capB), CAPPED));
        }
    }

    @Test
    void sharedMinuteHasOnlyAnAggregateAndNoIndividualLabels() throws IOException {
        var d = read("settlement-v15", "bill").at("/minutes/D");
        assertEquals(2, d.get("calls").asInt());
        int aggregate = d.get("tokens").asInt();
        int cap = read("settlement-v15", "flashx").at("/max_tokens/D").asInt();
        var a = sample("D1", "1", cap);
        var b = sample("D2", "1", cap);
        assertEquals(aggregate, a.input() + b.input() + 2 * cap);
        assertEquals(List.of(45, 45), totals(aggregate, a, b, CAPPED));
        assertEquals(List.of(45, 45), totals(aggregate, sample("D1", NINETEEN, cap), b, CAPPED));

        // For a hypothetical unsaturated invoice the same total admits different individual results.
        var longer = sample("D1", NINETEEN, cap);
        var shorter = sample("D2", "1 2", cap);
        assertEquals(19, longer.output());
        assertEquals(3, shorter.output());
        assertEquals(List.of(45, 45), totals(aggregate, longer, shorter, CAPPED));
        assertEquals(List.of(45, 45), totals(aggregate, a, b, EQUAL));
        assertEquals(List.of(39, 39), totals(78, a, b, EQUAL));
        assertEquals(List.of(39, 39), totals(78, a, b, CAPPED));
        assertEquals(List.of(45, 33), totals(78, longer, shorter, CAPPED));
    }
}
