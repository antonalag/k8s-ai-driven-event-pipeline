#!/usr/bin/env python3
"""Static checker: Prometheus alert rules versus the metrics contract.

Reuses the PromQL analysis of scripts/check-dashboard-contract.py and checks, for
deployments/prometheus/rules/pipeline-alerts.yml against docs/contracts/pipeline-metrics.v1.yaml (approved 1.x,
validated by validate_contract of the dashboard checker):
  * every metric, label and closed label value used by an expression is in the contract; deferred
    and UNVERIFIED metrics (kafka_* outside verifiedNames, DLQ) are rejected;
  * counters appear only inside increase()/rate(), never as absolute values;
  * the four approved alerts exist with the approved semantics (selector, threshold, window, `for`,
    severity) and no other alert exists;
  * summary and description exist, only reference labels the expression produces, and carry the
    documented limitations, validated by meaning (see LIMITATIONS in check-dashboard-contract.py);
  * prometheus.yml loads the rules directory, has no `alerting` block, and the overlay mounts it read-only.

Usage:
  scripts/check-alert-rules-contract.py               # check
  scripts/check-alert-rules-contract.py --self-test   # check, then controlled mutations (each must be rejected
                                                      # for its expected reason) and accepted rewordings
Exit codes: 0 ok, 1 violations, 2 usage or environment error. Requires Python 3 and PyYAML.
"""
import argparse
import copy
import importlib.util
import re
import sys
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.stderr.write("PyYAML is required (apt install python3-yaml / pip install pyyaml)\n")
    sys.exit(2)

sys.dont_write_bytecode = True  # importing the sibling checker must not leave __pycache__ in the repo
ROOT = Path(__file__).resolve().parent.parent
_spec = importlib.util.spec_from_file_location("dashcheck", ROOT / "scripts/check-dashboard-contract.py")
dash = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(dash)

RULES = ROOT / "deployments/prometheus/rules/pipeline-alerts.yml"
PROM = ROOT / "deployments/prometheus/prometheus.yml"
OVERLAY = ROOT / "deployments/docker-compose.observability.yaml"

# alert -> (exact expression, for, severity, required description fragments)
APPROVED = {
    "CircuitBreakerOpen": (
        'max by (application, name) (resilience4j_circuitbreaker_state{state="open"}) == 1',
        "5m", "critical", ["half_open", "@absent-series-silent"]),
    "AiAnalysisSlowP95": (
        'histogram_quantile(0.95, sum by (application, le, provider) '
        '(rate(pipeline_ai_analysis_duration_seconds_bucket{outcome="success"}[5m]))) > 30',
        "10m", "warning", ["outcome=\"success\"", "no AI timeout", "without observations"]),
    "MessagingHandoffFailures": (
        "increase(pipeline_messaging_handoff_failures_total[15m]) > 0",
        None, "warning", ["@async-send-failures-unobserved", "@resolution-is-not-recovery", "@absent-series-silent"]),
    "HealthyVerdictPersistenceFailures": (
        "increase(pipeline_remediation_verdict_persistence_failures_total[15m]) > 0",
        None, "critical", ["HEALTHY verdict", "@no-recovery-of-missing-document", "@resolution-is-not-recovery",
                           "@absent-series-silent"]),
}
CAUSAL = re.compile(r"\b(because|caused by|due to|root cause|provider is)\b", re.I)


def norm(expr):
    return re.sub(r"\s+", " ", expr.strip())


def produced_labels(analysis, selectors):
    if analysis.group_labels:
        return {l for l in analysis.group_labels if l != "le"}
    names = set(dash.COMMON_LABELS) | set(dash.SCRAPE_LABELS)
    return names


def check_rules(rules_doc, prom_text, overlay_text, catalog):
    errors = []
    groups = (rules_doc or {}).get("groups") or []
    rules = [r for g in groups for r in g.get("rules", [])]
    seen = {}
    for r in rules:
        name = r.get("alert")
        if not name:
            errors.append("recording or unnamed rule found; only the four approved alerts are allowed")
            continue
        if name in seen:
            errors.append(f"{name}: duplicated alert")
        seen[name] = r
        if name not in APPROVED:
            errors.append(f"{name}: alert is not one of the approved four")
            continue
        expr, for_, sev, fragments = APPROVED[name]
        got = norm(str(r.get("expr", "")))
        if got != expr:
            errors.append(f"{name}: expression differs from the approved semantics: `{got}`")
        if r.get("for") != for_ and not (for_ is None and "for" not in r):
            errors.append(f"{name}: `for` is {r.get('for')!r}, expected {for_!r}")
        if (r.get("labels") or {}).get("severity") != sev:
            errors.append(f"{name}: severity is {(r.get('labels') or {}).get('severity')!r}, expected {sev!r}")
        # contract conformance of the expression actually present
        e, mets, a = dash.check_expr(str(r.get("expr", "")), "", catalog, name)
        errors += e
        for m in mets:
            if m.endswith("_total") and not re.search(
                    r"\b(?:increase|rate)\(\s*" + re.escape(m) + r"\s*(?:\{[^}]*\})?\s*\[", str(r.get("expr", ""))):
                errors.append(f"{name}: counter {m} used outside increase()/rate()")
        ann = r.get("annotations") or {}
        for key in ("summary", "description"):
            if not str(ann.get(key, "")).strip():
                errors.append(f"{name}: annotation {key} is empty")
        allowed = produced_labels(a, mets)
        for key in ("summary", "description"):
            text = str(ann.get(key, ""))
            for lab in re.findall(r"\{\{\s*\$labels\.([A-Za-z_][A-Za-z0-9_]*)\s*\}\}", text):
                known = allowed if a.group_labels else set()
                if not a.group_labels:
                    for m, _ in a.selectors:
                        labels, _problem = catalog.lookup(m)
                        known |= set(labels or {})
                    known |= allowed
                if lab not in known:
                    errors.append(f"{name}: {key} references label {lab!r} that the expression does not produce")
            if CAUSAL.search(text):
                errors.append(f"{name}: {key} attributes a cause the metric cannot prove")
        errors += dash.check_notes(name, fragments, ann.get("description", ""))
    for name in APPROVED:
        if name not in seen:
            errors.append(f"{name}: approved alert is missing")
    # integration
    prom = yaml.safe_load(prom_text) or {}
    if prom.get("rule_files") != ["/etc/prometheus/rules/*.yml"]:
        errors.append(f"prometheus.yml: rule_files is {prom.get('rule_files')!r}")
    if "alerting" in prom:
        errors.append("prometheus.yml: `alerting` block present (no Alertmanager exists)")
    if "alertmanager" in prom_text.lower().replace("no alertmanager", "") and re.search(r"alertmanagers\s*:", prom_text):
        errors.append("prometheus.yml: Alertmanager configuration found")
    if "./prometheus/rules:/etc/prometheus/rules:ro" not in overlay_text:
        errors.append("overlay: rules directory is not mounted read-only on prometheus")
    if re.search(r"^\s*alertmanager\s*:", overlay_text, re.M):
        errors.append("overlay: an alertmanager service exists")
    return errors


def mutations():
    def rule(name):
        return lambda d: next(r for g in d["groups"] for r in g["rules"] if r["alert"] == name)

    def m_expr(alert, old, new):
        def f(d, p, o):
            r = rule(alert)(d)
            assert old in r["expr"], (alert, old)
            r["expr"] = r["expr"].replace(old, new)
            return d, p, o
        return f

    def m_field(alert, key, value):
        def f(d, p, o):
            r = rule(alert)(d)
            if value is None:
                r.pop(key, None)
            else:
                r[key] = value
            return d, p, o
        return f

    def m_label(alert, value):
        def f(d, p, o):
            rule(alert)(d)["labels"]["severity"] = value
            return d, p, o
        return f

    def m_ann(alert, key, fn):
        def f(d, p, o):
            r = rule(alert)(d)
            r["annotations"][key] = fn(r["annotations"][key])
            return d, p, o
        return f

    def drop(alert):
        def f(d, p, o):
            for g in d["groups"]:
                g["rules"] = [r for r in g["rules"] if r["alert"] != alert]
            return d, p, o
        return f

    def add(expr):
        def f(d, p, o):
            d["groups"][0]["rules"].append({"alert": "Extra", "expr": expr, "labels": {"severity": "warning"},
                                            "annotations": {"summary": "x", "description": "y"}})
            return d, p, o
        return f

    return {
        "unknown metric": m_expr("MessagingHandoffFailures", "pipeline_messaging_handoff_failures_total", "pipeline_messaging_handoff_failure_total"),
        "undeclared label value": m_expr("CircuitBreakerOpen", 'state="open"', 'state="broken"'),
        "outcome label value outside closed set": m_expr("AiAnalysisSlowP95", 'outcome="success"', 'outcome="ok"'),
        "AI filter on all outcomes": m_expr("AiAnalysisSlowP95", '{outcome="success"}', ""),
        "AI threshold changed": m_expr("AiAnalysisSlowP95", "> 30", "> 31"),
        "AI quantile changed": m_expr("AiAnalysisSlowP95", "0.95", "0.99"),
        "CB state half_open": m_expr("CircuitBreakerOpen", 'state="open"', 'state=~"open|half_open"'),
        "absolute counter (handoff)": m_expr("MessagingHandoffFailures", "increase(pipeline_messaging_handoff_failures_total[15m])", "pipeline_messaging_handoff_failures_total"),
        "handoff window changed": m_expr("MessagingHandoffFailures", "[15m]", "[5m]"),
        "HEALTHY verdict alert widened to dismissals": m_expr("HealthyVerdictPersistenceFailures", "pipeline_remediation_verdict_persistence_failures_total[15m]", "pipeline_dismissals_total{outcome=\"error\"}[15m]"),
        "HEALTHY verdict alert on the absolute counter": m_expr("HealthyVerdictPersistenceFailures", "increase(pipeline_remediation_verdict_persistence_failures_total[15m])", "pipeline_remediation_verdict_persistence_failures_total"),
        "DLQ metric": m_expr("HealthyVerdictPersistenceFailures", "pipeline_remediation_verdict_persistence_failures_total", "pipeline_dlq_published_total"),
        "unverified kafka metric": m_expr("MessagingHandoffFailures", "pipeline_messaging_handoff_failures_total[15m]", "kafka_consumer_fetch_manager_fetch_latency_avg[15m]"),
        "CB for changed": m_field("CircuitBreakerOpen", "for", "3m"),
        "AI for removed": m_field("AiAnalysisSlowP95", "for", None),
        "handoff gains a for": m_field("MessagingHandoffFailures", "for", "5m"),
        "HEALTHY verdict alert gains a for": m_field("HealthyVerdictPersistenceFailures", "for", "5m"),
        "severity CB": m_label("CircuitBreakerOpen", "warning"),
        "severity AI": m_label("AiAnalysisSlowP95", "critical"),
        "severity handoff": m_label("MessagingHandoffFailures", "critical"),
        "severity HEALTHY verdict alert": m_label("HealthyVerdictPersistenceFailures", "warning"),
        "missing CB alert": drop("CircuitBreakerOpen"),
        "missing HEALTHY verdict alert": drop("HealthyVerdictPersistenceFailures"),
        "extra alert (target availability)": add('up{job="ai-analyzer"} == 0'),
        "empty summary": m_ann("AiAnalysisSlowP95", "summary", lambda s: ""),
        "unknown label in annotation": m_ann("MessagingHandoffFailures", "summary", lambda s: s.replace("event_kind", "kind")),
        "annotation uses label dropped by aggregation": m_ann("CircuitBreakerOpen", "summary", lambda s: s + " {{ $labels.state }}"),
        "causal wording": m_ann("MessagingHandoffFailures", "description", lambda s: s + " This is caused by the broker."),
        "hand-off alert without the asynchronous-failure limitation": m_ann("MessagingHandoffFailures", "description", lambda s: dash.strip_limitation("async-send-failures-unobserved", s)),
        "hand-off alert without the resolution limitation": m_ann("MessagingHandoffFailures", "description", lambda s: dash.strip_limitation("resolution-is-not-recovery", s)),
        "hand-off alert without the absent-series limitation": m_ann("MessagingHandoffFailures", "description", lambda s: dash.strip_limitation("absent-series-silent", s)),
        "CB alert without the absent-series limitation": m_ann("CircuitBreakerOpen", "description", lambda s: dash.strip_limitation("absent-series-silent", s)),
        "half_open limitation removed": m_ann("CircuitBreakerOpen", "description", lambda s: s.replace("half_open", "other")),
        "HEALTHY verdict alert without the no-recovery limitation": m_ann("HealthyVerdictPersistenceFailures", "description", lambda s: dash.strip_limitation("no-recovery-of-missing-document", s)),
        "HEALTHY verdict alert without the resolution limitation": m_ann("HealthyVerdictPersistenceFailures", "description", lambda s: dash.strip_limitation("resolution-is-not-recovery", s)),
        "HEALTHY verdict alert without the absent-series limitation": m_ann("HealthyVerdictPersistenceFailures", "description", lambda s: dash.strip_limitation("absent-series-silent", s)),
        "rule_files removed": lambda d, p, o: (d, p.replace("rule_files:", "rule_files_x:"), o),
        "alerting block added": lambda d, p, o: (d, p + "\nalerting:\n  alertmanagers:\n    - static_configs:\n        - targets: ['am:9093']\n", o),
        "rules mount writable": lambda d, p, o: (d, p, o.replace("/etc/prometheus/rules:ro", "/etc/prometheus/rules")),
        "rules mount missing": lambda d, p, o: (d, p, o.replace("./prometheus/rules:/etc/prometheus/rules:ro", "")),
    }


EXPECTED_REASON = {
    "hand-off alert without the asynchronous-failure limitation": "async-send-failures-unobserved",
    "hand-off alert without the resolution limitation": "resolution-is-not-recovery",
    "hand-off alert without the absent-series limitation": "absent-series-silent",
    "CB alert without the absent-series limitation": "absent-series-silent",
    "HEALTHY verdict alert without the no-recovery limitation": "no-recovery-of-missing-document",
    "HEALTHY verdict alert without the resolution limitation": "resolution-is-not-recovery",
    "HEALTHY verdict alert without the absent-series limitation": "absent-series-silent",
    "missing HEALTHY verdict alert": "HealthyVerdictPersistenceFailures: approved alert is missing",
}
def accepted_variants():
    """Rewordings that keep the meaning must be accepted: validation is semantic, not phrase-based."""
    def reword(alert, text):
        def f(d, p, o):
            next(r for g in d["groups"] for r in g["rules"] if r["alert"] == alert)["annotations"]["description"] = text
            return d, p, o
        return f
    return {
        "hand-off alert reworded": reword("MessagingHandoffFailures",
            "Synchronous hand-off failures for event_kind={{ $labels.event_kind }} increased in the last 15 minutes, per attempt. "
            "Kafka send failures reported asynchronously after the call returned never reach the caller and are not counted. "
            "When the window no longer shows an increase the alert resolves; that is not a recovery signal. "
            "Nothing fires while the series are absent."),
        "HEALTHY verdict alert reworded": reword("HealthyVerdictPersistenceFailures",
            "The HEALTHY verdict written after a successful remediation could not be persisted (failure_class={{ $labels.failure_class }}) "
            "in the last 15 minutes. Neither automatic nor manual recovery recreates the missing document. "
            "Resolution only means the window passed and does not guarantee that the document exists. "
            "Nothing fires while the series are absent."),
    }
def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--rules", default=str(RULES))
    ap.add_argument("--contract", default=str(dash.CONTRACT))
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    try:
        contract = yaml.safe_load(Path(args.contract).read_text())
        doc = yaml.safe_load(Path(args.rules).read_text())
        prom = PROM.read_text()
        overlay = OVERLAY.read_text()
    except (OSError, yaml.YAMLError) as exc:
        print(f"ERROR: cannot read inputs: {exc}", file=sys.stderr)
        return 2
    problems = dash.validate_contract(contract)
    if problems:
        for problem in problems:
            print(f"ERROR: contract: {problem}", file=sys.stderr)
        return 2
    catalog = dash.Catalog(contract)
    errors = check_rules(doc, prom, overlay, catalog)
    for e in errors:
        print(f"FAIL: {e}")
    if errors:
        return 1
    n = sum(len(g["rules"]) for g in doc["groups"])
    print(f"OK: {n} alert rules conform to contract {contract['version']} and the approved semantics")
    if args.self_test:
        failed = 0
        muts = mutations()
        for name, fn in muts.items():
            d, p, o = fn(copy.deepcopy(doc), prom, overlay)
            found = check_rules(d, p, o, catalog)
            expected = EXPECTED_REASON.get(name)
            ok = bool(found) and (expected is None or any(expected in x for x in found))
            if not ok:
                failed += 1
            print(f"  mutation [{'rejected' if ok else 'NOT REJECTED FOR THE EXPECTED REASON'}] {name}" + (f" -> {found[0][:100]}" if found else ""))
        total = len(muts)
        for name, fn in accepted_variants().items():
            d, p, o = fn(copy.deepcopy(doc), prom, overlay)
            found = check_rules(d, p, o, catalog)
            failed += 1 if found else 0
            total += 1
            print(f"  variant [{'accepted' if not found else 'REJECTED'}] {name}" + (f" -> {found[0][:100]}" if found else ""))
        print(f"self-test: {total - failed}/{total} expectations met")
        return 1 if failed else 0
    return 0


if __name__ == "__main__":
    sys.exit(main())
