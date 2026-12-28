package com.tokenhub.config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Public delivery label, never an internal hostname, IP address or lease identifier. */
@Component
public final class DeliveryNodeFilter implements Filter {
    private final String label;

    public DeliveryNodeFilter(@Value("${tokenhub.node-label:}") String configured) {
        if (!configured.matches("[a-zA-Z0-9_-]{0,32}")) {
            throw new IllegalArgumentException("Invalid public gateway node label");
        }
        label =
                configured.isEmpty()
                        ? "node-" + UUID.randomUUID().toString().substring(0, 8)
                        : configured;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = ((HttpServletRequest) request).getRequestURI();
        if (path.startsWith("/api/me/") || path.startsWith("/v1/")) {
            ((HttpServletResponse) response).setHeader("X-Gateway-Node", label);
        }
        chain.doFilter(request, response);
    }
}
