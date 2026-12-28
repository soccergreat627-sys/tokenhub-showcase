package com.tokenhub.billing;

import tools.jackson.databind.JsonNode;

/**
 * 上游没报用量的时候，我们自己数。docs/api/08 第 3.5 节：这几个数是 12/22 拿 DeepSeek 的真实用量算出来的，
 * 换一家上游要用 scripts/token_check.py 重新量一遍。全程整数，单位是百分之一个 token。
 */
public final class TokenEstimator {

    private static final int WIDE = 70;                // 一个汉字，0.7 个 token
    private static final int OTHER = 22;               // 一个英文字母、数字或者符号，0.22 个
    private static final int PER_MESSAGE = 300;        // 每条消息两头还有标记，算 3 个
    private static final int LONG_PIECE = 400;         // 一段按字数算够 4 个 token 了，就不像只有 1 个

    private TokenEstimator() {
    }

    /** 输入：按字数估，不足一个算一个。 */
    public static int prompt(JsonNode messages) {
        int hundredths = 0;
        for (JsonNode message : messages) {
            hundredths += PER_MESSAGE + byLength(message.path("content").asString(""));
        }
        return Math.ceilDiv(hundredths, 100);
    }

    /** Only message text counts on early termination. The fixture counts joined UTF-8 bytes exactly;
     * other providers use a conservative text estimate, excluding role and template overhead. */
    public static int stoppedInput(JsonNode messages, boolean mockUtf8) {
        int bytes = 0;
        long hundredths = 0;
        for (JsonNode message : messages) {
            String text = message.path("content").asString("");
            bytes += text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            hundredths += byLength(text);
        }
        if (mockUtf8) return Math.ceilDiv(bytes + Math.max(0, messages.size() - 1), 4);
        if (bytes == 0) return 0;
        return (int) Math.min(Math.ceilDiv(bytes, 4), Math.max(1L, hundredths / 100));
    }

    /** 输出：上游一个 token 发一段，所以一段算 1 个；特别长的一段，按字数算。没有字的不算。 */
    public static int piece(String text) {
        if (text.isEmpty()) {
            return 0;
        }
        int hundredths = byLength(text.strip());                               // 两头的空白不算：写代码时一长串空格，上游也只算 1 个
        return hundredths < LONG_PIECE ? 1 : (hundredths + 50) / 100;          // 先加 50 再除，就是四舍五入
    }

    /** 估算计费取逐段计数和整段文本长度的较小值，减少碎片化导致的高估。只累加长度，不保留正文。 */
    public static final class Output {
        private long hundredths;

        public void add(String text) {
            hundredths += byLength(text.strip());
        }

        public int billable(int delivered) {
            return (int) Math.min(delivered, Math.max(1L, hundredths / 100));
        }
    }

    private static int byLength(String text) {
        int wide = (int) text.chars().filter(c -> c >= 0x2E80).count();       // 汉字、假名、韩文、全角标点都在这后面
        return wide * WIDE + (text.length() - wide) * OTHER;
    }
}
