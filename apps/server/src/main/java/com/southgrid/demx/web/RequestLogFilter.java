package com.southgrid.demx.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 轻量访问日志（只记录方法、路径、状态、耗时、AgentId；不记录请求体/密钥/口令）。
 * 2026-12-18 复审：显式排在 AuthFilter（HIGHEST_PRECEDENCE + 20）之前，
 * 这样 400 INVALID_PATH / 401 UNAUTHENTICATED 等被认证过滤器直接拒绝的请求也会留下访问日志。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLogFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger("demx.access");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            String agentId = request.getHeader("X-Agent-Id");
            log.info("http method={} path={} status={} durationMs={} agentId={}",
                request.getMethod(), request.getRequestURI(), response.getStatus(), ms,
                agentId == null ? "-" : agentId);
        }
    }
}
