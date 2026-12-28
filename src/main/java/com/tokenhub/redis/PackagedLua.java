package com.tokenhub.redis;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Lua is part of the immutable jar. Load it once, before the server accepts traffic. */
public final class PackagedLua {
    private PackagedLua() {}

    public static <T> DefaultRedisScript<T> load(String path, Class<T> resultType) {
        try {
            String text = new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
            if (text.isBlank()) throw new IllegalStateException("Empty Redis script: " + path);
            // A resource-backed ScriptSource checks the nested jar's last-modified time
            // for every invocation. Keep a string source and prime its script identifier.
            DefaultRedisScript<T> script = new DefaultRedisScript<>(text, resultType);
            script.getSha1();
            return script;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot load Redis script: " + path, e);
        }
    }
}
