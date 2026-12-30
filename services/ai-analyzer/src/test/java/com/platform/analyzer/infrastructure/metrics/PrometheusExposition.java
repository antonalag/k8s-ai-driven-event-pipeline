package com.platform.analyzer.infrastructure.metrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * pipeline-observability 20.2.7/20.2.8: parser of a Prometheus exposition (text format 0.0.4 or OpenMetrics 1.0.0).
 * A <em>sample</em> is one non-comment, non-blank line; it belongs to the <em>family</em> whose {@code # TYPE} name is
 * the longest prefix of the sample name followed by a suffix valid for the exposition formats ({@code _total},
 * {@code _count}, {@code _sum}, {@code _bucket}, {@code _created}, {@code _info} or none). Duplicated {@code # TYPE}
 * lines and duplicated samples (same name and labels) are recorded, never merged.
 */
public final class PrometheusExposition {

    private static final List<String> SUFFIXES = List.of("", "_total", "_count", "_sum", "_bucket", "_created", "_info");

    /** One sample line: name, labels in exposition order, raw value. */
    public record Sample(String name, Map<String, String> labels, String value, String line) {

        public String identity() {
            return name + new TreeMap<>(labels);
        }
    }

    private final String body;
    private final Map<String, String> types = new LinkedHashMap<>();
    private final List<String> duplicatedTypes = new ArrayList<>();
    private final List<Sample> samples = new ArrayList<>();

    private PrometheusExposition(String body) {
        this.body = body;
    }

    public static PrometheusExposition parse(String body) {
        PrometheusExposition exposition = new PrometheusExposition(body);
        for (String raw : body.split("\n")) {
            String line = raw.stripTrailing();
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("# TYPE ")) {
                String[] parts = line.split(" ");
                if (exposition.types.put(parts[2], parts[3]) != null) {
                    exposition.duplicatedTypes.add(parts[2]);
                }
            } else if (!line.startsWith("#")) {
                exposition.samples.add(parseSample(line));
            }
        }
        return exposition;
    }

    static Sample parseSample(String line) {
        int brace = line.indexOf('{');
        int space = line.indexOf(' ');
        if (brace < 0 || (space >= 0 && space < brace)) {
            return new Sample(line.substring(0, space), Map.of(), line.substring(space + 1).trim(), line);
        }
        String name = line.substring(0, brace);
        Map<String, String> labels = new LinkedHashMap<>();
        int i = brace + 1;
        while (line.charAt(i) != '}') {
            int eq = line.indexOf('=', i);
            String key = line.substring(i, eq);
            StringBuilder value = new StringBuilder();
            int j = eq + 2; // skip ="
            while (line.charAt(j) != '"') {
                if (line.charAt(j) == '\\') {
                    j++;
                }
                value.append(line.charAt(j));
                j++;
            }
            labels.put(key, value.toString());
            i = j + 1;
            if (line.charAt(i) == ',') {
                i++;
            }
        }
        return new Sample(name, Collections.unmodifiableMap(labels), line.substring(i + 1).trim(), line);
    }

    public String body() {
        return body;
    }

    /** {@code # TYPE} name to type, in exposition order. */
    public Map<String, String> types() {
        return Collections.unmodifiableMap(types);
    }

    public List<String> duplicatedTypes() {
        return List.copyOf(duplicatedTypes);
    }

    public List<Sample> samples() {
        return List.copyOf(samples);
    }

    public List<Sample> samples(Predicate<Sample> filter) {
        return samples.stream().filter(filter).toList();
    }

    /** Samples whose name starts with one of the prefixes. */
    public List<Sample> samplesWithPrefix(List<String> prefixes) {
        return samples(s -> prefixes.stream().anyMatch(p -> s.name().startsWith(p)));
    }

    /** Samples with the same name and labels appearing more than once. */
    public List<String> duplicatedSamples() {
        Map<String, Integer> seen = new LinkedHashMap<>();
        samples.forEach(s -> seen.merge(s.identity(), 1, Integer::sum));
        return seen.entrySet().stream().filter(e -> e.getValue() > 1).map(Map.Entry::getKey).toList();
    }

    /** The family ({@code # TYPE} name) of a sample, if any. */
    public Optional<String> familyOf(Sample sample) {
        String best = null;
        for (String suffix : SUFFIXES) {
            if (!sample.name().endsWith(suffix)) {
                continue;
            }
            String candidate = sample.name().substring(0, sample.name().length() - suffix.length());
            if (types.containsKey(candidate) && (best == null || candidate.length() > best.length())) {
                best = candidate;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Number of samples per family, families in exposition order; samples without a family under "?name". */
    public Map<String, Integer> samplesPerFamily() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        types.keySet().forEach(t -> counts.put(t, 0));
        samples.forEach(s -> counts.merge(familyOf(s).orElse("?" + s.name()), 1, Integer::sum));
        return counts;
    }
}
