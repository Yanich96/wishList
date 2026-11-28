package ru.wishlist.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import static org.junit.jupiter.api.Assertions.*;

class RequestLoggingTest {
    @Test
    void requestLogUsesTemplateAndRequestIdWithoutLoggingSecretsOrRawPaths() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(RequestLogFilter.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var request = new MockHttpServletRequest("POST", "/api/auth/challenges/secret-in-url/verify");
            request.setQueryString("token=secret-in-query");
            request.setContent("{\"code\":\"secret-code\"}".getBytes());
            request.addHeader("Authorization", "Bearer secret-header");
            var response = new MockHttpServletResponse();
            new RequestLogFilter().doFilter(request, response, (incoming, outgoing) -> {
                incoming.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                        "/api/auth/challenges/{id}/verify");
                ((jakarta.servlet.http.HttpServletResponse) outgoing).setStatus(401);
            });
            assertNotNull(response.getHeader("X-Request-ID"));
            String message = appender.list.getFirst().getFormattedMessage();
            assertTrue(message.contains("route=/api/auth/challenges/{id}/verify"));
            assertTrue(message.contains("status=401"));
            assertFalse(message.contains("secret-"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void unexpectedErrorHasDiagnosticIdAndSafeStackWithoutExceptionMessages() {
        var request = new MockHttpServletRequest();
        request.setAttribute("requestId", "diagnostic-id");
        var error = new IllegalStateException("secret-password", new RuntimeException("secret-otp"));
        var response = new ApiErrors().unexpected(error, request);
        assertEquals(500, response.getStatusCode().value());
        assertEquals("diagnostic-id", response.getBody().get("requestId"));
        String safe = SafeDiagnostics.stack(error);
        assertTrue(safe.contains("IllegalStateException"));
        assertTrue(safe.contains("RequestLoggingTest"));
        assertFalse(safe.contains("secret-"));
    }

    @Test
    void missingResourcesRemain404RatherThanBecomingServerErrors() {
        var result = new ApiErrors().unexpected(
                new org.springframework.web.servlet.resource.NoResourceFoundException(
                        org.springframework.http.HttpMethod.GET, "missing", "missing"), new MockHttpServletRequest());
        assertEquals(404, result.getStatusCode().value());
    }

    @Test
    void filterPipelineFailureReturnsDiagnosticIdWithoutLeakingTheCause() throws Exception {
        var response = new MockHttpServletResponse();
        new RequestLogFilter().doFilter(new MockHttpServletRequest("GET", "/api/session"), response,
                (request, outgoing) -> { throw new IllegalStateException("private-session-token"); });
        assertEquals(500, response.getStatus());
        assertTrue(response.getContentAsString().contains(response.getHeader("X-Request-ID")));
        assertFalse(response.getContentAsString().contains("private-session-token"));
    }
}
