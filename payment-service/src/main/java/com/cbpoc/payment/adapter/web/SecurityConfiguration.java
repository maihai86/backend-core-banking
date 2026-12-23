package com.cbpoc.payment.adapter.web;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/** Scopes decide which kind of caller; PaymentService decides whose account (OWASP API1). */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(auth -> auth
                        // Otherwise the /error dispatch is denied and an internal 500 reaches the caller as 401.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/payments", "/payments/outbound").hasAuthority("SCOPE_payment:create")
                        .requestMatchers(HttpMethod.GET, "/payments/*").hasAuthority("SCOPE_payment:create")
                        .requestMatchers(HttpMethod.POST, "/rail/credits").hasAuthority("SCOPE_payment:inbound")
                        .requestMatchers(HttpMethod.POST, "/rail/callbacks").hasAuthority("SCOPE_payment:rail-callback")
                        .requestMatchers("/recon/orders", "/recon/orders/lookup").hasAuthority("SCOPE_payment:recon")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable()) // bearer tokens only, no cookies
                .build();
    }
}
