package com.platform.analyzer.infrastructure.metrics;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Read-only view of the normative contract {@code docs/contracts/pipeline-metrics.v1.yaml},
 * parsed with SnakeYAML ({@link SafeConstructor}, no arbitrary types). The file is located through the system property
 * {@value #CONTRACT_PROPERTY}, set by Gradle on every {@code Test} task (and declared as a task input); it is never
 * copied into the test resources. Tests take every expected value (names, types, labels, closed sets, limits,
 * budgets) from this view instead of hard-coding them.
 */
public final class MetricsContract {

    public static final String CONTRACT_PROPERTY = "pipeline.metrics.contract";

    /** One own metric of section {@code metrics}. Label order is the order of the contract. */
    public record OwnMetric(String name, String prometheusName, String type, String unit,
                            Map<String, List<String>> labels, int maxLabelCombinations, Integer expectedSeries,
                            List<Double> histogramBucketsSeconds) {

        public boolean isTimer() {
            return "Timer".equals(type);
        }

        public boolean isCounter() {
            return "Counter".equals(type);
        }

        /** Product of the sizes of the closed sets: the number of label combinations the contract allows. */
        public int allowedCombinations() {
            return labels.values().stream().mapToInt(List::size).reduce(1, (a, b) -> a * b);
        }
    }

    /**
     * One entry of section {@code frameworkMetrics}. {@code seriesBudget} is {@code null} when no budget is approved
     * (neither zero nor unlimited); {@code hasSeriesBudgetKey} tells an explicit {@code null} from a missing key.
     * {@code labels} holds only closed sets ({@code allowed}); descriptive labels are not allowlists.
     */
    public record FrameworkEntry(String family, List<String> prometheusPrefixes, Map<String, List<String>> labels,
                                 boolean hasSeriesBudgetKey, Integer seriesBudget, Integer empiricalCount,
                                 String availability, List<String> verifiedNames, String supersedes) {

        public boolean hasApprovedBudget() {
            return seriesBudget != null;
        }
    }

    private final Map<String, Object> root;
    private final Path path;

    private MetricsContract(Path path, Map<String, Object> root) {
        this.path = path;
        this.root = root;
    }

    public static MetricsContract load() {
        String location = System.getProperty(CONTRACT_PROPERTY);
        if (location == null || location.isBlank()) {
            throw new IllegalStateException("System property '" + CONTRACT_PROPERTY + "' is not set; run the tests "
                    + "through Gradle, which points it to docs/contracts/pipeline-metrics.v1.yaml");
        }
        Path file = Path.of(location);
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Map<String, Object> root = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
            return new MetricsContract(file, Objects.requireNonNull(root, "empty contract " + file));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read the metrics contract " + file, e);
        }
    }

    public Path path() {
        return path;
    }

    public String version() {
        return String.valueOf(root.get("version"));
    }

    public String status() {
        return String.valueOf(root.get("status"));
    }

    /** Date of approval ({@code approvedOn}), or {@code null} when absent or not an ISO date. */
    public LocalDate approvedOn() {
        return date(root.get("approvedOn"));
    }

    /** Date from which the contract is binding ({@code normativeFrom}), or {@code null}. */
    public LocalDate normativeFrom() {
        return date(root.get("normativeFrom"));
    }

    public String approvedBy() {
        Object value = root.get("approvedBy");
        return value == null ? null : String.valueOf(value);
    }

    /** Versions listed in {@code history}, in file order. */
    public List<String> historyVersions() {
        List<String> versions = new ArrayList<>();
        Object history = root.get("history");
        if (history instanceof List<?> entries) {
            for (Object entry : entries) {
                versions.add(String.valueOf(cast(entry).get("version")));
            }
        }
        return versions;
    }

    /** Change categories declared in {@code versioning} (for example patch, minor, major) that have entries. */
    public List<String> versioningCategories() {
        List<String> categories = new ArrayList<>();
        Map<String, Object> versioning = map(root, "versioning");
        if (versioning != null) {
            versioning.forEach((key, value) -> {
                if (value instanceof List<?> rules && !rules.isEmpty()) {
                    categories.add(key);
                }
            });
        }
        return categories;
    }

    public Map<String, String> commonTags() {
        Map<String, String> tags = new LinkedHashMap<>();
        map(root, "commonTags").forEach((k, v) -> tags.put(k, String.valueOf(v)));
        return tags;
    }

    public List<String> forbiddenLabels() {
        return strings(map(root, "labelPolicy").get("forbiddenLabels"));
    }

    public int maxLabelCombinationsPerMetric() {
        return ((Number) map(map(root, "labelPolicy"), "ownMetrics").get("maxPerMetric")).intValue();
    }

    public List<OwnMetric> ownMetrics() {
        List<OwnMetric> metrics = new ArrayList<>();
        for (Object item : (List<?>) root.get("metrics")) {
            Map<String, Object> m = cast(item);
            metrics.add(new OwnMetric(
                    (String) m.get("name"),
                    (String) m.get("prometheusName"),
                    (String) m.get("type"),
                    (String) m.get("unit"),
                    allowedLabels(m.get("labels")),
                    ((Number) m.get("maxLabelCombinations")).intValue(),
                    m.get("expectedSeries") == null ? null : ((Number) m.get("expectedSeries")).intValue(),
                    m.get("histogramBucketsSeconds") == null ? List.of()
                            : ((List<?>) m.get("histogramBucketsSeconds")).stream()
                                    .map(v -> ((Number) v).doubleValue()).toList()));
        }
        return metrics;
    }

    public List<FrameworkEntry> frameworkMetrics() {
        List<FrameworkEntry> entries = new ArrayList<>();
        for (Object item : (List<?>) root.get("frameworkMetrics")) {
            Map<String, Object> m = cast(item);
            List<String> prefixes = new ArrayList<>();
            for (String part : String.valueOf(m.get("prometheusFamily")).split(",")) {
                String prefix = part.trim();
                prefixes.add(prefix.endsWith("*") ? prefix.substring(0, prefix.length() - 1) : prefix);
            }
            entries.add(new FrameworkEntry(
                    (String) m.get("family"),
                    List.copyOf(prefixes),
                    m.get("labels") instanceof Map<?, ?> labels && labels.values().stream().allMatch(Map.class::isInstance)
                            ? allowedLabels(labels) : Map.of(),
                    m.containsKey("seriesBudget"),
                    integerOrNull(m.get("seriesBudget")),
                    integerOrNull(m.get("empiricalCount")),
                    m.get("availability") == null ? null : String.valueOf(m.get("availability")),
                    strings(m.get("verifiedNames")),
                    m.get("supersedes") == null ? null : String.valueOf(m.get("supersedes"))));
        }
        return entries;
    }

    /** The availability values defined by {@code labelPolicy.frameworkMetrics.availability}. */
    public List<String> availabilityValues() {
        Map<String, Object> availability = map(map(map(root, "labelPolicy"), "frameworkMetrics"), "availability");
        return availability == null ? List.of() : List.copyOf(availability.keySet());
    }

    /** The {@code seriesBudget} definition text of {@code labelPolicy.frameworkMetrics}. */
    public String seriesBudgetDefinition() {
        return String.valueOf(map(map(root, "labelPolicy"), "frameworkMetrics").get("definition"));
    }

    public Optional<FrameworkEntry> frameworkEntry(String family) {
        return frameworkMetrics().stream().filter(e -> e.family().equals(family)).findFirst();
    }

    private static Map<String, List<String>> allowedLabels(Object labels) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (labels == null) {
            return result;
        }
        Map<String, Object> byName = cast(labels);
        byName.forEach((label, spec) -> result.put(label, strings(cast(spec).get("allowed"))));
        return result;
    }

    private static LocalDate date(Object value) {
        if (value instanceof Date d) {          // SnakeYAML resolves an unquoted ISO date to java.util.Date (UTC)
            return d.toInstant().atZone(ZoneOffset.UTC).toLocalDate();
        }
        if (value instanceof LocalDate d) {
            return d;
        }
        return null;
    }

    private static Integer integerOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Integer) && !(value instanceof Long)) {
            throw new IllegalStateException("not an integer: " + value);
        }
        return ((Number) value).intValue();
    }

    private static List<String> strings(Object value) {
        return value == null ? List.of() : ((List<?>) value).stream().map(String::valueOf).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> map(Map<String, Object> parent, String key) {
        Object value = parent.get(key);
        return value instanceof Map<?, ?> ? cast(value) : null;
    }
}
