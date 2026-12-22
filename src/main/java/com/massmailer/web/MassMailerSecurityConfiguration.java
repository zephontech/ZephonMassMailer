package com.massmailer.web;

import java.util.Collection;
import java.util.HashSet;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;

@Configuration
class MassMailerSecurityConfiguration {
    @Bean
    InMemoryUserDetailsManager users(Environment env, ObjectProvider<ClientRegistrationRepository> clients,
            @Value("${massmailer.admin.username:admin}") String username,
            @Value("${massmailer.admin.password:}") String password) {
        var users = new InMemoryUserDetailsManager();
        if (clients.getIfAvailable() != null) {
            return users;
        }
        if (password.isBlank()) {
            if (!env.acceptsProfiles(Profiles.of("dev & !prod"))) {
                throw new IllegalStateException("Configure MASSMAILER_ADMIN_PASSWORD or an OIDC client.");
            }
            password = UUID.randomUUID().toString();
            LoggerFactory.getLogger(getClass()).warn("Zephon temporary development password: {}", password);
        }
        users.createUser(User.withUsername(username)
                .password("{bcrypt}" + new BCryptPasswordEncoder().encode(password)).roles("ADMIN").build());
        return users;
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, ObjectProvider<ClientRegistrationRepository> clients,
            @Value("${massmailer.admin-group:zephon-admins}") String admins,
            @Value("${massmailer.reader-group:zephon-readers}") String readers) throws Exception {
        http.headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()))
                .exceptionHandling(errors -> errors.defaultAuthenticationEntryPointFor(
                        new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), new AntPathRequestMatcher("/api/**")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/error", "/login/**", "/oauth2/**", "/styles.css").permitAll()
                        .requestMatchers(HttpMethod.GET, "/**").hasAnyRole("ADMIN", "READER")
                        .anyRequest().hasRole("ADMIN"));
        if (clients.getIfAvailable() == null) {
            http.formLogin(Customizer.withDefaults());
        } else {
            http.oauth2Login(login -> login.userInfoEndpoint(info -> info.userAuthoritiesMapper(authorities -> {
                var roles = new HashSet<GrantedAuthority>(authorities);
                for (var authority : authorities) {
                    if (authority instanceof OidcUserAuthority oidc
                            && oidc.getAttributes().get("groups") instanceof Collection<?> groups) {
                        if (groups.contains(admins)) roles.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
                        if (groups.contains(readers)) roles.add(new SimpleGrantedAuthority("ROLE_READER"));
                    }
                }
                return roles;
            })));
        }
        return http.build();
    }
}
