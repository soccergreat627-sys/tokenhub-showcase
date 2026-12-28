package com.tokenhub.config;

import com.tokenhub.common.BizException;
import com.tokenhub.controller.AdminProviderController;
import com.tokenhub.service.ConsoleSessions;
import com.tokenhub.service.ProviderSecrets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.sql.ResultSet;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProductionGuardTest {
    private final Map<String,String> values = Map.of("DB_PASSWORD","test-only-db-987654321",
            "REDIS_PASSWORD","test-only-redis-987654321",
            "PROVIDER_MASTER_KEY",key(1), "TOKENHUB_SESSION_SECRET",key(2));

    private static String key(int seed) {
        byte[] data = new byte[32];
        for (int i=0; i<data.length; i++) data[i]=(byte)(i+seed);
        return Base64.getEncoder().encodeToString(data);
    }

    private MockEnvironment profile() {
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application-production.yaml"));
        var env = new MockEnvironment();
        yaml.getObject().forEach((k,v)->env.setProperty(k.toString(),v.toString()));
        values.forEach(env::setProperty);
        return env;
    }

    @Test void productionFilePassesWithSeparateInjectedCredentials() {
        assertThatCode(()->ProductionGuard.validate(profile(),values)).doesNotThrowAnyException();
        assertThat(profile().getProperty("tokenhub.procurement.per-attempt")).isEqualTo("0");
        assertThat(profile().getProperty("tokenhub.procurement.daily-per-provider")).isEqualTo("0");
    }

    @Test void rejectsOverridesThatExposeServicesAndDisableSafety() {
        Map.of("server.address","0.0.0.0","springdoc.swagger-ui.enabled","true",
                "management.endpoints.web.exposure.include","health,metrics",
                "management.endpoint.health.show-details","always","management.server.port","8888",
                "tokenhub.limits.require-redis","false","tokenhub.recovery.single-gateway","true",
                "tokenhub.jobs","false","spring.datasource.username","root","spring.data.redis.port","16382")
                .forEach((k,v)->assertThatThrownBy(()->ProductionGuard.validate(profile().withProperty(k,v),values))
                        .as(k).isInstanceOf(IllegalStateException.class));
    }

    @Test void refusesFallbackRepeatedOrSharedKeysWithoutLeakingThem() {
        assertThatThrownBy(()->ProductionGuard.validate(profile(),Map.of())).isInstanceOf(IllegalStateException.class);
        for (String bad : new String[]{"invalid",values.get("PROVIDER_MASTER_KEY"),
                Base64.getEncoder().encodeToString(new byte[32])}) {
            var env=profile().withProperty("TOKENHUB_SESSION_SECRET",bad);
            var injected=new java.util.HashMap<>(values);
            injected.put("TOKENHUB_SESSION_SECRET",bad);
            assertThatThrownBy(()->ProductionGuard.validate(env,injected))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(bad);
        }
    }

    @Test void productionHidesDocsMetricsAndBlocksFraming() throws Exception {
        var filter=new ProductionGuard().productionBoundary();
        for (String path : new String[]{"/swagger-ui/index.html","/v3/api-docs","/actuator","/actuator/metrics",
                "/webjars/swagger-ui/index.html","/actuator/health/db"}) {
            var response=new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET",path),response,new MockFilterChain());
            assertThat(response.getStatus()).isEqualTo(404);
        }
        for (String path : new String[]{"/actuator/health","/console/","/v1/models","/api/session"}) {
            var chain=new MockFilterChain();
            var response=new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET",path),response,chain);
            assertThat(chain.getRequest()).isNotNull();
            assertThat(response.getHeader("X-Frame-Options")).isEqualTo("DENY");
            if (!path.startsWith("/console")) assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        }
    }

    @Test void providerHostAndMeterPolicyAppliesAtRuntime() {
        var policy=new ProductionProviderPolicy("models.example.com");
        assertThat(policy.allowed("https://models.example.com/v1")).isTrue();
        assertThatThrownBy(()->new ProductionProviderPolicy("")).isInstanceOf(IllegalStateException.class);
        for (String url : new String[]{"http://models.example.com","https://models.example.com:8000",
                "https://models.example.com.example.org","https://user@models.example.com","https://127.0.0.1"}) {
            var request=new AdminProviderController.CreateProviderRequest("sandbox",url,null);
            assertThatThrownBy(()->policy.afterBodyRead(request,null,null,null,null)).isInstanceOf(BizException.class);
        }
        var meter=new AdminProviderController.StreamPolicy("UNVERIFIED","MOCK_UTF8");
        assertThatThrownBy(()->policy.afterBodyRead(meter,null,null,null,null)).isInstanceOf(BizException.class);
    }

    @Test void storedCredentialsMustDecryptAndAdminMustExist() throws Exception {
        var sessions=mock(ConsoleSessions.class);
        var secrets=new ProviderSecrets(values.get("PROVIDER_MASTER_KEY"));
        var db=mock(JdbcTemplate.class);
        var policy=new ProductionProviderPolicy("models.example.com");
        var validate=new ProductionGuard().validateStoredCredentials(sessions,secrets,policy,profile(),db);
        assertThatThrownBy(validate::afterSingletonsInstantiated).hasMessageContaining("administrator");
        when(sessions.hasConfiguredAdmin()).thenReturn(true);
        var row=mock(ResultSet.class);
        when(row.getString(1)).thenReturn("https://models.example.com/v1");
        when(row.getString(3)).thenReturn("CONSERVATIVE");
        doAnswer(invocation -> {
            invocation.<RowCallbackHandler>getArgument(1).processRow(row);
            return null;
        }).when(db).query(anyString(),any(RowCallbackHandler.class));
        for (String bad : new String[]{"legacy-secret","enc:v1:invalid"}) {
            when(row.getString(2)).thenReturn(bad);
            assertThatThrownBy(validate::afterSingletonsInstantiated)
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(bad);
        }
        when(row.getString(2)).thenReturn(secrets.seal("sample"));
        assertThatCode(validate::afterSingletonsInstantiated).doesNotThrowAnyException();
    }
}
