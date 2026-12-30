package com.stranger.application.authentication.config;

import com.stranger.application.authentication.service.StoreAppUserDetailsService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
public class AuthenticationManagerConfig {

    // Configures the component responsible for verifying login credentials.
    @Bean
    public AuthenticationManager authenticationManager(
            StoreAppUserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder
    ) {

        // Retrieves users from PostgreSQL using our UserDetailsService.
        DaoAuthenticationProvider authenticationProvider =
                new DaoAuthenticationProvider(userDetailsService);

        // Uses BCrypt to compare submitted passwords with stored hashes.
        authenticationProvider.setPasswordEncoder(passwordEncoder);

        ProviderManager providerManager =
                new ProviderManager(authenticationProvider);

        // Ensure sensitive credentials are erased after successful authentication.
        providerManager.setEraseCredentialsAfterAuthentication(true);

        return providerManager;
    }
}
