package com.stranger.application.config;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class SessionCookieConfigurationTest {

    private StandardEnvironment loadEnvironment() {

        YamlPropertiesFactoryBean yaml =
                new YamlPropertiesFactoryBean();

        yaml.setResources(
                new ClassPathResource("application.yaml")
        );

        Properties properties = yaml.getObject();

        assertNotNull(properties);

        StandardEnvironment environment =
                new StandardEnvironment();

        // Remove actual machine environment variables.
        environment.getPropertySources().remove(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
        );

        environment.getPropertySources().remove(
                StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME
        );

        environment.getPropertySources().addLast(
                new PropertiesPropertySource(
                        "application",
                        properties
                )
        );

        return environment;
    }
    @Test
    void shouldDefaultSessionCookieSecureToFalse() {

        StandardEnvironment environment = loadEnvironment();

        assertEquals(
                "false",
                environment.getProperty(
                        "server.servlet.session.cookie.secure"
                )
        );
    }

    @Test
    void shouldAllowExplicitHttpsProductionOverride() {

        StandardEnvironment environment = loadEnvironment();

        environment.getPropertySources().addFirst(
                new MapPropertySource(
                        "test",
                        Map.of(
                                "STOREAPP_SESSION_COOKIE_SECURE",
                                "true"
                        )
                )
        );

        assertEquals(
                "true",
                environment.getProperty(
                        "server.servlet.session.cookie.secure"
                )
        );
    }
}