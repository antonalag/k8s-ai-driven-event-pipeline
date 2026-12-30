#!/usr/bin/env bash
# ──────────────────────────────────────────────────────────────────────────────
# Security Compliance Audit Script — Phase 14 / Task 7.2
#
# Validates container security hardening across all platform services.
#
# Two modes:
#   1. STATIC analysis — runs against files, no Docker required
#   2. RUNTIME checks — requires running containers (auto-skipped if not up)
#
# Usage:
#   ./deployments/security-audit.sh              # Full audit (static + runtime)
#   ./deployments/security-audit.sh --static-only  # Static checks only
#
# Validates Requirements: 6.1, 6.2, 6.3, 6.5, 6.6, 6.7, 6.8
#
# Exit codes:
#   0 — All executed checks passed
#   1 — One or more checks failed
# ──────────────────────────────────────────────────────────────────────────────

set -uo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PASS=0
FAIL=0
SKIP=0
STATIC_ONLY="${1:-}"

# Colors
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
CYAN='\033[0;36m'
NC='\033[0m'

pass() {
  echo -e "  ${GREEN}✅ PASS${NC}: $1"
  PASS=$((PASS + 1))
}

fail() {
  echo -e "  ${RED}❌ FAIL${NC}: $1"
  FAIL=$((FAIL + 1))
}

skip() {
  echo -e "  ${YELLOW}⏭  SKIP${NC}: $1"
  SKIP=$((SKIP + 1))
}

header() {
  echo ""
  echo -e "${CYAN}───────────────────────────────────────────────────────────────${NC}"
  echo -e "${CYAN}  $1${NC}"
  echo -e "${CYAN}───────────────────────────────────────────────────────────────${NC}"
}

# ──────────────────────────────────────────────────────────────────────────────
# STATIC ANALYSIS — Can run without Docker
# ──────────────────────────────────────────────────────────────────────────────

header "1. SHA-256 Image Pinning Audit (Req 6.8)"

# Check all Dockerfiles
DOCKERFILES=(
  "$REPO_ROOT/ui/Dockerfile"
  "$REPO_ROOT/services/ai-analyzer/Dockerfile"
)

for dockerfile in "${DOCKERFILES[@]}"; do
  rel_path="${dockerfile#$REPO_ROOT/}"
  if [ ! -f "$dockerfile" ]; then
    fail "$rel_path — file not found"
    continue
  fi

  from_total=$(grep -c '^FROM ' "$dockerfile")
  from_pinned=$(grep -cE '^FROM .+@sha256:[a-f0-9]{64}' "$dockerfile" || true)

  if [ "$from_pinned" -eq "$from_total" ] && [ "$from_total" -gt 0 ]; then
    pass "$rel_path — all $from_total FROM directives use @sha256: pinning"
  else
    fail "$rel_path — $from_pinned of $from_total FROM directives use @sha256: pinning"
    # Show the offending lines
    grep '^FROM ' "$dockerfile" | grep -v '@sha256:' | while read -r line; do
      echo -e "       ${RED}→ $line${NC}"
    done
  fi
done

# Check compose image fields
COMPOSE_KAFKA="$REPO_ROOT/deployments/docker-compose/docker-compose.yml"
if [ -f "$COMPOSE_KAFKA" ]; then
  image_total=$(grep -cE '^\s+image:' "$COMPOSE_KAFKA" || true)
  image_pinned=$(grep -cE '^\s+image:.*@sha256:[a-f0-9]{64}' "$COMPOSE_KAFKA" || true)

  if [ "$image_pinned" -eq "$image_total" ] && [ "$image_total" -gt 0 ]; then
    pass "docker-compose/docker-compose.yml — all $image_total image fields use @sha256: pinning"
  else
    fail "docker-compose/docker-compose.yml — $image_pinned of $image_total image fields use @sha256: pinning"
  fi
else
  fail "docker-compose/docker-compose.yml — file not found"
fi

# ──────────────────────────────────────────────────────────────────────────────

header "2. no-new-privileges Security Option (Req 6.7)"

COMPOSE_GLOBAL="$REPO_ROOT/deployments/docker-compose.yaml"

# Application services that MUST have no-new-privileges
APP_SERVICES=("ai-analyzer" "observability-ui")

for svc in "${APP_SERVICES[@]}"; do
  # Use sed to extract service block (from service key to next top-level service or end)
  svc_block=$(sed -n "/^  ${svc}:/,/^  [a-z]/p" "$COMPOSE_GLOBAL")
  if echo "$svc_block" | grep -qE 'no-new-privileges:true'; then
    pass "$svc — no-new-privileges:true is set"
  else
    # Fallback: check the whole file since last service may not have a following service
    if sed -n "/^  ${svc}:/,\$p" "$COMPOSE_GLOBAL" | grep -qE 'no-new-privileges:true'; then
      pass "$svc — no-new-privileges:true is set"
    else
      fail "$svc — no-new-privileges:true NOT found in docker-compose.yaml"
    fi
  fi
done

# Also check kafka services
if grep -qE 'no-new-privileges:true' "$COMPOSE_KAFKA"; then
  pass "kafka services — no-new-privileges:true is set"
else
  fail "kafka services — no-new-privileges:true NOT found"
fi

# ──────────────────────────────────────────────────────────────────────────────

header "3. Read-Only Filesystem (Req 6.6)"

for svc in "${APP_SERVICES[@]}"; do
  svc_block=$(sed -n "/^  ${svc}:/,/^  [a-z]/p" "$COMPOSE_GLOBAL")
  if echo "$svc_block" | grep -qE 'read_only:\s*true'; then
    pass "$svc — read_only: true is set"
  else
    if sed -n "/^  ${svc}:/,\$p" "$COMPOSE_GLOBAL" | grep -qE 'read_only:\s*true'; then
      pass "$svc — read_only: true is set"
    else
      fail "$svc — read_only: true NOT found in docker-compose.yaml"
    fi
  fi
done

# ──────────────────────────────────────────────────────────────────────────────

header "4. No Docker Socket or Host Root Mounts (Req 6.3)"

DANGEROUS_FOUND=0

# Search compose YAML files (exclude scripts) for docker.sock
if grep -rlE 'docker\.sock' "$REPO_ROOT/deployments/" --include='*.yml' --include='*.yaml' 2>/dev/null | grep -q .; then
  fail "Docker socket mount (/var/run/docker.sock) found in compose files"
  DANGEROUS_FOUND=1
fi

# Check for host root mounts in YAML files: volumes mapping /:
if grep -rE '^\s*-\s*["\x27]?/:/|^\s*-\s*["\x27]?/["\x27]?\s*$' "$REPO_ROOT/deployments/" --include='*.yml' --include='*.yaml' 2>/dev/null | grep -q .; then
  fail "Host root filesystem mount (/) found in compose files"
  DANGEROUS_FOUND=1
fi

# Check for Docker socket path in volume mounts
if grep -rE '/var/run/docker\.sock' "$REPO_ROOT/deployments/" --include='*.yml' --include='*.yaml' 2>/dev/null | grep -q .; then
  fail "Docker socket path found in volume mounts"
  DANGEROUS_FOUND=1
fi

if [ "$DANGEROUS_FOUND" -eq 0 ]; then
  pass "No Docker socket or host root filesystem mounts detected"
fi

# ──────────────────────────────────────────────────────────────────────────────

header "5. Memory Limits (Req 6.5)"

# Expected memory limits
declare -A EXPECTED_MEM
EXPECTED_MEM[observability-ui]="256M"
EXPECTED_MEM[ai-analyzer]="768M"

for svc in "${!EXPECTED_MEM[@]}"; do
  expected="${EXPECTED_MEM[$svc]}"
  svc_block=$(sed -n "/^  ${svc}:/,/^  [a-z]/p" "$COMPOSE_GLOBAL")
  if echo "$svc_block" | grep -qE "memory:\s*${expected}"; then
    pass "$svc — memory limit ${expected} configured"
  else
    if sed -n "/^  ${svc}:/,\$p" "$COMPOSE_GLOBAL" | grep -qE "memory:\s*${expected}"; then
      pass "$svc — memory limit ${expected} configured"
    else
      fail "$svc — memory limit ${expected} NOT found"
    fi
  fi
done

# Check kafka memory in its compose file
if grep -B5 -A5 'limits:' "$COMPOSE_KAFKA" | grep -qE 'memory:\s*1024M'; then
  pass "kafka — memory limit 1024M configured"
else
  fail "kafka — memory limit 1024M NOT found"
fi

# ──────────────────────────────────────────────────────────────────────────────

header "6. Non-Root USER Directive in Dockerfiles (Req 6.1, 6.2)"

echo "  Checking ui/Dockerfile for USER directive..."
if grep -qE '^USER\s+nginx' "$REPO_ROOT/ui/Dockerfile"; then
  pass "ui/Dockerfile — USER nginx (UID 101)"
else
  fail "ui/Dockerfile — non-root USER directive not found"
fi

echo "  Checking services/ai-analyzer/Dockerfile for USER directive..."
if grep -qE '^USER\s+appuser' "$REPO_ROOT/services/ai-analyzer/Dockerfile"; then
  pass "services/ai-analyzer/Dockerfile — USER appuser (UID 1000)"
else
  fail "services/ai-analyzer/Dockerfile — non-root USER directive not found"
fi

# ──────────────────────────────────────────────────────────────────────────────

header "10. Observability Overlay (static) — Prometheus and Grafana (pipeline-observability 20.3)"

COMPOSE_OBS="$REPO_ROOT/deployments/docker-compose.observability.yaml"
OBS_SERVICES=("prometheus" "grafana")

if [ ! -f "$COMPOSE_OBS" ]; then
  fail "docker-compose.observability.yaml — file not found"
else
  # Image pinning: every image field carries a sha256 digest; no mutable tag alone
  obs_img_total=$(grep -cE '^\s+image:' "$COMPOSE_OBS" || true)
  obs_img_pinned=$(grep -cE '^\s+image:\s+\S+:[A-Za-z0-9._-]+@sha256:[a-f0-9]{64}\s*$' "$COMPOSE_OBS" || true)
  if [ "$obs_img_total" -gt 0 ] && [ "$obs_img_pinned" -eq "$obs_img_total" ]; then
    pass "observability overlay — all $obs_img_total image fields use tag@sha256 pinning"
  else
    fail "observability overlay — $obs_img_pinned of $obs_img_total image fields use tag@sha256 pinning"
  fi
  if grep -qE '^\s+image:.*:latest' "$COMPOSE_OBS"; then
    fail "observability overlay — mutable ':latest' tag found"
  else
    pass "observability overlay — no ':latest' tag"
  fi

  for svc in "${OBS_SERVICES[@]}"; do
    blk=$(sed -n "/^  ${svc}:/,/^  [a-z]/p" "$COMPOSE_OBS")
    echo "$blk" | grep -qE 'profiles:\s*\["observability"\]' \
      && pass "$svc — profile 'observability' set" || fail "$svc — profile 'observability' NOT set"
    echo "$blk" | grep -qE 'read_only:\s*true' \
      && pass "$svc — read_only: true" || fail "$svc — read_only: true NOT set"
    echo "$blk" | grep -qE 'no-new-privileges:true' \
      && pass "$svc — no-new-privileges:true" || fail "$svc — no-new-privileges:true NOT set"
    echo "$blk" | grep -qE 'memory:\s*512M' \
      && pass "$svc — memory limit 512M" || fail "$svc — memory limit 512M NOT found"
    echo "$blk" | grep -qE '^\s+user:\s*"[0-9]+:[0-9]+"' \
      && pass "$svc — explicit non-root user" || fail "$svc — explicit user NOT set"
    if echo "$blk" | grep -qE '^\s+user:\s*"0(:|")'; then fail "$svc — runs as root"; else pass "$svc — not root"; fi
    echo "$blk" | grep -qE 'platform-net' \
      && pass "$svc — on platform-net" || fail "$svc — NOT on platform-net"
    echo "$blk" | grep -qE 'healthcheck:' \
      && pass "$svc — healthcheck defined" || fail "$svc — healthcheck NOT defined"
    # every file bind mount from ./ must be read-only
    rw_mounts=$(echo "$blk" | grep -E '^\s+-\s+\./' | grep -vE ':ro\s*$' || true)
    if [ -z "$rw_mounts" ]; then pass "$svc — configuration bind mounts are read-only"; else fail "$svc — writable config bind mount: $rw_mounts"; fi
  done

  # Prometheus publishes nothing; Grafana only 127.0.0.1:3002
  prom_blk=$(sed -n "/^  prometheus:/,/^  [a-z]/p" "$COMPOSE_OBS")
  if echo "$prom_blk" | grep -qE '^\s+ports:'; then fail "prometheus — publishes host ports"; else pass "prometheus — no published ports"; fi
  graf_blk=$(sed -n "/^  grafana:/,/^  [a-z]/p" "$COMPOSE_OBS")
  graf_ports=$(echo "$graf_blk" | sed -n '/^    ports:/,/^    [a-z]/p' | grep -E '^\s+-' | tr -d ' "')
  if [ "$graf_ports" = "-127.0.0.1:3002:3000" ]; then
    pass "grafana — published only on 127.0.0.1:3002"
  else
    fail "grafana — unexpected port publication: ${graf_ports:-none}"
  fi

  # Credentials: mandatory, no default, none committed
  if grep -qE 'GF_SECURITY_ADMIN_PASSWORD:\s*"\$\{GF_SECURITY_ADMIN_PASSWORD:\?' "$COMPOSE_OBS"; then
    pass "grafana — admin password required via \${GF_SECURITY_ADMIN_PASSWORD:?}"
  else
    fail "grafana — admin password is not a required variable"
  fi
  if grep -nE 'GF_SECURITY_ADMIN_PASSWORD[^$]*(:-|=\s*[A-Za-z0-9])' "$COMPOSE_OBS" "$REPO_ROOT/.env.example" 2>/dev/null | grep -v '^\S*:\s*#' | grep -q .; then
    fail "a default or literal Grafana admin password is committed"
  else
    pass "no default or literal Grafana admin password committed"
  fi
  if grep -qE '^GF_SECURITY_ADMIN_PASSWORD=$' "$REPO_ROOT/.env.example"; then
    pass ".env.example — GF_SECURITY_ADMIN_PASSWORD placeholder is empty"
  else
    fail ".env.example — GF_SECURITY_ADMIN_PASSWORD placeholder missing or not empty"
  fi

  # Alert rules (20.4): mounted read-only, loaded by prometheus.yml, evaluated without any Alertmanager
  PROM_CFG="$REPO_ROOT/deployments/prometheus/prometheus.yml"
  if echo "$prom_blk" | grep -qE '^\s+-\s+\./prometheus/rules:/etc/prometheus/rules:ro\s*$'; then
    pass "prometheus — alert rules directory mounted read-only"
  else
    fail "prometheus — alert rules directory is not mounted as ./prometheus/rules:/etc/prometheus/rules:ro"
  fi
  if grep -qE '^rule_files:' "$PROM_CFG" && grep -qE '^\s+-\s+/etc/prometheus/rules/\*\.yml\s*$' "$PROM_CFG"; then
    pass "prometheus.yml — rule_files loads /etc/prometheus/rules/*.yml"
  else
    fail "prometheus.yml — rule_files does not load /etc/prometheus/rules/*.yml"
  fi
  if grep -qE '^\s*alerting:|^\s*alertmanagers:' "$PROM_CFG" || grep -qiE '^\s{2}alertmanager:' "$COMPOSE_OBS"; then
    fail "an Alertmanager configuration or service exists (out of scope until Phase 21)"
  else
    pass "no Alertmanager configuration or service"
  fi
  if [ -f "$REPO_ROOT/deployments/prometheus/rules/pipeline-alerts.yml" ] && [ -f "$REPO_ROOT/deployments/prometheus/tests/pipeline-alerts.test.yml" ]; then
    n_alerts=$(grep -cE '^\s+- alert:' "$REPO_ROOT/deployments/prometheus/rules/pipeline-alerts.yml" || true)
    [ "$n_alerts" -eq 4 ] && pass "alert rules — 4 alerts defined with a promtool test file" || fail "alert rules — expected 4 alerts, found $n_alerts"
  else
    fail "alert rules or their promtool test file not found"
  fi

  # The overlay is opt-in: never included from the main file; no management port published
  if grep -qE 'observability\.yaml|profiles:.*observability' "$COMPOSE_GLOBAL"; then
    fail "docker-compose.yaml references the observability overlay (must stay opt-in)"
  else
    pass "docker-compose.yaml does not include the observability overlay"
  fi
  if grep -nE '^\s*-\s*"?[0-9.:]*8083' "$COMPOSE_GLOBAL" "$REPO_ROOT/deployments/docker-compose.e2e.yaml" "$COMPOSE_OBS" | grep -q .; then
    fail "management port 8083 is published to the host"
  else
    pass "management port 8083 is not published to the host"
  fi
fi

# ──────────────────────────────────────────────────────────────────────────────
# RUNTIME CHECKS — Require running containers
# ──────────────────────────────────────────────────────────────────────────────

if [ "$STATIC_ONLY" = "--static-only" ]; then
  header "RUNTIME CHECKS: Skipped (--static-only)"
  echo "  Runtime checks require containers to be running."
  echo "  Start the stack with: docker compose -f deployments/docker-compose.yaml up -d --wait"
  echo "  Then re-run this script without --static-only."
else
  # Check if Docker is available
  if ! command -v docker &>/dev/null; then
    header "RUNTIME CHECKS: Skipped (Docker not available)"
    skip "Docker command not found — cannot run runtime checks"
  else
    # Check if containers are running
    UI_RUNNING=$(docker inspect --format='{{.State.Running}}' observability-ui 2>/dev/null || echo "false")
    ANALYZER_RUNNING=$(docker inspect --format='{{.State.Running}}' ai-analyzer 2>/dev/null || echo "false")

    if [ "$UI_RUNNING" = "false" ] && [ "$ANALYZER_RUNNING" = "false" ]; then
      header "RUNTIME CHECKS: Skipped (containers not running)"
      echo "  No platform containers detected. Start with:"
      echo "    docker compose -f deployments/docker-compose.yaml up -d --wait"
      skip "Containers not running — runtime verification skipped"
    else

      # ── Non-root execution verification ──────────────────────────────────

      header "7. Runtime: Non-Root Execution (Req 6.1, 6.2)"

      if [ "$UI_RUNNING" = "true" ]; then
        UI_USER=$(docker exec observability-ui whoami 2>/dev/null || echo "UNKNOWN")
        if [ "$UI_USER" = "nginx" ]; then
          pass "observability-ui runs as 'nginx' (UID 101)"
        else
          fail "observability-ui runs as '$UI_USER' — expected 'nginx'"
        fi
      else
        skip "observability-ui container not running"
      fi

      if [ "$ANALYZER_RUNNING" = "true" ]; then
        ANALYZER_USER=$(docker exec ai-analyzer whoami 2>/dev/null || echo "UNKNOWN")
        if [ "$ANALYZER_USER" = "appuser" ]; then
          pass "ai-analyzer runs as 'appuser' (UID 1000)"
        else
          fail "ai-analyzer runs as '$ANALYZER_USER' — expected 'appuser'"
        fi
      else
        skip "ai-analyzer container not running"
      fi

      # ── Read-only filesystem verification ────────────────────────────────

      header "8. Runtime: Read-Only Filesystem (Req 6.6)"

      if [ "$UI_RUNNING" = "true" ]; then
        # Root write should FAIL
        if docker exec observability-ui touch /test-security-audit 2>/dev/null; then
          fail "observability-ui — root filesystem is WRITABLE (should be read-only)"
          docker exec observability-ui rm -f /test-security-audit 2>/dev/null || true
        else
          pass "observability-ui — root filesystem is read-only"
        fi

        # tmpfs write should SUCCEED
        if docker exec observability-ui touch /tmp/test-security-audit 2>/dev/null; then
          pass "observability-ui — tmpfs /tmp is writable"
          docker exec observability-ui rm -f /tmp/test-security-audit 2>/dev/null || true
        else
          fail "observability-ui — tmpfs /tmp is NOT writable"
        fi

        if docker exec observability-ui touch /var/cache/nginx/test-security-audit 2>/dev/null; then
          pass "observability-ui — tmpfs /var/cache/nginx is writable"
          docker exec observability-ui rm -f /var/cache/nginx/test-security-audit 2>/dev/null || true
        else
          fail "observability-ui — tmpfs /var/cache/nginx is NOT writable"
        fi
      else
        skip "observability-ui container not running — filesystem checks skipped"
      fi

      if [ "$ANALYZER_RUNNING" = "true" ]; then
        # Root write should FAIL
        if docker exec ai-analyzer touch /test-security-audit 2>/dev/null; then
          fail "ai-analyzer — root filesystem is WRITABLE (should be read-only)"
          docker exec ai-analyzer rm -f /test-security-audit 2>/dev/null || true
        else
          pass "ai-analyzer — root filesystem is read-only"
        fi

        # tmpfs write should SUCCEED
        if docker exec ai-analyzer touch /tmp/test-security-audit 2>/dev/null; then
          pass "ai-analyzer — tmpfs /tmp is writable"
          docker exec ai-analyzer rm -f /tmp/test-security-audit 2>/dev/null || true
        else
          fail "ai-analyzer — tmpfs /tmp is NOT writable"
        fi
      else
        skip "ai-analyzer container not running — filesystem checks skipped"
      fi

      # ── Memory limits verification ──────────────────────────────────────

      header "9. Runtime: Memory Limits Verification (Req 6.5)"

      if [ "$UI_RUNNING" = "true" ]; then
        UI_MEM=$(docker inspect --format='{{.HostConfig.Memory}}' observability-ui 2>/dev/null || echo "0")
        if [ "$UI_MEM" = "268435456" ]; then
          pass "observability-ui — memory limit 256MB (268435456 bytes) confirmed"
        else
          fail "observability-ui — memory limit is ${UI_MEM} bytes (expected 268435456 / 256MB)"
        fi
      else
        skip "observability-ui container not running — memory check skipped"
      fi

      if [ "$ANALYZER_RUNNING" = "true" ]; then
        ANALYZER_MEM=$(docker inspect --format='{{.HostConfig.Memory}}' ai-analyzer 2>/dev/null || echo "0")
        if [ "$ANALYZER_MEM" = "805306368" ]; then
          pass "ai-analyzer — memory limit 768MB (805306368 bytes) confirmed"
        else
          fail "ai-analyzer — memory limit is ${ANALYZER_MEM} bytes (expected 805306368 / 768MB)"
        fi
      else
        skip "ai-analyzer container not running — memory check skipped"
      fi
    fi
  fi
fi


# ── Observability overlay runtime (only when its containers exist) ───────────
if [ "$STATIC_ONLY" != "--static-only" ] && command -v docker &>/dev/null; then
  PROM_RUNNING=$(docker inspect --format='{{.State.Running}}' prometheus 2>/dev/null || echo "false")
  GRAF_RUNNING=$(docker inspect --format='{{.State.Running}}' grafana 2>/dev/null || echo "false")
  if [ "$PROM_RUNNING" = "true" ] || [ "$GRAF_RUNNING" = "true" ]; then
    header "11. Runtime: Observability Overlay (pipeline-observability 20.3)"
    if [ "$PROM_RUNNING" = "true" ]; then
      [ "$(docker inspect --format='{{.Config.User}}' prometheus)" = "65534:65534" ] \
        && pass "prometheus runs as 65534:65534 (nobody)" || fail "prometheus user is not 65534:65534"
      [ "$(docker inspect --format='{{.HostConfig.ReadonlyRootfs}}' prometheus)" = "true" ] \
        && pass "prometheus — root filesystem read-only" || fail "prometheus — root filesystem writable"
      docker inspect --format='{{.HostConfig.SecurityOpt}}' prometheus | grep -q 'no-new-privileges:true' \
        && pass "prometheus — no-new-privileges" || fail "prometheus — no-new-privileges missing"
      [ "$(docker inspect --format='{{.HostConfig.Memory}}' prometheus)" = "536870912" ] \
        && pass "prometheus — memory limit 512MB" || fail "prometheus — memory limit is not 536870912 bytes"
      [ "$(docker inspect --format='{{json .HostConfig.PortBindings}}' prometheus)" = "{}" ] \
        && pass "prometheus — no host port bindings" || fail "prometheus — host port bindings present"
      if docker inspect --format='{{range .Mounts}}{{.Destination}}:{{.RW}} {{end}}' prometheus | grep -q '/etc/prometheus/rules:false'; then
        pass "prometheus — rules mount is read-only"
      else
        fail "prometheus — rules mount missing or writable"
      fi
      n_loaded=$(docker exec prometheus wget -qO- http://127.0.0.1:9090/api/v1/rules 2>/dev/null | grep -o '"type":"alerting"' | wc -l)
      [ "$n_loaded" -eq 4 ] && pass "prometheus — 4 alerting rules loaded" || fail "prometheus — $n_loaded alerting rules loaded (expected 4)"
      if docker exec prometheus wget -qO- http://127.0.0.1:9090/api/v1/alertmanagers 2>/dev/null | grep -q '"activeAlertmanagers":\[\]'; then
        pass "prometheus — no Alertmanager configured"
      else
        fail "prometheus — an Alertmanager is configured or the API is unavailable"
      fi
    else
      skip "prometheus container not running"
    fi
    if [ "$GRAF_RUNNING" = "true" ]; then
      [ "$(docker inspect --format='{{.Config.User}}' grafana)" = "472:472" ] \
        && pass "grafana runs as 472:472" || fail "grafana user is not 472:472"
      [ "$(docker inspect --format='{{.HostConfig.ReadonlyRootfs}}' grafana)" = "true" ] \
        && pass "grafana — root filesystem read-only" || fail "grafana — root filesystem writable"
      docker inspect --format='{{.HostConfig.SecurityOpt}}' grafana | grep -q 'no-new-privileges:true' \
        && pass "grafana — no-new-privileges" || fail "grafana — no-new-privileges missing"
      [ "$(docker inspect --format='{{.HostConfig.Memory}}' grafana)" = "536870912" ] \
        && pass "grafana — memory limit 512MB" || fail "grafana — memory limit is not 536870912 bytes"
      GRAF_BIND=$(docker inspect --format='{{range $p,$b := .HostConfig.PortBindings}}{{$p}}={{range $b}}{{.HostIp}}:{{.HostPort}} {{end}}{{end}}' grafana | tr -d ' ')
      [ "$GRAF_BIND" = "3000/tcp=127.0.0.1:3002" ] \
        && pass "grafana — bound only to 127.0.0.1:3002" || fail "grafana — unexpected binding: $GRAF_BIND"
      if command -v curl &>/dev/null; then
        code=$(curl -s -o /dev/null -w '%{http_code}' -u admin:admin http://127.0.0.1:3002/api/org 2>/dev/null || echo "000")
        [ "$code" = "401" ] \
          && pass "grafana — default admin/admin credentials are rejected" || fail "grafana — admin/admin returned HTTP $code (expected 401)"
      else
        skip "curl not available — default credential check skipped"
      fi
    else
      skip "grafana container not running"
    fi
  fi
fi

# ──────────────────────────────────────────────────────────────────────────────
# SUMMARY
# ──────────────────────────────────────────────────────────────────────────────

header "AUDIT SUMMARY"

echo ""
echo -e "  ${GREEN}Passed:  $PASS${NC}"
echo -e "  ${RED}Failed:  $FAIL${NC}"
echo -e "  ${YELLOW}Skipped: $SKIP${NC}"
echo ""

if [ "$FAIL" -gt 0 ]; then
  echo -e "  ${RED}❌ Security audit FAILED — $FAIL issue(s) require remediation${NC}"
  exit 1
else
  echo -e "  ${GREEN}✅ Security audit PASSED — all executed checks are compliant${NC}"
  exit 0
fi
