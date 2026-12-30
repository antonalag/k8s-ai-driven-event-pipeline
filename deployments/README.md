# deployments/

Infrastructure-as-Code manifests for local development and chaos testing.

---

## Directory Structure

```
deployments/
├── docker-compose.yaml          # Global orchestration (includes all services)
├── docker-compose/
│   └── docker-compose.yml       # Kafka infrastructure (KRaft mode)
├── docker-compose.observability.yaml  # Opt-in overlay: Prometheus + Grafana (profile `observability`)
├── prometheus/
│   ├── prometheus.yml           # Scrape configuration (ai-analyzer:8083/actuator/prometheus) and rule_files
│   ├── rules/pipeline-alerts.yml        # Four alert rules (no Alertmanager)
│   └── tests/pipeline-alerts.test.yml   # promtool test rules (outside rules/ on purpose)
├── grafana/
│   ├── provisioning/            # Provisioned datasource and dashboard provider
│   └── dashboards/              # Provisioned dashboard (pipeline-overview.json)
├── chaos/
│   ├── namespace.yaml           # chaos-validation namespace
│   ├── crashloop-pod.yaml       # CrashLoopBackOff injection
│   ├── oomkilled-pod.yaml       # OOMKilled injection
│   ├── imagepull-pod.yaml       # ImagePullBackOff injection
│   ├── golden-path-deployment.yaml  # Demo scenario (Deployment-level for mutation tools)
│   └── Makefile                 # Chaos lifecycle helpers
├── k8s/                         # (Reserved for production K8s manifests)
├── security-audit.sh            # Container security audit (static + runtime, incl. observability overlay)
└── smoke-test.sh                # Platform smoke test
```

---

## Docker Compose — Local Platform

### Services

| Service | Image | Port | Role |
|---------|-------|------|------|
| `kafka` | `confluentinc/cp-kafka:7.6.1` (SHA-256 pinned) | 9092 (host), 29092 (internal) | Event streaming backbone (KRaft mode, no ZooKeeper) |
| `kafka-init` | Same as above | — | One-shot topic creator (`k8s-pod-events`, `ai-analysis-events`, 3 partitions each) |
| `opensearch` | `opensearchproject/opensearch:2.18.0` | 9200 | AI analysis report persistence and historical querying |
| `k8s-collector` | Built from `services/k8s-collector/Dockerfile` | 8081 | Kubernetes Informer → Kafka event producer |
| `mcp-server` | Built from `services/mcp-server/Dockerfile` | 3001 | MCP intelligence layer — live K8s context via JSON-RPC 2.0 |
| `ai-analyzer` | Built from `services/ai-analyzer/Dockerfile` | 8082 | AI reasoning engine + REST API |
| `observability-ui` | Built from `ui/Dockerfile` | 3000 | Frontend dashboard (Nginx) |

### Networking

All services communicate over a shared `platform-net` bridge network. The UI's Nginx reverse-proxy routes `/api/` to `ai-analyzer:8082` internally, eliminating CORS in container mode.

The `k8s-collector` and `mcp-server` both mount `~/.kube/config` read-only and use startup scripts that rewrite `0.0.0.0`/`127.0.0.1` server addresses to `host.docker.internal` for Docker network reachability. The `extra_hosts: host.docker.internal:host-gateway` directive ensures the host machine is resolvable from inside containers. TLS hostname verification is skipped (k3d certs don't include `host.docker.internal` as SAN).

### Kafka Configuration (KRaft)

- **Mode:** Combined broker + controller (single node)
- **Cluster ID:** Static base64 UUID for reproducibility
- **Topics:** `k8s-pod-events` (3 partitions), `ai-analysis-events` (auto-created by Spring Kafka)
- **Retention:** 24 hours, 100 MB segment size
- **Security:** `no-new-privileges`, memory-bounded (1 GB limit)

### Commands

```bash
# Start the full platform
docker compose -f deployments/docker-compose.yaml --env-file .env up --build -d

# Stop and clean volumes
docker compose -f deployments/docker-compose.yaml down -v --remove-orphans

# View Kafka topics
docker exec kafka kafka-topics --bootstrap-server localhost:9092 --list

# Consume from topic (debugging)
docker exec kafka kafka-console-consumer \
  --bootstrap-server localhost:9092 \
  --topic k8s-pod-events \
  --from-beginning --max-messages 5
```

---

## Observability — Prometheus and Grafana (opt-in)

Prometheus and Grafana live in `docker-compose.observability.yaml`. The overlay is **not** included from `docker-compose.yaml` and its services sit behind the `observability` profile, so the regular stack, the smoke tests and CI never need its variables.

| Service | Image (tag@digest) | Access | Native user |
|---------|--------------------|--------|-------------|
| `prometheus` | `prom/prometheus:v3.13.7@sha256:51c6c8c4…a973b9` (3.13 LTS) | none from the host (`platform-net` only) | `65534` (nobody) |
| `grafana` | `grafana/grafana:13.4.1@sha256:57335446…1263a7` (OSS) | `http://127.0.0.1:3002` (loopback only) | `472` |

Both run with `read_only`, `no-new-privileges` and a 512M memory limit. Prometheus data lives in the `prometheus-data` volume, Grafana data in `grafana-data`. Prometheus scrapes `ai-analyzer:8083/actuator/prometheus` (management port, never published) every 15 s and keeps `${PROMETHEUS_RETENTION:-7d}` of data. Alert rules are loaded from `rules/` (mounted `:ro`); no Alertmanager exists (see Alert rules below).

### Credentials

There is no default Grafana password. `GF_SECURITY_ADMIN_PASSWORD` is mandatory (`${GF_SECURITY_ADMIN_PASSWORD:?}`): Compose refuses to load the overlay while it is unset or empty. Set it in your local, untracked `.env` or export it in the shell; `.env.example` carries only an empty placeholder. Compose interpolates every file it loads, even for inactive profiles, which is why the overlay is a separate file and must never be merged into the main one.

### Commands

Always pass the same files and the profile for start and stop:

```bash
export GF_SECURITY_ADMIN_PASSWORD='<choose-a-strong-password>'
OBS="-f deployments/docker-compose.yaml -f deployments/docker-compose.observability.yaml --profile observability --env-file .env"
# Start the platform with Prometheus and Grafana
docker compose $OBS up -d --build --wait
# Stop (keeps prometheus-data and grafana-data)
docker compose $OBS down
# Stop and delete all volumes, including prometheus-data and grafana-data
docker compose $OBS down -v --remove-orphans
```

Behavior verified in an isolated Compose project:

- `down` without `--profile observability` leaves `prometheus` and `grafana` running.
- `make down` (`down -v --remove-orphans` on the main file only) removes the two containers as orphans but **keeps** `prometheus-data` and `grafana-data`; remove them with the last command above.

### Dashboard

Grafana provisions the datasource `Prometheus` (uid `prometheus`) and the dashboard `Pipeline Observability` (`pipeline-overview.json`). The panels follow the metrics contract `docs/contracts/pipeline-metrics.v1.yaml`. Reading notes:

- AI latency percentiles are `NaN` when the window has no samples, and are not resolved above 60 s (no AI timeout exists).
- `processed` means the verdict hand-off returned; it is not a broker acknowledgement, and an asynchronous send failure reported later is not reflected.
- Consumer lag is observed by the ai-analyzer client, not by the broker. It appears only after the 60 s metrics refresh, and the absence of a series is not zero lag.

### Alert rules

`deployments/prometheus/rules/pipeline-alerts.yml` defines four alerts, evaluated every 15 s by Prometheus and visible through its API (`/api/v1/rules`, `/api/v1/alerts`) and UI (`/rules`, `/alerts`; the UI is not published to the host). The four rules are also listed, read-only, in Grafana (Alerting → Alert rules) through the provisioned Prometheus datasource: they are data-source-managed rules, so Grafana only displays them and neither manages nor evaluates them. While they are inactive, the `{{ $labels.* }}` templates of their annotations appear unrendered. No Grafana alert panel was added. **No Alertmanager and no notification delivery exist**: the alerts only change state.

| Alert | Expression | `for` | Severity |
|-------|------------|-------|----------|
| `CircuitBreakerOpen` | `max by (application, name) (resilience4j_circuitbreaker_state{state="open"}) == 1` | 5m | critical |
| `AiAnalysisSlowP95` | p95 of `pipeline_ai_analysis_duration_seconds_bucket{outcome="success"}` by `provider` over 5m, `> 30` | 10m | warning |
| `MessagingHandoffFailures` | `increase(pipeline_messaging_handoff_failures_total[15m]) > 0` | none | warning |
| `HealthyVerdictPersistenceFailures` | `increase(pipeline_remediation_verdict_persistence_failures_total[15m]) > 0` (HEALTHY verdict persistence only) | none | critical |

Known limitations:

- **No alert when the series disappear.** If `ai-analyzer` or its scrape target is down, the expressions are empty and nothing fires. Absence is not "closed" and not "healthy". There is deliberately no target-availability alert.
- **`open` to `half_open` resets the `for` period.** A breaker that is retried periodically can leave `open` before 5 minutes elapse and never fire; an idle breaker stays `open` and fires.
- **AI latency:** only completed attempts with `outcome="success"` are measured. Calls that never return (there is no AI timeout), errors and fallbacks leave no sample; without observations the quantile is `NaN` and nothing fires. Attempts above 60 s are reported as 60.
- **Hand-off failures are synchronous only.** An asynchronous Kafka send failure, reported after the call returned, is neither propagated nor counted. Counts are per attempt; redeliveries count again.
- **Alerts built on `increase()` resolve when the 15 minute window passes.** That is not a recovery signal. In particular, a resolved `HealthyVerdictPersistenceFailures` does not guarantee that the HEALTHY document exists (nothing recreates a missing document, automatically or manually).

Validation, with the pinned image and no Alertmanager:

```bash
IMG=prom/prometheus:v3.13.7@sha256:51c6c8c4b7866c76507995b1a16559e32ea8e96a75f77aba60d681ff40a973b9
D="$PWD/deployments/prometheus"
docker run --rm --entrypoint /bin/promtool -v "$D/rules:/etc/prometheus/rules:ro" $IMG check rules /etc/prometheus/rules/pipeline-alerts.yml
docker run --rm --entrypoint /bin/promtool -v "$D:/w:ro" -w /w/tests $IMG test rules pipeline-alerts.test.yml
docker run --rm --entrypoint /bin/promtool -v "$D/prometheus.yml:/etc/prometheus/prometheus.yml:ro" -v "$D/rules:/etc/prometheus/rules:ro" $IMG check config /etc/prometheus/prometheus.yml
python3 scripts/check-alert-rules-contract.py --self-test   # rules versus the contract, with mutations
```

`rule_files` is a glob: if the `rules/` mount were missing, Prometheus would load zero rules without an error. `security-audit.sh` checks the mount and, at runtime, that four alerting rules are loaded.

### Static checks

```bash
python3 scripts/check-dashboard-contract.py              # dashboard versus the contract
python3 scripts/check-dashboard-contract.py --self-test  # plus controlled mutations that must be rejected
docker run --rm --entrypoint /bin/promtool \
  -v "$PWD/deployments/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro" \
  prom/prometheus:v3.13.7@sha256:51c6c8c4b7866c76507995b1a16559e32ea8e96a75f77aba60d681ff40a973b9 \
  check config /etc/prometheus/prometheus.yml
```

The checker needs Python 3 and PyYAML (`python3-yaml`) and is run by hand; no CI job runs it.

---

## Chaos Injection Manifests

All manifests target the `chaos-validation` namespace and use SHA-256 pinned images.

| Manifest | Failure Mode | Mechanism |
|----------|-------------|-----------|
| `crashloop-pod.yaml` | `CrashLoopBackOff` | Container exits immediately (invalid command) |
| `oomkilled-pod.yaml` | `OOMKilled` | Memory limit exceeded by stress workload |
| `imagepull-pod.yaml` | `ImagePullBackOff` | Non-existent image tag |
| `golden-path-deployment.yaml` | `ImagePullBackOff` | Deployment-level (supports mutation tools for remediation) |

### Applying Chaos

```bash
# Create namespace (idempotent)
kubectl apply -f deployments/chaos/namespace.yaml

# Inject a specific failure
kubectl apply -f deployments/chaos/crashloop-pod.yaml

# Watch pod state
kubectl get pods -n chaos-validation -w

# Clean up
kubectl delete -f deployments/chaos/crashloop-pod.yaml
```

### Golden Path Demo (Full Pipeline)

```bash
# Inject → observe → remediate → verify
kubectl apply -f deployments/chaos/golden-path-deployment.yaml
# Open http://localhost:3000 and wait for AI diagnosis
# Click [Apply Recommended Fix]
kubectl get pods -n chaos-validation  # Pod should be Running
```

---

## Security Hardening

All containers in the Compose stack enforce:

- `read_only: true` filesystem (writable only via explicit `tmpfs` mounts)
- `no-new-privileges:true` security option
- `user: "1000:1000"` (non-root execution)
- Memory limits and reservations
- Healthchecks with start period grace
