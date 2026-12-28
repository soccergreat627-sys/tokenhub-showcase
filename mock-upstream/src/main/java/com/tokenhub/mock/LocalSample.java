package com.tokenhub.mock;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Each segment is one synthetic output token in both JSON and SSE. Never echo a prompt. */
final class LocalSample {
    static final String GLM = "glm-4-flashx-250414";
    static final String QWEN = "qwen-flash";
    static final String SPARK = "spark-x2.6";

    private LocalSample() {}

    static List<String> answer(String model, List<Map<String,Object>> messages) {
        String vendor = switch (model) {
            case GLM -> "智谱 AI";
            case QWEN -> "阿里云百炼";
            case SPARK -> "讯飞星火";
            default -> null;
        };
        if (vendor == null) return List.of(); // retain all original fault-injection fixtures
        String question = "";
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i);
            if ("user".equals(message.get("role"))) {
                question = String.valueOf(message.get("content")).toLowerCase(Locale.ROOT);
                break;
            }
        }
        return List.of(("本机模拟| · |" + vendor + "| 离线样例|\n\n|" + example(question)).split("\\|"));
    }

    private static String example(String question) {
        if (question.contains("二分") || question.contains("binary search")) {
            return "在|升序|数组中|查找|目标值|，|每次|排除|一半|范围|。|\n\n|"
                    + "```java\n|static |int |search(|int[] a, |int x) {\n|"
                    + "    int |lo = 0, |hi = a.length | - 1;\n|"
                    + "    while |(lo <= hi) {\n|"
                    + "        int |mid = lo |+ (hi - lo) |/ 2;\n|"
                    + "        if |(a[mid] == x) |return mid;\n|"
                    + "        if |(a[mid] < x) |lo = mid + 1;\n|"
                    + "        else |hi = mid - 1;\n|"
                    + "    }\n|    return -1;\n|}\n|```|\n\n|"
                    + "时间|复杂度| O(log n)|，|额外|空间|复杂度| O(1)|。";
        }
        if (question.contains("春") || question.contains("诗") || question.contains("poem")) {
            return "《|春信|》|\n\n|檐下|还挂着|昨夜的|雨，|\n|"
                    + "一只|麻雀|把它|碰落。|\n|石阶上|小小的|水洼里，|\n|"
                    + "整棵|桃树|晃了|晃。";
        }
        if (question.contains("sse") || question.contains("流式") || question.contains("事件流")) {
            return "SSE|（|Server-Sent |Events|）|让|服务器|通过|一条| HTTP |连接|，|"
                    + "持续|向客户端|发送|事件。|\n\n|比如|聊天时|，|服务器|可以|先发|“你好”|，|"
                    + "再发|“，世界”|。|页面|收到|一段|就显示|一段|，|无需|等到|整篇|生成完。|\n\n|"
                    + "响应的|媒体类型|是| text/|event-stream|。|每条|事件|用|空行|分隔|。";
        }
        return "这次|请求|只在|本机|处理|，|没有|发送给|厂商。|\n\n|"
                + "可以试试|以下|问题|，|查看|对应的|预设|回答。|\n|"
                + "1. |什么是| SSE|？|\n|2. |写一首|关于|春天的|短诗。|\n|3. |用 Java |实现|二分查找|。";
    }
}
