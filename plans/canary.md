
# Background

We are working in a large environment with a K8s installation running most services, several one-off services or legacy services running outside of K8s like Hadoop and NiFi, and a monitoring stack consisting of Prometheus, Loki, Thanos, Grafana, Alloy. We use argo to deploy and all of the alerts are deployed via helm charts using gitops. 

Alerts are viewed using this tool, alertviewer, not the alertmanager UI.

# Initial Idea

We have a need to all ow teams to create canary alerts on logs originating from each type of service within the cluster to alert us if any particular type of service is not sending its logs and/or firing alerts based on the logs to alertmanager.

We need to do this for prometheus as wel l but that may be a different animal-- we scfape endpoints with prometheus and we need an alert if a particular endpoint is not working so ideally a canary alert that is always firing for each endpoint.

Then, my thought is to have these "special" log entries and prom metrics fire alerts that alertmanager does not actually "show anyone", in other words the canary is always firing and I suppose you'd be able to see it in alertmanager but alertviewer (this tool) could "hide" it and show each endpoint and its log/metric "health" on a separate screen usign this data.

In addition, alertmanager would only not route these messages anywhere... they would simply be ingested by alertviewer for health status. Then, alertviewer can provide the ability to fire an alert back at alertmanager if it detects a problem with an endpoint, causing a normal alert.

Ideally, developers of monitored endpoints would not have to write alerts for each service-- ideally they could simply add a metric called "Canary={timestamp}" or a log entry reading "Canary {timestamp}" and these would fire a "common" alert that is pre-defined and cause all endpoitns that send Canaries to fire an alert all the time.

I am open to other idea, lets discuss.


# Design Plan

## Goal

Answer one question for every thing that emits logs or is scraped by Prometheus: **"if this thing needed to fire an alert right now, would that alert reach Alertmanager?"**

This is a test of the alert *pipeline* (source → Alloy/scrape → Loki/Prometheus → ruler → Alertmanager), not a test of service health. A service that is up but whose logs are not reaching Loki, or whose ruler is broken, should be reported. A service that is down will naturally be reported too, because it stops producing canaries.

### Decisions so far
- **Granularity is per canary.** The team decides how many "things" exist by choosing the identity labels it emits. One canary per service type, per instance, or anything in between.
- **Purpose is pipeline testing**, so canaries must travel through the real ruler → Alertmanager path. Alertviewer does not query Loki or Prometheus directly to decide health.
- **No out-of-band fallback.** If Alertmanager itself is down, nothing can alert. That is out of scope (covered by the existing Watchdog / dead man's switch, if any).
- **Two log modes, chosen by the team:** explicit canary lines, or "any logs" mode (no code change). Any-logs mode must be cheap for Alloy and Loki.
- **Build against the compose test stack** (Prometheus, Loki, 2× Alloy). In production, the Prometheus canary rules go to the **Thanos Ruler** first. Loki canary rules always go to the Loki ruler.
- **About 10 minutes of detection latency is acceptable.**
- **Ownership and severity come from the canary itself** (`canary_team`, `canary_severity`). Alertviewer maps them to `team` and `severity` on `CanaryMissing`. `critical` = call-in; the default is `warning`. (The label names were confirmed in chat.)
- **A mass outage must not hold back critical canaries.** `CanaryPipelineDegraded` is non-critical and inhibits only the non-critical `CanaryMissing` alerts. A critical canary still pages during an outage.
- **One alertviewer, several sites.** Each site has its own Alertmanager (the compose stack has two: `alertmanager`/PROM1 and `alertmanager2`/PROM2). Canaries are tracked **per Alertmanager**, and `CanaryMissing` is sent back to the Alertmanager the canary came from. Two AMs are never treated as duplicates of each other.
- **Loki multi-tenancy is deferred.** Production has one tenant per namespace plus others, but we build on the compose stack's single-tenant Loki first. The per-tenant rule deployment (option (a) under open question 5) gets worked out before production.

## Overview

```
  app / host ──logs──► Alloy ──(canary stream)──► Loki ──► Loki ruler ─┐
                                                                       ├─► Alertmanager ──(null receiver)
  scrape target ──────► Prometheus ──► ruler (up == 1) ────────────────┘          │
                                                                                   │ API poll (existing ingester)
                                                                                   ▼
                                                                   alertviewer: canary registry
                                                                    - health screen
                                                                    - canary missing → POST CanaryMissing to AM
                                                                                   │
                                                                                   ▼
                                                                   Alertmanager routes CanaryMissing normally
```

1. Every canary source produces an alert named `Canary` with label `canary="true"` that fires **continuously**.
2. Alertmanager routes `canary="true"` to a null receiver. Nobody is notified, but the alerts are visible through the AM API.
3. Alertviewer's existing ingester sees them, diverts them out of the normal alert flow, and records "last seen" per canary in a registry.
4. When a registered canary disappears, alertviewer POSTs a `CanaryMissing` alert to Alertmanager carrying the canary's team/routing labels, so it routes like any other alert.
5. A separate screen in alertviewer shows every canary and its state.

## Canary identity

A canary is identified by a fixed set of labels, which are the same for logs and metrics:

| label | required | meaning |
|---|---|---|
| `canary_team` | yes | owning team; copied onto `CanaryMissing` for routing |
| `canary_service` | yes | the "type" of thing |
| `canary_instance` | no | set it to get one canary per instance; leave empty for one per service |
| `canary_severity` | no | severity of the resulting `CanaryMissing` (`critical` = call-in). Default `warning` |
| `canary_source` | set by rule | `loki` or `prometheus` |
| `canary_mode` | set by rule/Alloy | `explicit`, `any-logs`, or `scrape` |

Alertviewer's registry key is a hash of `(alertmanager, canary_source, canary_team, canary_service, canary_instance)`, where `alertmanager` is the configured AM name (`alertmanager.name.N`) the canary was polled from. `canary_severity` is an attribute, not part of the identity. Changing it doesn't create a new canary.

The canary alert deliberately has no `team` or `severity` labels. A canary that is misrouted can't page anyone, and no team route can match it.

How granularity works: if every pod of a deployment emits a canary with `canary_service=foo` and no instance, then the canary stays healthy as long as *any* pod's logs reach the ruler. If the team sets `canary_instance=<pod>`, each pod is tracked separately, and a pod that goes away will show up as missing (see Retirement).

## Logs (Loki)

### Rule of thumb for cost
Loki rules never touch the full log volume. Alloy routes all canary traffic into small dedicated streams carrying the label `canary="true"`, and the one shared Loki rule selects only `{canary="true"}`.

### Mode 1: explicit canary
The application logs a line at least once a minute:

```
CANARY canary_team=ops canary_service=nifi-ingest canary_instance=node3 ts=2026-12-04T18:00:00Z
```

- `canary_instance` is optional. `ts` is optional and informational only (phase 2: pipeline lag).
- Alloy matches lines that start with `CANARY ` (a cheap substring check per line) and adds the static label `canary="true"`, which moves the line into a canary stream. The line is still stored in Loki and is still searchable.
- This works the same for non-K8s hosts (Hadoop, NiFi) running Alloy. A cron job can emit the line if the app itself can't, but then it only tests the log shipping, not the app.

### Mode 2: any logs (opt-in)
No code change is needed. The team opts in per workload:
- **K8s:** pod label `alertviewer/canary: any-logs` (plus `alertviewer/canary-team`, and optionally `alertviewer/canary-service`, which defaults to the app/deployment name).
- **Non-K8s:** a static label set in that host's Alloy config.

Alloy handles it with a second pipeline:
1. The log source fans out to the normal pipeline (unchanged) and to a small canary pipeline.
2. The canary pipeline drops everything not opted in, then applies `stage.limit` (keyed by service, `drop = true`) at about 1 line per minute per service.
3. It rewrites the surviving line into the same `CANARY canary_team=... canary_service=...` format, sets `canary="true"`, drops unneeded labels, and writes it to Loki.

The result: an opted-in service adds about 1 small line per minute to Loki, whatever its real log volume. Alloy's extra cost is one in-memory pass per line with an early drop.

Caveat: a quiet service that genuinely logs nothing for longer than the rule window will show as missing. Such services should use explicit mode.

> TO VERIFY: `stage.limit` options (`by_label_name`, `max_distinct_labels`, `drop`) in our Alloy version; fan-out via multiple `forward_to`; best way to template the line (`stage.template` + `stage.output`).

### Shared Loki rule (one rule, deployed once via the monitoring helm chart)
```yaml
- alert: Canary
  expr: |
    sum by (canary_team, canary_service, canary_instance, canary_mode, canary_severity) (
      count_over_time({canary="true"} | logfmt [5m])
    ) > 0
  labels:
    canary: "true"
    canary_source: loki
```
The `canary_` prefix avoids `logfmt` collisions with existing stream labels (which would otherwise produce `*_extracted` labels).

## Metrics (Prometheus)

Every scrape target already has `up`, so no app change is needed. Shared rules (evaluated where each team's real alerts are evaluated, see open questions):

```yaml
# per-target canary (default for every target)
- alert: Canary
  expr: |
    label_replace(up{canary_group=""} == 1, "canary_instance", "$1", "instance", "(.*)")
  labels: { canary: "true", canary_source: prometheus, canary_mode: scrape }

# grouped canary: the team sets canary_group via relabeling / ServiceMonitor to get one canary per group
- alert: Canary
  expr: max by (canary_team, canary_group) (up{canary_group!=""} == 1)
  labels: { canary: "true", canary_source: prometheus, canary_mode: scrape }
```
- `up == 1` means a failed scrape makes the canary disappear. That is correct for this goal, because a target that can't be scraped can't fire metric alerts either.
- A target that drops out of service discovery also disappears and is caught by the registry.
- Label mapping (`canary_team`/`canary_service` from `job`/namespace/team labels) needs finalizing against our real target labels.
- An app-emitted heartbeat gauge (`canary_heartbeat_timestamp_seconds`) is **not** in scope. It tests app logic rather than the pipeline.

## Alertmanager config
Applies to every site's Alertmanager.
- First child route in the tree: matcher `canary="true"`, receiver `canary-null` (no configs), `continue: false`. It must come before the `jira` route and the catch-all routes.
- No inhibit rule may target `canary="true"`. Document that silencing a canary looks the same as a missing canary.
- An inhibit rule (AM ≥ 0.22 matcher syntax, so fine on 0.24) that only holds back non-critical alerts:
  ```yaml
  inhibit_rules:
    - source_matchers: [ alertname="CanaryPipelineDegraded" ]
      target_matchers: [ alertname="CanaryMissing", severity!="critical" ]
      equal: [ canary_source ]
  ```
- `CanaryMissing` and `CanaryPipelineDegraded` route through the normal tree on `team`/`severity`, like any hand-written alert. `CanaryPipelineDegraded` is fixed at `severity=warning` and `team=<monitoring team>` (configurable in alertviewer).

## Alertviewer changes

### Backend
- **Ingest** (`ingest/alertmananer/AlertIngester.java`): alerts with `canary="true"` are diverted to a new `CanaryService` and never enter normal alert storage, history, or Jira/wraith. Each canary is recorded against the AM it was polled from (one site per AM; nothing is deduplicated across AMs).
- **Registry** (new Mongo collection `CanaryEntry`): id/hash, identity labels, source, mode, firstSeen, lastSeen, state (`HEALTHY`, `MISSING`, `RETIRED`), missingSince, lastNotified.
  - It registers a canary automatically the first time that canary is seen.
- **Evaluator** (scheduled, alongside `IngestScheduler`):
  - `lastSeen` older than the grace period → `MISSING` → POST `CanaryMissing` to **the same AM the canary came from**, with the `canary_*` labels, `team` (= `canary_team`), `severity` (= `canary_severity`, default `warning`), and a summary.
  - Re-POST every few minutes with a fresh `endsAt` while still missing.
  - On recovery, POST with `endsAt=now` → `HEALTHY`.
  - If more than X% of one `(AM, canary_source)` pair's canaries go missing within a window, also send one `CanaryPipelineDegraded` to that AM. Individual `CanaryMissing` alerts are still sent. AM inhibition hides the non-critical ones, and critical ones still page.
  - If polling an AM fails, skip evaluating that AM's canaries; don't mark them missing. An AM that can't be reached is already visible in alertviewer and is out of scope.
- **AlertManagerClient** gains a POST-alerts method. It currently only reads. It has to support both `api.N=v2` (`/api/v2/alerts`) and `v1` (`/api/v1/alerts`), because the config allows either.
- **Self-monitoring:** export `alertviewer_canary_last_evaluation_timestamp_seconds` and gauges by state via the existing `/prometheus` actuator. A normal Prometheus rule alerts if the evaluator is stale or alertviewer is down, so alertviewer is not a silent single point of failure.

### Detection latency (rough)
rule window (5m) + rule eval interval + AM alert expiry after the rule stops (about 4× the eval interval) + alertviewer poll (30s) + grace. With 1m eval, expect about 10–12 minutes. Tunable via grace and window.

### Retirement
- A **Retire** action on the UI removes the canary from expectation. If it reappears, it re-registers automatically.
- Optional auto-retire after N days missing (configurable, default off) for per-instance canaries that churn.

### Frontend
- New route/page "Canaries": table grouped by team, with service, instance, source, mode, state, last seen, missing since, and a retire action. Filter by state and team.
- Canary alerts are hidden from the main alert list (they're never stored there, so this is automatic).

## Test environment (compose stack, `~/dev/compose-stack`)

What's there today:
- **Site 1:** `prometheus` (v2.39.1, `environment=PROM1`) → `alertmanager` (v0.24.0, :9093).
- **Site 2:** `prometheus2` (`environment=PROM2`) → `alertmanager2` (:9193). It already scrapes `idonotexist:564` (`up == 0`), which gives us a free "missing" test case.
- **`loki`** (3.3.2, single binary, `auth_enabled: false` → single tenant `fake`). **No ruler is configured.**
- **`alloy1` and `alloy2`** (v1.5.1). Each tails `/var/log/demo/demo.log`, where `entrypoint.sh` writes 0–10 `Alloy N log <ts>` lines per minute, and pushes it with `job=alloy-demo, instance=alloyN`.
- **Alertviewer** runs from the dev build directly on the host (not in compose) and polls both AMs. Both AM configs already have a `default-receiver` with no configs.

Changes needed to exercise the design:
1. **Loki:** add a `ruler` block (local storage at `/loki/rules`, `alertmanager_url` pointing at `http://alertmanager:9093` for site 1, `enable_api: true`). Mount `loki/rules/fake/canary.yml` with the canary rule.
   - Open question: in production, which site's AM does each Loki ruler send to? For compose, site 1 only.
2. **alloy1 = explicit mode:** `entrypoint.sh` also writes `CANARY canary_team=team1 canary_service=alloy-demo canary_instance=alloy1` once a minute. `alloy1.alloy` gains a `loki.process` with a `stage.match` on `|= "CANARY "` that adds `canary="true"`.
3. **alloy2 = any-logs mode:** `alloy2.alloy` fans out to a canary `loki.process` with `stage.limit` → rewrite line → `canary="true"`. The random 0–10 lines/min gives a realistic, bursty source.
   - Test: stop alloy2's writer loop (or the container) and confirm `CanaryMissing` arrives within about 10 minutes.
4. **Both Prometheus instances:** add the canary rules to `alert.yml`. Add a `canary_team` label to one static target to test ownership. The rest show up as `unowned`.
5. **Both AMs:** add the `canary-null` route as the first child route and the inhibit rule.
6. **Test checklist:**
   - canaries appear on the Canaries screen per AM and are absent from the main list;
   - stopping a source → `CanaryMissing` on the right AM with the right `team`/`severity`;
   - restarting the source → resolved;
   - stopping Loki → `CanaryPipelineDegraded`, non-critical canaries inhibited, critical ones still delivered;
   - stopping alertviewer → its self-monitoring alert fires.

## Phases
1. **Logs explicit mode end-to-end:** Alloy canary label, Loki rule, AM null route, alertviewer ingest diversion, registry, evaluator, `CanaryMissing`, basic screen.
2. **Prometheus `up` canaries** and grouped canaries.
3. **Any-logs mode** in Alloy.
4. Mass-disappearance (`CanaryPipelineDegraded`), self-monitoring metrics, retirement polish.
5. Nice-to-haves: pipeline lag from `ts`, team-level health summary, per-canary grace overrides.

## Open questions
1. Where are alerting rules evaluated today: Prometheus-local rules, Thanos Ruler, or both? Canary rules should run in the same place as real alerts so they test the same path. If both, should there be canaries for each?
NJS: we support both although most rules are in the thanos ruler. In this test environment i have a compose stack with prometheus, loki and 2 alloys. We will build to that but when i deploy this I will be putting the rules we generate in the ruleset for the Thanos ruler to start.
AI: Agreed. We build and test against the compose stack (Prometheus evaluates the rules locally there), and the same rule files go to the Thanos Ruler for deploy. Notes:
AI: - This only applies to the Prometheus canaries. The Loki canary rules always run in the Loki ruler, because Thanos Ruler can't evaluate LogQL.
AI: - Under Thanos Ruler, `up` is read through Thanos Query. I suggest `partial_response_strategy: warn` on the canary group. Then a Prometheus/store that Query can't reach makes only *its* targets' canaries disappear, which is the correct signal. With `abort`, the whole group fails to evaluate, and every Prometheus canary goes missing at once (`CanaryPipelineDegraded`).
AI: - If production Prometheus runs as HA pairs behind Thanos, `up` must be deduplicated (Query dedup on, or `max by` the identity labels). Otherwise the canaries can flap between replicas.
AI: - I'll add a "Test environment" section describing the compose stack. Please tell me what Alertmanager setup is in it, if any, and how alertviewer points at it.
NJS (chat): two AMs in the stack, because one alertviewer monitors multiple sites. Alertviewer's dev build runs on the host, not in compose.
AI: Done, see "Test environment". Important correction to my draft: the two AMs are separate sites, not an HA pair. Canaries are now tracked per AM, and `CanaryMissing` goes back to the AM it came from.
2. What labels do our log streams and scrape targets actually carry for team/service? This decides the default mapping into `canary_team`/`canary_service`.
NJS: the tag "team" is on our alerts and is defined by the team authoring the alert.
AI: So `team` is a property of an alert, not of log streams or scrape targets. That means the canary itself has to say who owns it:
AI: - Explicit log canary: in the line (`canary_team=ops`).
AI: - Any-logs mode: from the opt-in pod label (`alertviewer/canary-team`) or the host's Alloy config.
AI: - Prometheus: a target label `canary_team` that the team sets in its ServiceMonitor/PodMonitor/scrape config relabeling.
AI: - Targets with no `canary_team` still get a canary with `canary_team="unowned"`. They show up on the screen, and their CanaryMissing goes to the monitoring team.
AI: I'd keep the label named `canary_team` on the `Canary` alert itself, rather than `team`, for two reasons. It avoids `logfmt`/stream-label collisions in Loki. And it guarantees no team route can ever match a Canary alert, even if the null route is misordered. Alertviewer copies `canary_team` → `team` when it builds `CanaryMissing`, so that alert routes exactly like a hand-written one. OK?
NJS (chat): fine
3. Grace period and rule window: is about 10 minutes of detection latency acceptable?
NJS: yes
AI: Noted. Defaults: 5m rule window, 1m eval, 3m grace in alertviewer (configurable).
4. Should `CanaryMissing` severity be fixed, or set per canary (e.g. a `canary_severity` field)?
NJS: per canary. we use "Critical" severety to trigger callin and all canaries failing wont be a callin.
AI: Per canary, via a `canary_severity` field (log line / pod label / target label). The default when it's absent is `warning`, so a team opts in to a call-in. As with team, it isn't named `severity` on the Canary alert itself, so a misrouted always-firing canary can never page anyone. Alertviewer copies it to `severity` on `CanaryMissing`.
AI: I read "all canaries failing won't be a callin" as: `CanaryPipelineDegraded` (mass disappearance) is fixed at non-critical. Please confirm, because there is a consequence. `CanaryPipelineDegraded` inhibits the individual `CanaryMissing` alerts, so when Loki or the ruler breaks, a team's critical canary would *not* page. Is that what you want? If not, the alternative is to inhibit only the non-critical `CanaryMissing` alerts, so critical ones still page during an outage.
NJS (chat): mass outage should not hold back the critical ones.
AI: Done. The inhibit rule now targets only `severity!="critical"` (see "Alertmanager config").
5. Are multiple Loki rulers or tenants involved? The rule needs deploying to each tenant that has canary streams.
NJS: yes, we have multiple tennants. one per K8s namespace plus others.
AI: This is the biggest change to the draft. Loki ruler rules are per tenant, so "one shared rule" becomes "the same rule in every tenant". Options:
AI: (a) **Deploy the canary rule group into every tenant.** It's generated by the monitoring helm chart from the tenant list (or a list of namespaces that opt in), so a new namespace gets it via gitops. This tests each tenant's real path, including per-tenant failures that matter in practice: an ingestion rate limit hit, the stream limit reached, or a tenant's rules failing to load. Cost: N copies of a tiny rule, each reading only `{canary="true"}`.
AI: (b) **Alloy sends canary lines to a single dedicated `canary` tenant**, with one rule. It's simpler, but it skips the per-tenant path, so a tenant being throttled or dropped would go unnoticed. I'd reject this for pipeline testing.
AI: (c) **Loki federated rules** (one rule group reading several tenants). Same blind spot as (b), and I'm not sure our Loki version supports it. Not recommended.
AI: Recommend (a). Questions back: how do tenant IDs get assigned today (Alloy `stage.tenant`/`tenant_id` from namespace?), and how are Loki rules deployed per tenant now (ruler storage, ConfigMap per tenant, or the ruler API)? The helm template needs to hook into whichever it is. Also, are the "plus others" tenants (non-K8s hosts?) listed somewhere we can template from?
NJS (chat): don't know yet. Build on the local Alloy/Loki and figure it out later.
AI: Deferred. The compose Loki is single-tenant (`auth_enabled: false`), so the rule goes in `rules/fake/`. Still to answer before production: how tenant IDs are assigned, how per-tenant rules are deployed, and which site's AM each Loki ruler sends to.

## Implementation notes (built 2026-12-04)

What was built, and where it differs from the design above:

- **Backend:** `backend/.../canary/` (`CanaryService`, `CanaryEntry`, `CanaryRepo`, `CanaryEndpoint`). `AlertIngester` diverts `canary="true"` alerts, calls `record()` per successful AM poll, and calls `evaluate()` at the end of each ingest cycle. `AlertManagerClient.postAlerts()` posts to `/api/{v1|v2}/alerts`. Settings and metrics are documented in `backend/README.md`. Tests: `CanaryServiceTest`.
- **Frontend:** CANARIES page (`CanaryList.vue`). One card per alertmanager, with state filters, search, and retire/restore/delete for admins. It refreshes every 30s.
- **Changed: scrape canaries fire for every target, not `up == 1`.** The rule fires from `up` with `canary_healthy="true|false"`, and alertviewer treats `false` as failing. With `up == 1`, a target that never came up (like `idonotexist:564`) would never register, so it could never be reported. Targets that disappear entirely are still caught by their absence.
- **Changed: a silenced canary does not look missing.** The AM API returns suppressed alerts, so silencing a canary does nothing. To stop expecting a canary, retire it.
- **Added: warm-up.** After alertviewer starts, or when polling of an AM resumes after a gap of more than 95s, canaries get one grace period before being judged. Otherwise an AM restart, which wipes the alerts until the rulers resend them, would read as every canary missing.
- **Added: the `canary_scope: target|group` label** on the two Prometheus rules, only so promtool doesn't flag them as duplicates.
- **Mass outage:** individual `CanaryMissing` alerts are always sent, and AM inhibition does the suppressing (`severity!="critical"`), so critical canaries still page.
- **Compose stack:** Loki ruler + `loki/rules/fake/canary.yml` → alertmanager (site 1). alloy1 = explicit mode (`CANARY_LINE` in compose); alloy2 = any-logs (`stage.limit` ~1/min). `prometheus*/canary.yml`, new prom1 scrape jobs (loki, alloy as a group, alertviewer), and `prometheus/alertviewer.yml` self-monitoring. Both AMs have `canary-null` as the first route, plus the inhibit rule. Demo switches: `podman exec compose-stack_alloy1_1 touch /var/log/demo/pause-canary` and `podman exec compose-stack_alloy2_1 touch /var/log/demo/pause-logs` (`rm` to undo).
