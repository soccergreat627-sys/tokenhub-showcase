package com.tokenhub.redis;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PackagedLuaTest {
    @Test
    void preservesShippedLuaAndResultTypes() throws Exception {
        for (var name : List.of("rate_limit", "enter", "pack", "pack_finish")) {
            String path = "lua/" + name + ".lua";
            var script = name.startsWith("pack") ? PackagedLua.load(path, Long.class)
                                                : PackagedLua.load(path, List.class);
            assertThat(script.getScriptAsString()).isEqualTo(
                    new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8));
            assertThat(script.getResultType().getName()).isEqualTo(
                    name.startsWith("pack") ? "java.lang.Long" : "java.util.List");
            assertThat(script.getSha1()).isSameAs(script.getSha1());
        }
    }

    @Test
    void missingResourceFailsAtStartup() {
        assertThatThrownBy(() -> PackagedLua.load("lua/missing-script.lua", Long.class))
                .isInstanceOf(UncheckedIOException.class);
    }
}
