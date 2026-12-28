package com.tokenhub.config;

import com.tokenhub.interceptor.ApiKeyAuthInterceptor;
import com.tokenhub.interceptor.IpLimitInterceptor;
import com.tokenhub.interceptor.NodeCapacityInterceptor;
import com.tokenhub.interceptor.RateLimitInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final IpLimitInterceptor ipLimitInterceptor;
    private final ApiKeyAuthInterceptor apiKeyAuthInterceptor;
    private final NodeCapacityInterceptor capacity;
    private final RateLimitInterceptor rateLimitInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(ipLimitInterceptor).addPathPatterns("/api/**", "/v1/**");         // 1. 这个 IP 是不是在乱刷
        registry.addInterceptor(apiKeyAuthInterceptor).addPathPatterns("/api/**", "/v1/**");      // 2. 认出是谁
        // Only the two forwarding handlers. Stop, metrics and health must remain reachable at capacity.
        String[] paid = {"/v1/chat/completions", "/api/me/chat/completions"};
        registry.addInterceptor(capacity).addPathPatterns(paid);
        registry.addInterceptor(rateLimitInterceptor).addPathPatterns(paid);
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/", "/console/index.html");
        registry.addRedirectViewController("/console", "/console/index.html");
        registry.addRedirectViewController("/console/", "/console/index.html");
    }
}
