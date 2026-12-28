# Roadmap: Feature Evolution

Este documento define las fases futuras del proyecto, priorizadas por **impacto técnico** y **valor demostrativo**. El objetivo no es "ir a producción" — es construir un portfolio project que demuestre profundidad de ingeniería y explore tecnologías interesantes.

**Estado actual:** v0.1.0-beta.2 — 19 fases completadas (milestones 1–52) y 4 milestones posteriores sin fase asignada (53–56: gobernanza y release, reestructuración de paquetes, remediación de cumplimiento y validación E2E con Playwright). El pipeline E2E con Playwright está implementado y el job de CI `e2e-pipeline` se ejecutó satisfactoriamente en los runs `30624803886` (commit `780520b`) y `52344918150` (commit `c0025cb`); ver M56. Detalle y evidencias en `docs/system.spec.md`.

---

## Filosofía de priorización

| Categoría | Fases | Criterio |
|-----------|-------|----------|
| 🟣 Fun & High-value | 20 (Métricas), 21 (Notificaciones), 22 (SSE), 23 (AI Eval) | Alto impacto visual en demos, demuestra habilidades inmediatamente |
| 🟡 Engineering Depth | 24 (Plugins), 25 (Multi-cluster) | Profundidad arquitectónica, demuestra pensamiento en sistemas distribuidos |
| ⚪ Completeness | 26 (Auth), 27 (Helm) | Necesario para "completitud" pero no emocionante de implementar ni demostrar |

---

## Phase 20 — Observabilidad & Métricas (Prometheus + Grafana)

**Por qué ahora:** Añade un stack de monitorización profesional. Impresionante en demos — muestra los internals del pipeline en dashboards en tiempo real. El pipeline se observa a sí mismo.

**Objetivo:** Visibilidad total de Kafka lag, latencia del ai-analyzer, estado de circuit breakers, y conteo de mensajes en DLQ.

**Componentes:**

| Feature | Descripción |
|---------|-------------|
| Prometheus metrics endpoint | Exponer métricas de Spring Boot Actuator + custom metrics (events processed, analysis latency, CB state transitions) |
| Grafana dashboard | Pre-configurado con paneles: event throughput, AI response time p50/p95, CB open/close rate, DLQ message count |
| Alerting rules | Alerts básicas: DLQ growing, CB stuck open >5min, ai-analyzer response time >30s |

**Archivos a crear:**
- `services/ai-analyzer/src/.../infrastructure/config/MetricsConfig.java`
- `deployments/grafana/` (dashboards JSON provisioning)
- `deployments/prometheus/prometheus.yml`
- Docker Compose services: prometheus, grafana

**Dependencias:** Ninguna — puede implementarse de forma independiente.

**Criterio de completitud:** Grafana muestra métricas reales del pipeline corriendo en Docker Compose.

---

## Phase 21 — Notificaciones en Tiempo Real (Slack/Discord Webhooks)

**Por qué ahora:** Cierra el feedback loop humano. El pipeline pasa de ser un dashboard pasivo a alertar proactivamente — enorme valor de demo con relativamente poco esfuerzo técnico.

**Objetivo:** Alertar proactivamente cuando se detecta un fallo crítico, sin que el operador esté mirando el dashboard.

**Componentes:**

| Feature | Descripción |
|---------|-------------|
| NotificationPort (domain) | Puerto abstracto con método `notify(AiAnalysis analysis)` |
| Slack adapter | Webhook que envía resumen del diagnóstico + link al dashboard |
| Discord adapter | Alternativa a Slack — más accesible para proyectos personales, sin necesidad de workspace corporativo |
| Notification rules | Configuración: qué verdicts disparan notificación (solo CRITICAL, o todo) |
| Cooldown | Evitar spam: max 1 notificación por deployment cada 15min |

**Archivos a crear:**
- `domain/port/outbound/NotificationPort.java`
- `infrastructure/adapter/outbound/notification/slack/SlackNotificationAdapter.java`
- `infrastructure/adapter/outbound/notification/discord/DiscordNotificationAdapter.java`
- `infrastructure/config/bean/NotificationConfig.java`
- `infrastructure/config/properties/NotificationProperties.java`

**Dependencias:** Ninguna — integración standalone vía webhook HTTP.

**Criterio de completitud:** Un fallo inyectado con chaos pods genera un mensaje en un canal de Slack/Discord con el diagnóstico y link al dashboard.

---

## Phase 22 — Streaming Intelligence (WebSocket/SSE)

**Por qué ahora:** Las actualizaciones en tiempo real hacen que las demos sean dramáticamente más impresionantes. Los eventos aparecen instantáneamente en lugar de esperar al polling de 5 segundos. La diferencia visual es inmediata.

**Objetivo:** Reemplazar el polling de 5s del frontend con push en tiempo real.

**Componentes:**

| Feature | Descripción |
|---------|-------------|
| SSE endpoint | `GET /api/v1/analyses/stream` con Server-Sent Events |
| Real-time card updates | Nuevas cards aparecen instantáneamente sin esperar al poll |
| Status transitions live | Ver el estado cambiar (PENDING → REMEDIATED) en tiempo real |
| Connection status indicator | UI muestra si está conectado al stream o en fallback polling |
| Fallback to polling | Si SSE se desconecta, volver a polling 5s automáticamente |

**Archivos a crear:**
- `infrastructure/adapter/inbound/web/sse/AnalysisSseController.java`
- `ui/src/api/useAnalysisStream.ts` (EventSource hook)
- Nginx config: SSE-compatible headers (no buffering)

**Dependencias:** Ninguna — puede coexistir con el polling actual como upgrade progresivo.

**Criterio de completitud:** Un evento inyectado aparece en el dashboard en <2 segundos sin polling.

---

## Phase 23 — AI Model Evaluation & Prompt Engineering Lab

**Por qué ahora:** Demuestra rigor en ingeniería de IA. Muestra que no solo "vibe codeas" con LLMs — mides, comparas, e iteras de forma controlada. Diferenciador enorme en un portfolio.

**Objetivo:** Medir objetivamente qué tan buenas son las respuestas del LLM y poder iterar sobre los prompts de forma controlada.

**Componentes:**

| Feature | Descripción |
|---------|-------------|
| Prompt versioning | Almacenar versiones de prompts con ID versionado, no hardcoded en código |
| Evaluation dataset | 20-30 pares (evento, diagnóstico esperado) como ground truth |
| Scoring pipeline | Script que corre el modelo contra el dataset y puntúa: precisión de verdict, calidad de acciones |
| A/B testing | Correr 2 versiones de prompt simultáneamente y comparar resultados |
| Model comparison | Métricas: Ollama llama3.1 vs GPT-4o vs Claude en el mismo dataset |

**Archivos a crear:**
- `eval/` (directorio de evaluación)
- `eval/dataset/` (pares input/expected output)
- `eval/run-eval.sh` (script de evaluación)
- `eval/prompts/` (versiones versionadas de prompts)
- `eval/results/` (reportes de scoring)

**Dependencias:** Ninguna técnica directa. Requiere acceso a los modelos que quieras evaluar.

**Criterio de completitud:** Un script produce un reporte comparativo de precisión entre 2+ modelos/prompts contra el dataset de evaluación.

---

## Phase 24 — Plugin Architecture: Beyond Pods

**Por qué ahora:** Extiende el alcance de la plataforma. Monitorizar Deployments, Jobs, Nodes demuestra que la arquitectura es genuinamente extensible — no un demo de un solo truco.

**Objetivo:** Extender el pipeline más allá de Pods — monitorizar Deployments, StatefulSets, Jobs, CronJobs, Nodes.

**Componentes:**

| Feature | Descripción |
|---------|-------------|
| Resource type registry | Configuración de qué resources watches el collector |
| Event schema v2 | Generalizar `KubernetesEvent` a resource-agnostic con campo `resourceKind` |
| AI prompt adapters | Prompts específicos por tipo de recurso (un Node OOM ≠ Pod OOM) |
| MCP tool extension | Nuevos tools: `describe_deployment`, `describe_node`, `get_node_conditions` |
| UI resource tabs | Filtrar por tipo de recurso en el dashboard |

**Impacto en schemas:**
- `specs/schemas/k8s-event.v2.json` — campo `resourceKind` (Pod, Deployment, Node, Job...)
- Nuevos prompts por resource type
- MCP Server: nuevos tool handlers

**Dependencias:** Ninguna bloqueante. El schema v2 se comparte con Phase 25 (Multi-cluster).

**Criterio de completitud:** El collector detecta un Job fallido, el pipeline lo analiza con un prompt específico para Jobs, y el dashboard muestra la card con recomendaciones relevantes a Jobs.

---

## Phase 25 — Multi-Cluster Intelligence

**Por qué ahora:** Feature de nivel enterprise. Demuestra pensamiento en sistemas distribuidos, pero requiere evolución significativa del schema de datos.

**Objetivo:** Monitorizar más de un cluster Kubernetes desde la misma instancia del pipeline.

**Componentes:**

| Feature | Descripción |
|---------|-------------|
| Cluster registry | Configuración multi-kubeconfig en el k8s-collector (watch N clusters simultáneamente) |
| Cluster ID en eventos | Extender `KubernetesEvent` con campo `clusterId` para correlación |
| UI cluster selector | Filtro por cluster en el dashboard (dropdown en FilterBar) |
| MCP routing | El MCP Server enruta tools al cluster correcto según `clusterId` |

**Impacto en schemas:**
- `specs/schemas/k8s-event.v2.json` — nuevo campo `clusterId`
- `specs/schemas/ai-analysis.v2.json` — nuevo campo `clusterId`
- OpenSearch: nuevo campo keyword para filtrado

**Dependencias:** Phase 24 (Plugins) comparte el schema v2 del evento. No es bloqueante pero se beneficia de hacerla después.

**Criterio de completitud:** El dashboard muestra eventos de 2 clusters distintos con filtro selector.

---

## Phase 26 — Autenticación & Control de Acceso

**Por qué ahora:** Capa de seguridad. Importante para completitud del proyecto pero no es emocionante de implementar ni demostrar.

**Objetivo:** Proteger la API y el dashboard con autenticación, y que las acciones de remediation requieran autorización real.

**Componentes:**

| Feature | Descripción |
|---------|-------------|
| OAuth2/OIDC integration | Login via GitHub, Google, o corporate IdP |
| JWT validation | Spring Security filter en ai-analyzer REST surface |
| Role-based actions | Solo `admin` puede ejecutar remediations; `viewer` puede ver pero no actuar |
| Audit identity | Quién ejecutó cada remediation/dismiss (userId en los eventos) |
| UI auth flow | Login page + protected routes + token refresh |

**Archivos a crear:**
- `services/ai-analyzer/src/.../infrastructure/config/SecurityConfig.java`
- `ui/src/auth/` (AuthProvider, ProtectedRoute, LoginPage)
- `specs/openapi-ai-analyzer.v2.yaml` (security schemes)

**Dependencias:** Ninguna técnica, pero impacta TODOS los endpoints existentes.

**Criterio de completitud:** Un usuario no autenticado recibe 401; un viewer autenticado no puede ejecutar POST /remediations (403); un admin sí puede.

---

## Phase 27 — Kubernetes-Native Deployment (Helm Charts)

**Por qué ahora:** El momento "eat your own dogfood" — desplegar la herramienta de monitorización de K8s... en K8s. Poético, pero no prioritario para aprender o demostrar.

**Objetivo:** Desplegar el pipeline completo en un cluster Kubernetes real (no solo Docker Compose local).

**Componentes:**

| Feature | Descripción |
|---------|-------------|
| Helm chart: ai-analyzer | Values.yaml con configuración externalizable, probes, resource limits |
| Helm chart: k8s-collector | ServiceAccount + RBAC ClusterRole para watch pods |
| Helm chart: mcp-server | Con NetworkPolicy restrictiva (solo ai-analyzer → mcp-server) |
| Helm chart: observability-ui | Ingress con TLS |
| Helm umbrella chart | Un solo `helm install` despliega todo |
| Kustomize overlays | dev / staging / prod con diferentes resource limits y replicas |

**Archivos a crear:**
- `deployments/helm/` (chart structure)
- `deployments/helm/charts/ai-analyzer/`
- `deployments/helm/charts/k8s-collector/`
- `deployments/helm/charts/mcp-server/`
- `deployments/helm/charts/observability-ui/`

**Dependencias:** Phase 26 (Auth) es recomendable antes de exponer en un cluster real.

**Criterio de completitud:** `helm install pipeline ./deployments/helm` despliega todo el stack en un cluster kind/minikube con todos los pods Running.

---

## Hitos de release

| Version | Contenido | Temática |
|---------|-----------|----------|
| `v0.2.0-beta.1` | Phase 20 (Métricas) | El pipeline se observa a sí mismo |
| `v0.3.0-beta.1` | Phase 21 + 22 (Notificaciones + SSE) | Proactivo y en tiempo real |
| `v0.4.0-beta.1` | Phase 23 + 24 (AI Eval + Plugins) | Ingeniería de IA y extensibilidad |
| `v1.0.0` | Phase 25 + 26 + 27 (Multi-cluster + Auth + Helm) | Enterprise-grade completitud |
