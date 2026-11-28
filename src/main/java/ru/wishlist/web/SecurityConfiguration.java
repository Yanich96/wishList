package ru.wishlist.web;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.savedrequest.NullRequestCache;

@Configuration
public class SecurityConfiguration {
    @Bean
    org.springframework.security.core.userdetails.UserDetailsService telegramOnlyUsers() {
        return username -> {
            throw new org.springframework.security.core.userdetails.UsernameNotFoundException(
                    "Only verified Telegram authentication is supported"
            );
        };
    }

    @Bean
    HttpSessionCsrfTokenRepository csrfRepository() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    SessionAuthenticationStrategy loginSessionStrategy(HttpSessionCsrfTokenRepository csrf) {
        return new CompositeSessionAuthenticationStrategy(List.of(
                new ChangeSessionIdAuthenticationStrategy(), new CsrfAuthenticationStrategy(csrf)
        ));
    }

    @Bean
    SecurityFilterChain applicationSecurity(
            HttpSecurity http, HttpSessionCsrfTokenRepository csrf, SecurityContextRepository contexts
    ) throws Exception {
        http.authorizeHttpRequests(access -> access
                .requestMatchers(
                        "/", "/index.html", "/assets/**", "/error",
                        "/api/health", "/api/health/readiness", "/api/session", "/api/auth/**",
                        "/api/telegram/webhook", "/api/public/**", "/api/guest/**"
                ).permitAll()
                .anyRequest().authenticated());
        http.csrf(config -> config.csrfTokenRepository(csrf)
                .ignoringRequestMatchers("/api/telegram/webhook"));
        http.securityContext(config -> config.securityContextRepository(contexts));
        http.requestCache(config -> config.requestCache(new NullRequestCache()));
        http.exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, exception) -> {
                    response.setStatus(401);
                    response.setContentType("application/json");
                    response.getWriter().write("{\"code\":\"UNAUTHENTICATED\"}");
                })
                .accessDeniedHandler((request, response, exception) -> {
                    response.setStatus(403);
                    response.setContentType("application/json");
                    response.getWriter().write("{\"code\":\"ACCESS_DENIED\"}");
                }));
        http.headers(headers -> headers
                .contentSecurityPolicy(policy -> policy.policyDirectives(
                        "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; "
                                + "img-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"))
                .referrerPolicy(policy -> policy.policy(
                        org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER
                )));
        // Logout is a CSRF-protected controller operation so it can return a JSON response.
        http.logout(config -> config.disable());
        return http.build();
    }
}
