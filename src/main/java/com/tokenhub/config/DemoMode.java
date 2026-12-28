package com.tokenhub.config;

import com.tokenhub.common.BizException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

/** Explicitly selected by the local launcher. No fixture name is reserved on regular deployments. */
@Component
public final class DemoMode {
    private final boolean localOnly;
    private final Set<String> archived;

    public DemoMode(@Value("${tokenhub.demo.local-only:false}") boolean localOnly,
                    @Value("${tokenhub.demo.test-requests:}") Set<String> archived) {
        this.localOnly = localOnly;
        this.archived = Set.copyOf(archived);
    }

    public boolean localOnly() { return localOnly; }
    public Set<String> archived() { return archived; }

    public static final String TEST_USER = "stream_tester";
    public static final Set<String> FIXTURE_MODELS = Set.of("demo-chat", "demo-cut", "demo-stall",
            "demo-nousage", "demo-failover", "demo-mute", "demo-slow", "demo-deferred");
    public static final Set<String> FIXTURE_PROVIDERS = Set.of("sandbox-a", "sandbox-b", "sandbox-deferred");

    private static final String LOCAL = "http://localhost:19001/v1";
    private static final String LOOPBACK = "http://127.0.0.1:19001/v1";
    private static final String DEV = "http://localhost:9001/v1";
    private static final String DEV_IP = "http://127.0.0.1:9001/v1";
    public static final String LOCAL_SQL = "binary p.base_url in ('" + LOCAL + "','" + LOOPBACK + "')";
    public static final String SIMULATED_SQL = "(" + LOCAL_SQL + " or binary p.base_url in ('" + DEV + "','" + DEV_IP + "'))";

    public static boolean simulated(String url) {
        return LOCAL.equals(url) || LOOPBACK.equals(url) || DEV.equals(url) || DEV_IP.equals(url);
    }

    public boolean permits(String url) {
        return !localOnly || LOCAL.equals(url) || LOOPBACK.equals(url);
    }

    public void checkProvider(String url, String key) {
        if (!permits(url))
            throw BizException.badRequest("LOCAL_ONLY", "本机体验环境仅允许连接随附的本地服务");
        if (simulated(url) && key != null && !key.isBlank())
            throw BizException.badRequest("LOCAL_PROVIDER_KEY", "本地模拟渠道不能配置厂商密钥");
    }

    public boolean fixtureModel(String name) {
        return localOnly && name != null && FIXTURE_MODELS.contains(name);
    }

    public boolean fixtureProvider(String name) {
        return localOnly && FIXTURE_PROVIDERS.contains(name);
    }

    public boolean fixtureUser(String name) {
        return localOnly && TEST_USER.equals(name);
    }

    /** For queries on "requests r". Bind before aggregation or pagination, never after. */
    public String archiveSql(Map<String,Object> bindings) {
        String predicate = "false";
        if (localOnly) {
            bindings.put("fixtureUser", TEST_USER);
            bindings.put("fixtureModels", FIXTURE_MODELS);
            predicate = """
                    r.user_id in (select id from users where username=:fixtureUser)
                    or (r.model_id is not null and r.model_id in (select id from models where name in (:fixtureModels)))
                    """;
        }
        if (!archived.isEmpty()) {
            bindings.put("archived", archived);
            predicate += " or r.request_id in (:archived)";
        }
        return "(" + predicate + ")";
    }
}
