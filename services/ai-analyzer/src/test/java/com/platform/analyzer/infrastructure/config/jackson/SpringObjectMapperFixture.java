package com.platform.analyzer.infrastructure.config.jackson;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Builds the {@link ObjectMapper} exactly as the application does: Spring Boot {@link JacksonAutoConfiguration}
 * plus the application's {@link JacksonMixinConfig}. The application sets no {@code spring.jackson.*} property
 * and registers no other builder customizer.
 */
public final class SpringObjectMapperFixture {

    private SpringObjectMapperFixture() {
    }

    public static ObjectMapper springObjectMapper() {
        AtomicReference<ObjectMapper> mapper = new AtomicReference<>();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .withUserConfiguration(JacksonMixinConfig.class)
                .run(context -> mapper.set(context.getBean(ObjectMapper.class)));
        return mapper.get();
    }
}
