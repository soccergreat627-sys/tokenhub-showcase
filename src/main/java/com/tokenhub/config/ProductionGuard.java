package com.tokenhub.config;

import com.tokenhub.service.ConsoleSessions;
import com.tokenhub.service.ProviderSecrets;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

@Configuration(proxyBeanMethods=false)
@Profile("production")
public class ProductionGuard {
    @Bean
    static BeanFactoryPostProcessor validateBeforeDataSource(ConfigurableEnvironment env) {
        return factory -> validate(env, env.getSystemEnvironment());
    }

    static void validate(ConfigurableEnvironment env, Map<String, ?> injected) {
        // Check effective properties, including command-line and environment overrides.
        for (String name : new String[]{"springdoc.swagger-ui.enabled", "springdoc.api-docs.enabled",
                "management.endpoints.web.discovery.enabled", "spring.jmx.enabled",
                "spring.web.error.include-exception", "tokenhub.recovery.single-gateway",
                "spring.flyway.baseline-on-migrate"}) require(env, name, "false");
        for (String name : new String[]{"management.endpoint.health.show-details",
                "management.endpoint.health.show-components","spring.web.error.include-stacktrace",
                "spring.web.error.include-message","spring.web.error.include-binding-errors"}) require(env,name,"never");
        require(env,"tokenhub.jobs","true");
        require(env,"tokenhub.limits.require-redis","true");
        require(env,"server.address","127.0.0.1");
        require(env,"server.forward-headers-strategy","none");
        require(env,"management.endpoints.access.default","none");
        require(env,"management.endpoint.health.access","read-only");
        var endpoints = Binder.get(env).bind("management.endpoints.web.exposure.include", String[].class);
        check(Arrays.equals(endpoints.orElse(new String[0]),new String[]{"health"}),"actuator exposure");
        check(!env.containsProperty("management.server.port"),"management.server.port");
        check(env.getProperty("tokenhub.demo-test-requests","").isBlank()
                && env.getProperty("tokenhub.demo.test-requests","").isBlank(),"demo archives");
        check(!env.getProperty("tokenhub.demo.local-only", Boolean.class, false), "local simulation");

        byte[] session = key(env,injected,"TOKENHUB_SESSION_SECRET");
        byte[] provider = key(env,injected,"PROVIDER_MASTER_KEY");
        check(!Arrays.equals(session, provider), "separate signing and provider keys");
        String db = password(env,injected,"DB_PASSWORD","spring.datasource.password");
        String redis = password(env,injected,"REDIS_PASSWORD","spring.data.redis.password");
        check(!db.equals(redis),"separate database credentials");
        String admin = env.getProperty("ADMIN_INITIAL_PASSWORD","");
        if (!admin.isEmpty()) {
            check(admin.length()<=120 && !admin.equals(db) && !admin.equals(redis),"ADMIN_INITIAL_PASSWORD");
            password(env,injected,"ADMIN_INITIAL_PASSWORD","ADMIN_INITIAL_PASSWORD");
        }
        require(env,"spring.data.redis.host","127.0.0.1");
        check(!"16382".equals(env.getProperty("spring.data.redis.port")) && !"26382".equals(env.getProperty("spring.data.redis.port")), "demo Redis");
        check(!"root".equalsIgnoreCase(env.getProperty("spring.datasource.username")),"database user");
        String url = env.getProperty("spring.datasource.url","");
        check(url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/tokenhub_prod[?]characterEncoding=utf8"
                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),"database URL");
        String broker = env.getProperty("tokenhub.packs.broker","");
        check(broker.matches("127[.]0[.]0[.]1:[0-9]+") && !broker.endsWith(":19094") && !broker.endsWith(":29094"),"Kafka broker");
        require(env,"tokenhub.packs.topic","tokenhub.prod.packs");
    }

    private static byte[] key(ConfigurableEnvironment env, Map<String,?> injected, String name) {
        String text = env.getProperty(name,"");
        check(text.equals(injected.get(name)),name);
        byte[] value;
        try { value=Base64.getDecoder().decode(text); }
        catch (IllegalArgumentException e) { throw new IllegalStateException("Invalid production setting: "+name); }
        check(value.length==32 && text.chars().distinct().count()>=8,name);
        return value;
    }

    private static String password(ConfigurableEnvironment env, Map<String,?> injected, String name, String property) {
        String value = env.getProperty(property,"");
        check(value.equals(injected.get(name)) && value.length()>=16 && value.chars().distinct().count()>=8, name);
        return value;
    }

    private static void require(ConfigurableEnvironment env, String name, String value) {
        check(value.equals(env.getProperty(name)),name);
    }

    private static void check(boolean valid, String label) {
        if (!valid) throw new IllegalStateException("Unsafe production setting: "+label);
    }

    @Bean
    SmartInitializingSingleton validateStoredCredentials(ConsoleSessions sessions, ProviderSecrets secrets,
            ProductionProviderPolicy policy, ConfigurableEnvironment env, JdbcTemplate db) {
        return () -> {
            check(sessions.hasConfiguredAdmin() || !env.getProperty("ADMIN_INITIAL_PASSWORD","").isBlank(),
                    "administrator provisioning");
            db.query("select base_url, api_key, input_meter from providers", (RowCallbackHandler) row -> {
                check(policy.allowed(row.getString(1)) && "CONSERVATIVE".equals(row.getString(3)), "provider policy");
                String stored = row.getString(2);
                if (stored != null) {
                    check(stored.startsWith("enc:v1:"), "plaintext provider credential");
                    try { check(!secrets.open(stored).isBlank(), "empty provider credential"); }
                    catch (RuntimeException ex) {
                        throw new IllegalStateException("Cannot read stored provider credentials");
                    }
                }
            });
        };
    }

    @Bean
    Filter productionBoundary() {
        return (req,res,chain) -> {
            var request = (HttpServletRequest) req;
            var response = (HttpServletResponse) res;
            response.setHeader("X-Content-Type-Options","nosniff");
            response.setHeader("X-Frame-Options","DENY");
            response.setHeader("Referrer-Policy","no-referrer");
            response.setHeader("Content-Security-Policy",
                    "default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; style-src 'self' 'unsafe-inline'");
            String path = request.getRequestURI();
            if (!(path.equals("/") || path.equals("/console") || path.startsWith("/console/")
                    || path.startsWith("/v1/") || path.startsWith("/api/") || path.equals("/actuator/health"))) {
                response.setStatus(404);
                return;
            }
            if (!path.startsWith("/console/")) response.setHeader("Cache-Control","no-store");
            chain.doFilter(req,res);
        };
    }
}
