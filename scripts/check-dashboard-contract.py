#!/usr/bin/env python3
"""Static checker: Grafana dashboard versus the metrics contract (pipeline-observability 20.3.2).

Reads docs/contracts/pipeline-metrics.v1.yaml (normative, 1.1.0) and the provisioned
dashboard JSON. It tokenizes and parses every PromQL expression (selectors, matchers,
aggregation grouping, functions, ranges) and rejects:
  * metrics that are not in the contract, deferred metrics, and kafka_* names outside
    `verifiedNames` (UNVERIFIED metrics must not be used by a dashboard);
  * label names (matchers, grouping, legend placeholders) not declared for the metric;
  * label values outside the closed sets of the contract;
  * unknown functions, unbalanced syntax, invalid durations;
  * missing design.md section 7 panels, missing explanatory notes, wrong datasource uid.

Usage:
  scripts/check-dashboard-contract.py                 # check the repository dashboard
  scripts/check-dashboard-contract.py --self-test     # check, then run controlled mutations
Exit codes: 0 ok, 1 violations, 2 usage or environment error.

Requires Python 3 and PyYAML (python3-yaml). No other dependency.
"""
import argparse
import copy
import json
import re
import sys
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.stderr.write("PyYAML is required (apt install python3-yaml / pip install pyyaml)\n")
    sys.exit(2)

ROOT = Path(__file__).resolve().parent.parent
CONTRACT = ROOT / "docs/contracts/pipeline-metrics.v1.yaml"
DASHBOARD = ROOT / "deployments/grafana/dashboards/pipeline-overview.json"
DATASOURCE = ROOT / "deployments/grafana/provisioning/datasources/prometheus.yaml"

COMMON_LABELS = {"application"}          # common tag of the contract
SCRAPE_LABELS = {"job", "instance"}      # added by Prometheus at scrape time
KEYWORDS = {"by", "without", "on", "ignoring", "group_left", "group_right",
            "and", "or", "unless", "bool", "offset", "inf", "nan"}
AGGREGATIONS = {"sum", "min", "max", "avg", "count", "group", "stddev", "stdvar",
                "topk", "bottomk", "quantile", "count_values"}
FUNCTIONS = {"rate", "irate", "increase", "delta", "idelta", "histogram_quantile",
             "histogram_fraction", "histogram_count", "histogram_sum", "abs", "ceil",
             "floor", "round", "clamp", "clamp_min", "clamp_max", "sort", "sort_desc",
             "label_replace", "label_join", "avg_over_time", "max_over_time",
             "min_over_time", "sum_over_time", "count_over_time", "last_over_time",
             "scalar", "vector", "time", "absent", "changes", "resets", "deriv"}
DURATION = re.compile(r"^(\d+(ms|s|m|h|d|w|y))+$")

# design.md section 7: required panels, identified by the metrics they must query.
REQUIRED_PANELS = [
    ("event throughput", {"pipeline_events_received_total", "pipeline_events_processed_total",
                          "pipeline_events_discarded_total"}, ["TD-1"]),
    ("AI latency p50/p95", {"pipeline_ai_analysis_duration_seconds_bucket"}, ["NaN", "60 s"]),
    ("circuit-breaker state", {"resilience4j_circuitbreaker_state"}, []),
    ("remediation outcomes", {"pipeline_remediations_total"}, []),
    ("dismissal outcomes", {"pipeline_dismissals_total"}, []),
    ("hand-off failures", {"pipeline_messaging_handoff_failures_total"}, ["TD-1"]),
    ("Route L persistence failures",
     {"pipeline_remediation_verdict_persistence_failures_total"}, []),
    ("client-observed lag", {"kafka_consumer_fetch_manager_records_lag"},
     ["not zero lag", "NOT broker-side", "60 s"]),
]


class Catalog:
    """Metric name -> allowed label values (None = any value), built from the contract."""

    def __init__(self, contract):
        self.metrics = {}
        for m in contract.get("metrics", []):
            labels = {k: set(v.get("allowed", [])) or None for k, v in (m.get("labels") or {}).items()}
            base = m["prometheusName"]
            if m["type"] == "Timer":
                for suffix, extra in (("_bucket", {"le": None}), ("_count", {}), ("_sum", {}), ("_max", {})):
                    self.metrics[base + suffix] = {**labels, **extra}
            else:
                self.metrics[base] = labels
        for fam in contract.get("frameworkMetrics", []):
            labels = {}
            for k, v in (fam.get("labels") or {}).items():
                labels[k] = set(v["allowed"]) if isinstance(v, dict) and "allowed" in v else None
            if "meters" in fam:
                for meter in fam["meters"]:
                    name = meter.split()[0].replace(".", "_")
                    self.metrics[name] = labels
            elif "verifiedNames" in fam:
                for name in fam["verifiedNames"]:
                    self.metrics[name.split()[0]] = labels
            elif fam.get("availability") == "VERIFIED" and "prometheusFamily" in fam:
                # whole VERIFIED family (jvm_*, process_*, spring_kafka_*...): prefix match
                for pat in fam["prometheusFamily"].split(","):
                    self.metrics.setdefault(("prefix", pat.strip()), labels)
        self.deferred = {m["name"].replace(".", "_") for m in contract.get("deferred", [])}

    def lookup(self, name):
        if name in self.metrics:
            return self.metrics[name], None
        for key, labels in self.metrics.items():
            if isinstance(key, tuple):
                pat = key[1]
                if pat.endswith("*") and name.startswith(pat[:-1]):
                    return labels, None
                if name == pat or name.startswith(pat + "_"):
                    return labels, None
        if name.startswith(("kafka_consumer_", "kafka_producer_")):
            return None, "kafka metric not in verifiedNames (UNVERIFIED)"
        if any(name.startswith(d) for d in self.deferred) or name.startswith("pipeline_dlq"):
            return None, "deferred metric (not exported)"
        return None, "metric not in the contract"


# ── PromQL tokenizer ─────────────────────────────────────────────────────────

TOKEN = re.compile(r"""
    \s+ |
    (?P<str>"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`[^`]*`) |
    (?P<num>\d+(?:\.\d+)?(?:[eE][+-]?\d+)?(?:ms|s|m|h|d|w|y)*) |
    (?P<id>[A-Za-z_:][A-Za-z0-9_:]*) |
    (?P<op>=~|!~|!=|==|>=|<=|[-+*/%^<>=]) |
    (?P<p>[(){}\[\],:])
""", re.X)


def tokenize(expr, errors):
    pos, out = 0, []
    while pos < len(expr):
        m = TOKEN.match(expr, pos)
        if not m:
            errors.append(f"unexpected character {expr[pos]!r} at {pos}")
            return out
        pos = m.end()
        for kind in ("str", "num", "id", "op", "p"):
            if m.group(kind) is not None:
                out.append((kind, m.group(kind)))
                break
    return out


class Analysis:
    def __init__(self):
        self.selectors = []      # (metric, {label: (op, value)})
        self.group_labels = set()
        self.functions = []
        self.errors = []


def analyze(expr, catalog):
    a = Analysis()
    toks = tokenize(expr, a.errors)
    if a.errors:
        return a
    depth = []
    i = 0
    n = len(toks)

    def peek(k=0):
        return toks[i + k] if i + k < n else (None, None)

    while i < n:
        kind, val = toks[i]
        if val in "([{" and kind == "p":
            depth.append(val)
        elif val in ")]}" and kind == "p":
            if not depth or {")": "(", "]": "[", "}": "{"}[val] != depth[-1]:
                a.errors.append(f"unbalanced {val!r}")
                return a
            depth.pop()
        if kind == "id":
            low = val.lower()
            if low in ("by", "without", "on", "ignoring", "group_left", "group_right"):
                if peek(1) == ("p", "("):
                    j = i + 2
                    while j < n and toks[j] != ("p", ")"):
                        if toks[j][0] == "id":
                            a.group_labels.add(toks[j][1])
                        elif toks[j] != ("p", ","):
                            a.errors.append(f"invalid token {toks[j][1]!r} in grouping list")
                        j += 1
                    if j >= n:
                        a.errors.append("unterminated grouping list")
                        return a
                    # grouping list is balanced on its own; skip it
                    i = j
                    i += 1
                    continue
            elif low in KEYWORDS:
                pass
            elif peek(1) == ("p", "(") or (val in AGGREGATIONS and peek(1)[0] == "id"
                                           and peek(1)[1].lower() in ("by", "without")):
                if val in AGGREGATIONS or val in FUNCTIONS:
                    a.functions.append(val)
                else:
                    a.errors.append(f"unknown function {val!r}")
            else:
                matchers = {}
                if peek(1) == ("p", "{"):
                    j = i + 2
                    while j < n and toks[j] != ("p", "}"):
                        if (toks[j][0] == "id" and j + 2 < n and toks[j + 1][0] == "op"
                                and toks[j + 1][1] in ("=", "!=", "=~", "!~") and toks[j + 2][0] == "str"):
                            matchers[toks[j][1]] = (toks[j + 1][1], toks[j + 2][1][1:-1])
                            j += 3
                            if j < n and toks[j] == ("p", ","):
                                j += 1
                        else:
                            a.errors.append(f"malformed label matcher near {toks[j][1]!r}")
                            return a
                    if j >= n:
                        a.errors.append("unterminated label matchers")
                        return a
                    i = j  # now at '}'
                a.selectors.append((val, matchers))
        elif kind == "p" and val == "[":
            # range selector: [5m] or subquery [5m:1m]
            j = i + 1
            parts = []
            while j < n and toks[j] != ("p", "]"):
                if toks[j] != ("p", ":"):
                    parts.append(toks[j])
                j += 1
            for pk, pv in parts:
                if not DURATION.match(pv):
                    a.errors.append(f"invalid duration {pv!r}")
            if j >= n:
                a.errors.append("unterminated range selector")
                return a
            i = j
            i += 1
            depth.pop()  # '[' was pushed above
            continue
        i += 1
    # the '{' of matchers was skipped without being pushed twice; recompute balance simply
    raw = re.sub(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|`[^`]*`', "", expr)
    if raw.count("(") != raw.count(")") or raw.count("[") != raw.count("]") or raw.count("{") != raw.count("}"):
        a.errors.append("unbalanced brackets")
    if not a.selectors:
        a.errors.append("expression has no metric selector")
    return a


def check_expr(expr, legend, catalog, where):
    errs = []
    a = analyze(expr, catalog)
    errs += [f"{where}: {e} in `{expr}`" for e in a.errors]
    known_labels = set()
    for metric, matchers in a.selectors:
        labels, problem = catalog.lookup(metric)
        if problem:
            errs.append(f"{where}: {metric}: {problem}")
            continue
        allowed_names = set(labels or {}) | COMMON_LABELS | SCRAPE_LABELS
        known_labels |= allowed_names
        for lname, (op, value) in matchers.items():
            if lname == "__name__":
                errs.append(f"{where}: __name__ matcher is not allowed")
            elif labels is not None and lname not in allowed_names:
                errs.append(f"{where}: label {lname!r} is not declared for {metric}")
            else:
                closed = (labels or {}).get(lname)
                if closed is not None:
                    values = value.split("|") if op in ("=~", "!~") else [value]
                    bad = [v for v in values if v not in closed]
                    if bad:
                        errs.append(f"{where}: value(s) {bad} not allowed for {metric}{{{lname}}}")
    for g in a.group_labels:
        if g not in known_labels:
            errs.append(f"{where}: grouping label {g!r} is not a label of any metric in the expression")
    if "histogram_quantile" in a.functions:
        # an aggregation under histogram_quantile must keep the le label
        for m in re.finditer(r"\b(?:sum|avg|max|min)\s+by\s*\(([^)]*)\)", expr):
            if "le" not in [x.strip() for x in m.group(1).split(",")]:
                errs.append(f"{where}: aggregation under histogram_quantile drops `le`")
        if not any(m.endswith("_bucket") for m, _ in a.selectors):
            errs.append(f"{where}: histogram_quantile needs a _bucket metric")
    if legend:
        for ph in re.findall(r"\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}", legend):
            if ph not in a.group_labels and ph not in known_labels:
                errs.append(f"{where}: legend placeholder {{{{{ph}}}}} is not a label of the query")
            elif a.group_labels and ph not in a.group_labels:
                errs.append(f"{where}: legend placeholder {{{{{ph}}}}} is dropped by the aggregation")
    return errs, {m for m, _ in a.selectors}, a


def check(dashboard, catalog, datasource_uid):
    errors = []
    panels = dashboard.get("panels")
    if not isinstance(panels, list) or not panels:
        return ["dashboard has no panels"]
    titles, ids = set(), set()
    metrics_by_panel = []
    for p in panels:
        title = p.get("title", "")
        where = f"panel {title!r}"
        if not title or title in titles:
            errors.append(f"{where}: missing or duplicated title")
        titles.add(title)
        if p.get("id") in ids:
            errors.append(f"{where}: duplicated id")
        ids.add(p.get("id"))
        if not str(p.get("description", "")).strip():
            errors.append(f"{where}: description is empty")
        ds = (p.get("datasource") or {}).get("uid")
        if ds != datasource_uid:
            errors.append(f"{where}: datasource uid {ds!r} != provisioned {datasource_uid!r}")
        targets = p.get("targets") or []
        if not targets:
            errors.append(f"{where}: no targets")
        used, exprs = set(), []
        for t in targets:
            tuid = (t.get("datasource") or {}).get("uid")
            if tuid != datasource_uid:
                errors.append(f"{where}: target {t.get('refId')} datasource uid {tuid!r}")
            expr = t.get("expr", "")
            if not expr.strip():
                errors.append(f"{where}: target {t.get('refId')} has an empty expression")
                continue
            e, mets, a = check_expr(expr, t.get("legendFormat", ""), catalog, f"{where}/{t.get('refId')}")
            errors += e
            used |= mets
            exprs.append((expr, a))
        metrics_by_panel.append((p, used, exprs))
    for name, needed, notes in REQUIRED_PANELS:
        hit = [x for x in metrics_by_panel if needed <= x[1]]
        if not hit:
            errors.append(f"required panel missing: {name} (metrics {sorted(needed)})")
            continue
        p = hit[0][0]
        for note in notes:
            if note not in str(p.get("description", "")):
                errors.append(f"panel {p.get('title')!r}: description lacks the note {note!r}")
        if name == "AI latency p50/p95":
            qs = set()
            for expr, _ in hit[0][2]:
                qs |= set(re.findall(r"histogram_quantile\(\s*([0-9.]+)\s*,", expr))
            if not {"0.5", "0.95"} <= qs:
                errors.append(f"panel {p.get('title')!r}: needs quantiles 0.5 and 0.95, found {sorted(qs)}")
    return errors


def mutations(base):
    def with_expr(old, new):
        def f(d):
            for p in d["panels"]:
                for t in p["targets"]:
                    if old in t["expr"]:
                        t["expr"] = t["expr"].replace(old, new)
                        return d
            raise AssertionError(f"mutation pattern not found: {old}")
        return f

    def drop_panel(fragment):
        def f(d):
            d["panels"] = [p for p in d["panels"] if fragment not in p["targets"][0]["expr"]]
            return d
        return f

    def edit_panel(fragment, field, fn):
        def f(d):
            for p in d["panels"]:
                if fragment in p["targets"][0]["expr"]:
                    p[field] = fn(p[field])
                    return d
            raise AssertionError(fragment)
        return f

    def legend(old, new):
        def f(d):
            for p in d["panels"]:
                for t in p["targets"]:
                    if old in t.get("legendFormat", ""):
                        t["legendFormat"] = t["legendFormat"].replace(old, new)
                        return d
            raise AssertionError(old)
        return f

    def ds(d):
        d["panels"][0]["datasource"]["uid"] = "other"
        return d

    return {
        "unknown own metric": with_expr("pipeline_events_received_total", "pipeline_events_recieved_total"),
        "counter without _total suffix": with_expr("pipeline_dismissals_total", "pipeline_dismissals"),
        "histogram base name instead of _bucket": with_expr("pipeline_ai_analysis_duration_seconds_bucket", "pipeline_ai_analysis_duration_seconds"),
        "deferred DLQ metric": with_expr("pipeline_dismissals_total", "pipeline_dlq_published_total"),
        "kafka metric outside verifiedNames": with_expr("kafka_consumer_fetch_manager_records_lag", "kafka_consumer_fetch_manager_fetch_latency_avg"),
        "kafka producer unverified name": with_expr("kafka_consumer_fetch_manager_records_lag", "kafka_producer_request_rate"),
        "grouping label not declared": with_expr("by (status)", "by (statuss)"),
        "matcher label not declared": with_expr("pipeline_dismissals_total[1h]", "pipeline_dismissals_total{reason=\"x\"}[1h]"),
        "matcher value outside closed set": with_expr("pipeline_dismissals_total[1h]", "pipeline_dismissals_total{outcome=\"deleted\"}[1h]"),
        "regex value outside closed set": with_expr("pipeline_dismissals_total[1h]", "pipeline_dismissals_total{outcome=~\"dismissed|bogus\"}[1h]"),
        "unknown function": with_expr("increase(pipeline_dismissals_total", "increas(pipeline_dismissals_total"),
        "unbalanced parenthesis": with_expr("[1h]))", "[1h])"),
        "invalid duration": with_expr("pipeline_dismissals_total[1h]", "pipeline_dismissals_total[1hh]"),
        "histogram_quantile drops le": with_expr("sum by (le, provider, outcome)", "sum by (provider, outcome)"),
        "missing p95 quantile": with_expr("histogram_quantile(0.95", "histogram_quantile(0.99"),
        "empty expression": with_expr("sum by (outcome) (increase(pipeline_dismissals_total[1h]))", " "),
        "legend placeholder not a label": legend("{{event_kind}}", "{{kind}}"),
        "legend placeholder dropped by aggregation": legend("{{event_kind}}", "{{application}}"),
        "wrong datasource uid": ds,
        "missing lag panel": drop_panel("records_lag"),
        "missing Route L panel": drop_panel("persistence_failures"),
        "missing circuit breaker panel": drop_panel("circuitbreaker_state"),
        "missing throughput note TD-1": edit_panel("pipeline_events_received_total", "description", lambda s: s.replace("TD-1", "")),
        "missing lag note about zero lag": edit_panel("records_lag", "description", lambda s: s.replace("not zero lag", "")),
        "missing NaN note": edit_panel("histogram_quantile", "description", lambda s: s.replace("NaN", "")),
        "empty description": edit_panel("pipeline_dismissals_total", "description", lambda s: ""),
    }


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dashboard", default=str(DASHBOARD))
    ap.add_argument("--contract", default=str(CONTRACT))
    ap.add_argument("--datasource", default=str(DATASOURCE))
    ap.add_argument("--self-test", action="store_true", help="also run controlled mutations (all must be rejected)")
    args = ap.parse_args()
    try:
        contract = yaml.safe_load(Path(args.contract).read_text())
        ds_cfg = yaml.safe_load(Path(args.datasource).read_text())
        raw = Path(args.dashboard).read_text()
    except (OSError, yaml.YAMLError) as exc:
        print(f"ERROR: cannot read inputs: {exc}", file=sys.stderr)
        return 2
    if str(contract.get("version")) != "1.1.0" or contract.get("status") != "approved":
        print(f"ERROR: contract is version={contract.get('version')} status={contract.get('status')}; expected 1.1.0 approved", file=sys.stderr)
        return 2
    try:
        dashboard = json.loads(raw)
    except json.JSONDecodeError as exc:
        print(f"FAIL: dashboard is not valid JSON: {exc}")
        return 1
    uid = ds_cfg["datasources"][0]["uid"]
    catalog = Catalog(contract)
    errors = check(dashboard, catalog, uid)
    for e in errors:
        print(f"FAIL: {e}")
    if errors:
        return 1
    n_targets = sum(len(p["targets"]) for p in dashboard["panels"])
    print(f"OK: {len(dashboard['panels'])} panels, {n_targets} queries conform to contract {contract['version']}")
    if args.self_test:
        failed = 0
        for name, mutate in mutations(dashboard).items():
            mutated = mutate(copy.deepcopy(dashboard))
            found = check(mutated, catalog, uid)
            status = "rejected" if found else "NOT REJECTED"
            if not found:
                failed += 1
            print(f"  mutation [{status}] {name}" + (f" -> {found[0][:110]}" if found else ""))
        # invalid JSON mutation
        try:
            json.loads(raw[:-20])
            print("  mutation [NOT REJECTED] truncated JSON")
            failed += 1
        except json.JSONDecodeError:
            print("  mutation [rejected] truncated JSON")
        total = len(mutations(dashboard)) + 1
        print(f"self-test: {total - failed}/{total} mutations rejected")
        return 1 if failed else 0
    return 0


if __name__ == "__main__":
    sys.exit(main())
