package com.platform.analyzer.infrastructure.config.bean;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.6 (R2): records every addition and removal of {@code resilience4j.circuitbreaker.*}
 * meters on a registry, from the moment it is attached, so that a duplicated binding is detected even when it removes
 * and re-registers the same {@link Meter.Id} (which leaves the final registry state looking correct).
 */
final class MeterLifecycleRecorder {

    static final String PREFIX = "resilience4j.circuitbreaker.";

    private final List<Meter.Id> added = new CopyOnWriteArrayList<>();
    private final List<Meter.Id> removed = new CopyOnWriteArrayList<>();

    void attachTo(MeterRegistry registry) {
        registry.config().onMeterAdded(meter -> {
            if (meter.getId().getName().startsWith(PREFIX)) {
                added.add(meter.getId());
            }
        });
        registry.config().onMeterRemoved(meter -> {
            if (meter.getId().getName().startsWith(PREFIX)) {
                removed.add(meter.getId());
            }
        });
    }

    List<Meter.Id> added() {
        return Collections.unmodifiableList(added);
    }

    List<Meter.Id> removed() {
        return Collections.unmodifiableList(removed);
    }

    /** Ids added more than once. */
    Map<Meter.Id, Long> duplicatedAdditions() {
        return added.stream().collect(Collectors.groupingBy(Function.identity(), Collectors.counting()))
                .entrySet().stream().filter(e -> e.getValue() > 1)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** The reinforced criterion: each expected id added exactly once, no duplicate addition, no removal. */
    void assertBoundExactlyOnce(int expectedMeters) {
        assertThat(duplicatedAdditions()).as("ids added more than once (duplicated binding)").isEmpty();
        assertThat(removed).as("meters removed (remove-then-register of a duplicated binding)").isEmpty();
        assertThat(added).as("ids added").hasSize(expectedMeters);
    }
}
