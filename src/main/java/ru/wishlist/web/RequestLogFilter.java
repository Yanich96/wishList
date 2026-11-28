package ru.wishlist.web;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class RequestLogFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(RequestLogFilter.class);
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = UUID.randomUUID().toString();
        request.setAttribute("requestId", requestId);
        response.setHeader("X-Request-ID", requestId);
        long started = System.nanoTime();
        String previous = MDC.get("requestId");
        MDC.put("requestId", requestId);
        boolean failed = false;
        try {
            chain.doFilter(request, response);
        } catch (ServletException | IOException | RuntimeException exception) {
            failed = true;
            LOG.error("request_pipeline_error diagnostics=\n{}", SafeDiagnostics.stack(exception));
            if (!response.isCommitted()) {
                response.resetBuffer();
                response.setStatus(500);
                response.setContentType("application/json");
                try {
                    response.getWriter().write("{\"code\":\"INTERNAL_ERROR\",\"requestId\":\"" + requestId + "\"}");
                } catch (IOException disconnected) {
                    LOG.warn("response_write_failed error_type={}", disconnected.getClass().getSimpleName());
                }
            }
        } finally {
            // A route template contains no share/invitation tokens, UUIDs, query strings or user text.
            Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            String route = pattern == null ? "[unmatched]" : pattern.toString();
            // Static resource handlers may return a path supplied by the client.
            if (!route.startsWith("/api/") && !route.equals("/")) route = "[static-or-unmatched]";
            String method = METHODS.contains(request.getMethod()) ? request.getMethod() : "OTHER";
            int status = failed ? 500 : response.getStatus();
            long duration = (System.nanoTime() - started) / 1_000_000;
            if (status >= 500) LOG.error("http_request method={} route={} status={} duration_ms={}", method, route, status, duration);
            else if (status >= 400) LOG.warn("http_request method={} route={} status={} duration_ms={}", method, route, status, duration);
            else LOG.info("http_request method={} route={} status={} duration_ms={}", method, route, status, duration);
            if (previous == null) MDC.remove("requestId");
            else MDC.put("requestId", previous);
        }
    }
}
