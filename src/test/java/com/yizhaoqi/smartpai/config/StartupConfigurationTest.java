package com.yizhaoqi.smartpai.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.SpringProperties;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class StartupConfigurationTest {
    @ParameterizedTest
    @ValueSource(strings = {"command", "system", "default"})
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void dotenvOnlySuppliesFallbackProfiles(String source, @TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve(".env"), "SPRING_PROFILES_ACTIVE=dev\n");
        Files.writeString(dir.resolve("application-dev.properties"), "probe.dev=true\n");
        Files.writeString(dir.resolve("application-prod.properties"), "probe.prod=true\n");
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().replace("systemEnvironment", new SystemEnvironmentPropertySource(
                "systemEnvironment", source.equals("system") ? Map.of("SPRING_PROFILES_ACTIVE", "prod") : Map.of()));
        env.getPropertySources().replace("systemProperties", new MapPropertySource(
                "systemProperties", Map.of("spring.config.location", dir.toUri().toString())));
        if (source.equals("command")) {
            env.getPropertySources().addFirst(new SimpleCommandLinePropertySource("--spring.profiles.active=prod"));
        }
        String ignore = SpringProperties.getProperty("paismart.dotenv.ignore");
        String previous = System.setProperty("user.dir", dir.toString());
        try {
            SpringProperties.setProperty("paismart.dotenv.ignore", "false");
            new DotenvEnvironmentPostProcessor().postProcessEnvironment(env, null);
            ConfigDataEnvironmentPostProcessor.applyTo(env);
        } finally {
            System.setProperty("user.dir", previous);
            SpringProperties.setProperty("paismart.dotenv.ignore", ignore);
        }
        boolean fallback = source.equals("default");
        assertThat(env.getActiveProfiles()).containsExactly(fallback ? "dev" : "prod");
        assertThat(env.containsProperty("probe.dev")).isEqualTo(fallback);
        assertThat(env.containsProperty("probe.prod")).isEqualTo(!fallback);
    }

    @Test
    void productionCheckRunsBeforeAdministrativeBootstrap() {
        assertThat(AnnotationAwareOrderComparator.INSTANCE.compare(
                new ProductionConfigValidator(new StandardEnvironment()), new AdminUserInitializer())).isNegative();
    }
}
