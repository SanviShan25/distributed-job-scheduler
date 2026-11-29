package com.sanvi.jobscheduler.web;

import java.io.IOException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;

/**
 * One log line per request ({@code pulsecheck.request-log.enabled}, on in the prod profile): method, path, status,
 * duration and the client IP <em>as the app sees it</em>, i.e. after the proxy headers were applied, which is the
 * address the per-IP rate limits use. Health checks and hashed assets are skipped (noise). The query string is
 * never logged: links from emails carry one-time tokens there.
 */
@Component
@ConditionalOnProperty(name = "pulsecheck.request-log.enabled", havingValue = "true")
@Order(Ordered.HIGHEST_PRECEDENCE)
@Slf4j
public class RequestLogFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator/health") || path.startsWith("/assets/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long millis = (System.nanoTime() - start) / 1_000_000;
            log.atInfo()
                .addKeyValue("client.ip", request.getRemoteAddr())
                .addKeyValue("url.scheme", request.getScheme())
                .addKeyValue("http.response.status_code", response.getStatus())
                .log("{} {} {} {}ms ip={}", request.getMethod(), request.getRequestURI(), response.getStatus(), millis,
                    request.getRemoteAddr());
        }
    }
}
