package com.tokenhub.config;

import com.tokenhub.common.BizException;
import com.tokenhub.controller.AdminProviderController;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.lang.reflect.Type;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Apply the same allowlist to stored providers and later administrator changes. */
@Profile("production")
@RestControllerAdvice(assignableTypes = AdminProviderController.class)
public class ProductionProviderPolicy extends RequestBodyAdviceAdapter {
    private final Set<String> hosts;

    ProductionProviderPolicy(@Value("${tokenhub.production.allowed-provider-hosts:}") String names) {
        hosts = Arrays.stream(names.toLowerCase(Locale.ROOT).split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (hosts.isEmpty() || hosts.stream().anyMatch(host -> !host.matches("[a-z0-9.-]+[.][a-z]{2,}")
                || host.endsWith(".localhost") || host.endsWith(".local")))
            throw new IllegalStateException("Require explicit provider DNS names in TOKENHUB_ALLOWED_PROVIDER_HOSTS");
    }

    boolean allowed(String url) {
        if (url==null) return false;
        try {
            URI parsed = URI.create(url);
            return "https".equals(parsed.getScheme()) && parsed.getHost()!=null
                    && hosts.contains(parsed.getHost().toLowerCase(Locale.ROOT))
                    && (parsed.getPort()==-1 || parsed.getPort()==443) && parsed.getUserInfo()==null
                    && parsed.getQuery()==null && parsed.getFragment()==null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    @Override
    public boolean supports(MethodParameter param, Type type, Class<? extends HttpMessageConverter<?>> converter) {
        return type==AdminProviderController.CreateProviderRequest.class || type==AdminProviderController.StreamPolicy.class;
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage msg, MethodParameter param, Type type,
                                Class<? extends HttpMessageConverter<?>> converter) {
        if (body instanceof AdminProviderController.CreateProviderRequest request && !allowed(request.baseUrl()))
            throw BizException.badRequest("PROVIDER_ORIGIN", "生产渠道须使用已批准的 HTTPS 主机和默认端口");
        if (body instanceof AdminProviderController.StreamPolicy policy && !"CONSERVATIVE".equals(policy.inputMeter()))
            throw BizException.badRequest("PROVIDER_METER", "生产渠道禁止模拟计量");
        return body;
    }
}
