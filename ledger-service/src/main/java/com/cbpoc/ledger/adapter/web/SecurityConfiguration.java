package com.cbpoc.ledger.adapter.web;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/** Scope matrix of 05: Payment may post, Account may open accounts, only EOD may close days. Deny by default. */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(auth -> auth
                        // Otherwise the /error dispatch is denied and an internal 500 reaches the caller as 401.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/ledger/entries/**").hasAuthority("SCOPE_ledger:post")
                        .requestMatchers(HttpMethod.PUT, "/ledger-accounts/*").hasAuthority("SCOPE_ledger:accounts")
                        .requestMatchers("/ledger/business-days/**").hasAuthority("SCOPE_ledger:eod")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable()) // bearer tokens only, no cookies
                .build();
    }
}
