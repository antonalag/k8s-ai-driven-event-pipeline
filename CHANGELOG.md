# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed
- **Storage (ai-analyzer):** OpenSearch writes are create-only. The document ID is `{podName}-{analyzedAt.toEpochMilli()}` derived from the analysis being stored (no clock read while persisting); a redelivered analysis is ignored as a duplicate and the same ID with different content is reported as a collision, never overwritten.
- **Storage (ai-analyzer):** the persistence adapter no longer retries internally (the 3-attempt sleep loop was removed). Persistence failures are classified as transient or permanent from the OpenSearch error type and status, and propagate to the Kafka listener container; the listeners no longer swallow them.
- **Operations (ai-analyzer):** Actuator moved to the management port 8083 (reachable only on the Docker network, not published), exposing only `health` and `prometheus`; the API port 8082 no longer serves `/actuator/*`. Compose and Dockerfile healthchecks and the smoke scripts use port 8083 (pipeline-observability 20.1).
- **Lifecycle (ai-analyzer):** status changes are conditional on the document version with one re-read on a conflict; a terminal status is never overwritten and a missing document is never created. `POST /api/v1/analyses/{id}/dismiss` keeps its 200/404/409 contract; 404/409 can now also result from concurrent changes.

### Added
- **Observability (ai-analyzer):** ERROR structured log and counter `pipeline.remediation.verdict.persistence.failures` (`failure_class`: `transient`, `permanent`, `collision`) when the `HEALTHY` verdict after a remediation cannot be persisted. When introduced it was verified by tests only; since Phase 20 (20.1) it is exported on `/actuator/prometheus` (see KL-2).
- **Observability (ai-analyzer):** Prometheus exposition at `/actuator/prometheus` on the management port 8083 (`micrometer-registry-prometheus`, Spring Boot managed), with the common tag `application=ai-analyzer` (pipeline-observability 20.1).
- **Observability (ai-analyzer):** own pipeline metrics through small domain metrics ports and Micrometer adapters, with every label combination of their closed sets pre-registered at zero: `pipeline.events.received`, `pipeline.events.processed`, `pipeline.events.discarded`, `pipeline.ai.analysis.duration` (SLO buckets 1, 5, 10, 30, 60 s), `pipeline.remediations`, `pipeline.dismissals` and `pipeline.messaging.handoff.failures`. Instrumented in `PodEventConsumer`, `ResilientAiLanguageModelAdapter`, `RemediationOrchestrator` and `DismissAnalysisService`; counts are per delivery or attempt, hand-off is the synchronous messaging-port call (no broker acknowledgement), and exceptions propagate unchanged. AI fallback results carry a structural origin (`AnalysisOrigin`) that is not serialized (pipeline-observability 20.2.0–20.2.5).
- **Observability (ai-analyzer):** Resilience4j circuit-breaker metrics for `aiLanguageModel`, `mcpCircuitBreaker` and `mutationCircuitBreaker` through `io.github.resilience4j:resilience4j-micrometer:2.2.0`, one `TaggedCircuitBreakerMetrics` per registry (pipeline-observability 20.2.6).
- **Observability (Compose):** opt-in overlay `deployments/docker-compose.observability.yaml` (profile `observability`, not included from the main file) with Prometheus `v3.13.7` (3.13 LTS) and Grafana OSS `13.4.1`, both pinned by tag and digest, non-root with their native UIDs, read-only, `no-new-privileges`, 512M limits. Prometheus publishes no host port and scrapes `ai-analyzer:8083/actuator/prometheus`; Grafana listens on `127.0.0.1:3002` only and requires `GF_SECURITY_ADMIN_PASSWORD` (no default). Provisioned datasource and `Pipeline Observability` dashboard follow metrics contract 1.1.0 (pipeline-observability 20.3).
- **Observability (Prometheus):** four alert rules in `deployments/prometheus/rules/pipeline-alerts.yml`, evaluated by Prometheus only (no Alertmanager, no delivery): `CircuitBreakerOpen` (critical, `state="open"` for 5m), `AiAnalysisSlowP95` (warning, p95 of `outcome="success"` above 30 s for 10m), `MessagingHandoffFailures` (warning, `increase` over 15m) and `HealthyVerdictPersistenceFailures` (critical, Route L, `increase` over 15m). `promtool test rules` cases in `deployments/prometheus/tests/`; the overlay mounts `rules/` read-only (pipeline-observability 20.4). Known limits are documented in `deployments/README.md`: no alert when the series disappear, `half_open` resets the 5m period, asynchronous producer failures (TD-1) are not covered, and `increase()` alerts resolve without implying recovery.
- **Tooling:** `scripts/check-dashboard-contract.py` validates the dashboard queries against the contract, with a mutation self-test; `scripts/check-alert-rules-contract.py` does the same for the alert rules; both `security-audit.sh` scripts audit the overlay and the rules mount.
- **Contracts:** metrics contract `docs/contracts/pipeline-metrics.v1.yaml` 1.1.2 (1.1.1 and 1.1.2 are editorial, with no change to metrics, labels, types, units, buckets or budgets). Content: own metrics with closed label sets and `maxLabelCombinations`; framework families with availability (`VERIFIED`/`UNVERIFIED`) and series budgets (Resilience4j 72, `process_*` 8, `system_*` 4; the others not yet approved); client-observed Kafka lag only (pipeline-observability 20.0, 20.2.8–20.2.9).
- **Tests:** contract conformance tests reading the contract with SnakeYAML, on `SimpleMeterRegistry` and on a real `/actuator/prometheus` scrape in the Prometheus text 0.0.4 and OpenMetrics 1.0.0 formats; approved series budgets; `metricsMeasurement` Gradle task (JUnit tag `measurement`, excluded from `test`) measuring the exported families with an embedded Kafka broker (pipeline-observability 20.2.7–20.2.9).
- **CI:** changes under `docs/contracts/**` trigger the backend pipeline.
- **Tests:** `integrationTest` Gradle task (JUnit tag `integration`, excluded from `test`) running against a real OpenSearch `2.18.0` container pinned by digest (Testcontainers `GenericContainer`).
- **CI:** `persistence-integration-pipeline` job (isolated, not a required check) running `integrationTest`. First run succeeded on PR #9 (run `52559198561`).

### Known limitations
Accepted limitations of the OpenSearch persistence reliability work, verbatim (section references point to that spec's `design.md`). Route L has no automatic and no manual recovery, and the counter has no operational export before Phase 20.

| ID | Limitation | Source |
|----|------------|--------|
| KL-1 | A remediation can finish successfully without its `HEALTHY` document being persisted if OpenSearch fails. There is no automatic recovery and no manual recovery defined in this scope. Visibility: ERROR structured log and counter. | H-14 |
| KL-2 | The Route L counter is verified by tests only; no operational metric export exists until Phase 20. The structured log is the only operational signal. **Update (Phase 20, pipeline-observability 20.1–20.4):** the counter and the other pipeline metrics are now exported on `/actuator/prometheus` (management port 8083, Docker network only). The optional Prometheus and Grafana overlay scrapes them and shows them on a dashboard (20.3), and the alert rule `HealthyVerdictPersistenceFailures` (20.4) is raised when the counter increases within 15 minutes. Alerts are evaluated by Prometheus only, with no notification delivery. The alert resolves when its window passes, which does not mean the `HEALTHY` document exists, and nothing is raised while the series are absent; where the overlay is not running, the structured log remains the only signal. | H-10 |
| KL-3 | The HTTP response to a persistence failure on the REST dismiss path is whatever the existing configuration produces; this spec neither specifies nor changes it. | H-11 |
| KL-4 | Other `Instant.now()` calls in `RemediationOrchestrator` stay on the system clock. | H-12 |
| KL-5 | The REST 404/409 semantics of dismiss are not reflected in OpenAPI (no `dismiss` operation). Independent contract debt, not part of this feature. | OpenAPI review |
| KL-6 | The 15 s retry window is an initial limit, not a synchronization guarantee between consumer groups; recovery after exhaustion is an explicit replay; systemic 401/403 handling belongs to the Kafka spec. | H-6 |
| KL-7 | A client translation failure (F-4) loses the HTTP status and the error type and is treated as Unclassified and Transient (§5.4). A persistent 401/403 with a body of that shape is retried until the Kafka policy is exhausted, then goes to the dead-letter topic; the identification is pinned to `spring-data-opensearch 1.8.1`; diagnostics cannot show the real status. | H-15 |

DLQ metrics and the Kafka exporter with broker lag and retained dead-letter records, planned within the observability work, are deferred and not implemented. They are handed over, together with TD-1, TD-2 and K-1…K-5 below, to the future Kafka reliability spec.
Asynchronous Kafka publication failures (TD-1), the interim retry and dead-letter behavior of `KafkaErrorHandlerConfig` (TD-2) and the dead-letter naming, backoff and provisioning issues K-1…K-5 are handed over to a future Kafka reliability spec. The missing OpenAPI operation for dismiss (KL-5) is independent contract debt.

## [0.1.0-beta.2] - 2026-07-31
### Added
- **E2E Validation:** Playwright suite (`ui/e2e`: dashboard, navigation, error states, remediation) executed through `make test-e2e` against `deployments/docker-compose.e2e.yaml`, with a `mock-ai-server` and `scripts/seed-kafka-events.sh` for deterministic event seeding.
- **CI:** `e2e-pipeline` job (push events only) running the Playwright suite.
- **Resilience:** Kafka consumer error handler (`KafkaErrorHandlerConfig`) configured with exponential retry and a dead letter publishing recoverer. Operational DLQ behavior (failed messages actually reaching a dead letter topic) is not yet verified.
- **Frontend:** React `ErrorBoundary` wrapping the analysis list and the audit log view.
### Changed
- Domain services are instantiated through explicit bean configuration (`DomainServiceBeansConfig`) instead of stereotype annotations; Jackson annotations were moved out of the domain model into a mixin.
- CI path filters adjusted so that changes under the relevant directories trigger the correct pipelines.
### Security
- OpenSearch container image pinned by SHA-256 digest in `docker-compose.yaml`.

## [0.1.0-beta.1] - 2026-07-31

### Added

- **Ingestion Layer:** Kubernetes Informer-based Pod event collector (`k8s-collector`) streaming real-time cluster state changes via Spring Boot and the official K8s Java client.
- **Streaming Layer:** Apache Kafka backbone (KRaft mode) with `k8s-pod-events` and `ai-analysis-events` topics for fully decoupled event routing.
- **AI Analysis Engine:** Structured AI reasoning service (`ai-analyzer`) powered by Ollama with schema-enforced JSON output, SRE system prompt, and defensive markdown-fence stripping.
- **Storage Layer:** OpenSearch persistence for AI analysis reports with idempotent document indexing and historical querying.
- **Context History:** Intelligent correlation injecting previous analysis verdicts into the LLM prompt for cross-reference and regression detection.
- **Multi-Model Support (BYOK):** Dynamic AI provider routing between local Ollama and external OpenAI-compatible endpoints via `platform.ai.provider` configuration.
- **MCP Intelligence Layer:** Model Context Protocol server exposing read-only Kubernetes tools (`describe_pod`, `get_events`, `get_logs`) via JSON-RPC 2.0 for enriched root-cause analysis.
- **MCP Write-Back Tools:** Strictly-typed mutation operations (`restart_deployment`, `scale_deployment`, `fix_container_image`) with RBAC simulation and idempotency guarantees.
- **Automated Remediation:** One-click cluster repair from the Observability UI through `RemediationPort` orchestration with dedicated Mutation Circuit Breaker.
- **Analysis Lifecycle Management:** State machine (PENDING → DISMISSED/REMEDIATED) enabling operators to dismiss analysis cards with audit trail.
- **Audit Log:** Paginated historical query endpoint (`GET /api/v1/analyses/history`) for resolved analyses with `modelUsed` LLM tracking.
- **Observability UI:** React + TypeScript + TanStack Query dashboard with real-time polling, namespace/pod filtering, AI diagnosis cards, remediation buttons, and audit log tab.
- **Chaos Validation:** Three canonical failure injection scenarios (CrashLoopBackOff, OOMKilled, ImagePullBackOff) for E2E pipeline validation.
- **CI/CD Pipeline:** GitHub Actions workflow with SHA-pinned actions, Java 21 Temurin, Gradle cache, and Trivy filesystem vulnerability scanning.
- **RFC 7807 Error Surfaces:** Centralized `GlobalExceptionHandler` producing machine-readable Problem Detail responses for all REST error conditions.
- **Contract-First Design:** JSON Schema contracts (`k8s-event.v1.json`, `ai-analysis.v1.json`) and OpenAPI spec (`openapi-ai-analyzer.v1.yaml`) governing all data flows.

### Changed

- Reorganized all services into Clean Architecture hexagonal layers (domain → service → infrastructure) with strict domain purity enforcement via ArchUnit.
- Migrated from `@Component`-annotated adapters to `@Bean`-based provider routing with `@ConditionalOnProperty` mutual exclusivity.

### Security

- SHA-256 pinning for all container images and GitHub Actions (no mutable tags).
- Non-root container execution across all Dockerfiles.
- RBAC simulation layer for MCP write-back tool authorization.
- Trivy CRITICAL/HIGH severity gate in CI with `exit-code: 1` fail policy.
- Zero-CORS containerized operation via Nginx reverse-proxy.
- Secrets isolation via environment variable placeholders (never hardcoded).

[0.1.0-beta.2]: https://github.com/antonalag/k8s-ai-driven-event-pipeline/releases/tag/v0.1.0-beta.2
[0.1.0-beta.1]: https://github.com/antonalag/k8s-ai-driven-event-pipeline/releases/tag/v0.1.0-beta.1
