package com.cbpoc.eod.adapter.web;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(auth -> auth
                        // Otherwise the /error dispatch is denied and an internal 500 reaches the caller as 401.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/eod/*/run").hasAuthority("SCOPE_eod:run")
                        .requestMatchers(HttpMethod.POST, "/recon/statements").hasAuthority("SCOPE_recon:statement")
                        .requestMatchers(HttpMethod.POST, "/recon/breaks/*/proposals").hasAuthority("SCOPE_recon:propose")
                        .requestMatchers(HttpMethod.POST, "/recon/approvals/*/*").hasAuthority("SCOPE_recon:approve")
                        .requestMatchers(HttpMethod.GET, "/recon/breaks", "/recon/approvals")
                        .hasAnyAuthority("SCOPE_recon:propose", "SCOPE_recon:approve")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable()) // bearer tokens only, no cookies
                .build();
    }
}
