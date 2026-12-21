package com.stranger.application.authentication.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
public class PasswordConfig {

    // Creates a reusable BCrypt password encoder.
    @Bean
    public PasswordEncoder passwordEncoder() {

        // Strength 12 controls how computationally expensive hashing is.
        return new BCryptPasswordEncoder(12);
    }
}
