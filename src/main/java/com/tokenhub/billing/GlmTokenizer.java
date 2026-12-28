package com.tokenhub.billing;

import tools.jackson.databind.JsonNode;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Local estimate for text-only GLM streams, using Zhipu's public GLM-4-32B-0414
 * ByteLevel BPE. FlashX may use different tokens or framing. Never infer cache
 * hits, hidden output or supplier charges here. See tokenizers/glm-4-0414/NOTICE.
 */
public final class GlmTokenizer {
    public static final int MAX_CHARS = 262_144;
    private static final int MAX_MESSAGES = 4096;
    private static final int BLOCK_BYTES = 8192;
    private static final int VOCAB_SIZE = 151_329;
    private static final int MAX_WORD_BYTES = 512;
    private static final Pattern PIECE = Pattern.compile(
            "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}{1,3}"
            + "| ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+",
            Pattern.UNICODE_CHARACTER_CLASS);

    private GlmTokenizer() {}

    public record Estimate(int input, int output) {}

    public static boolean supports(JsonNode messages, int outputChars) {
        if (outputChars < 0 || outputChars > MAX_CHARS || messages == null || !messages.isArray()
                || messages.isEmpty() || messages.size() > MAX_MESSAGES) return false;
        int remaining = MAX_CHARS;
        for (var message : messages) {
            var content = message.path("content");
            if (!content.isString() || content.asString().length() > remaining) return false;
            remaining -= content.asString().length();
        }
        return true;
    }

    /** Call once on joined received text. SSE packet boundaries are not BPE boundaries. */
    public static Estimate estimate(JsonNode messages, String text) {
        if (text == null || !supports(messages, text.length()))
            throw new IllegalArgumentException("unsupported GLM text estimate");
        // [gMASK] <sop>, then a role marker and newline + text per message.
        // FlashX probes fit a final <|assistant|> without a newline (see NOTICE).
        // Treat marker-like text inside user messages as ordinary text.
        int input = 3;
        for (var message : messages) input += 1 + count("\n" + message.get("content").asString());
        return new Estimate(input, count(text));
    }

    private static int count(String text) {
        int total = 0;
        var parts = PIECE.matcher(text);
        while (parts.find()) {
            // Use Latin-1 as a one-to-one key for arbitrary UTF-8 byte slices.
            byte[] bytes = parts.group().getBytes(UTF_8);
            // Bound live merge state even for a continuous, very long sequence of letters.
            for (int pos = 0; pos < bytes.length; ) {
                int end = Math.min(bytes.length, pos + BLOCK_BYTES);
                while (end < bytes.length && (bytes[end] & 0xc0) == 0x80) end--; // whole UTF-8 code points
                total += bpe(new String(bytes, pos, end - pos, ISO_8859_1));
                pos = end;
            }
        }
        return total;
    }

    private record Merge(int left, int right, int end, int rank) {}
    private static final Comparator<Merge> ORDER = Comparator.comparingInt(Merge::rank).thenComparingInt(Merge::left);

    /** Lowest-ranked adjacent byte pair first. Only a merged token's two neighbours change. */
    private static int bpe(String word) {
        int n = word.length();
        if (n == 1 || n <= MAX_WORD_BYTES && Vocab.RANKS.containsKey(word)) return 1;
        int[] prev = new int[n + 1], next = new int[n + 1];
        var heap = new PriorityQueue<>(ORDER);
        for (int i = 0; i <= n; i++) {
            prev[i] = i - 1;
            next[i] = i + 1;
        }
        for (int i = 0; i < n - 1; i++) offer(heap, word, next, i);
        int count = n;
        while (!heap.isEmpty()) {
            var pair = heap.remove();
            int left = pair.left(), right = pair.right(), end = pair.end();
            if (next[left] != right || next[right] != end) continue; // stale on either side
            next[left] = end;
            next[right] = -1;
            prev[end] = left;
            count--;
            if (prev[left] >= 0) offer(heap, word, next, prev[left]);
            if (end < n) offer(heap, word, next, left);
        }
        return count;
    }

    private static void offer(PriorityQueue<Merge> heap, String word, int[] next, int left) {
        int right = next[left], end = next[right];
        if (end - left > MAX_WORD_BYTES) return;
        Integer rank = Vocab.RANKS.get(word.substring(left, end));
        if (rank != null) heap.add(new Merge(left, right, end, rank));
    }

    // Lazy, JVM-wide initialization. No request text cache and no remote vocabulary fetch.
    private static final class Vocab {
        static final Map<String, Integer> RANKS = load();

        private static Map<String, Integer> load() {
            var raw = GlmTokenizer.class.getResourceAsStream("/tokenizers/glm-4-0414/vocab.bin.gz");
            if (raw == null) throw new IllegalStateException("missing GLM BPE vocabulary");
            Map<String, Integer> ranks = HashMap.newHashMap(VOCAB_SIZE);
            try (raw; var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw)))) {
                byte[] buf = new byte[MAX_WORD_BYTES];
                for (int rank = 0; rank < VOCAB_SIZE; rank++) {
                    int length = in.readUnsignedShort();
                    if (length < 1 || length > buf.length) throw new IOException("invalid GLM BPE word size");
                    in.readFully(buf, 0, length);
                    ranks.put(new String(buf, 0, length, ISO_8859_1), rank);
                }
                if (in.read() != -1 || ranks.size() != VOCAB_SIZE) throw new IOException("invalid GLM vocabulary");
                return ranks;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
