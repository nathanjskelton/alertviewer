# Canaries: installation guide for the platform team

**Audience:** the platform team that installs and runs Alertmanager, Prometheus/Thanos,
Loki, Alloy and alertviewer.

**Related:**
- [`canary-user.md`](canary-user.md): what service teams do (send them this once you're
  done).
- [`../plans/canary.md`](../plans/canary.md): the design discussion and decisions.

A working reference setup is in the dev compose stack (`~/dev/compose-stack`). Every
step below points at the file there that it was proven with.

> **Callouts.** Sections marked **⚠ OPEN QUESTION** depend on facts about production
> that we couldn't settle from the dev environment, mostly Loki tenancy and the Thanos
> topology. Each one says what needs deciding and what the options are. All of them are
> collected in [Open questions](#open-questions) at the end.

---

## How it works

```
 service ──logs──► Alloy ──(canary="true" stream)──► Loki ──► Loki ruler ──────┐
 target ──scrape──► Prometheus ──► Thanos Ruler / Prometheus rules ────────────┤
                                                                               ▼
                                     Alertmanager (per site): canary="true" ──► canary-null
                                                                               │
                                                     alertviewer polls the API │
                                                                               ▼
                    alertviewer canary registry (Mongo "Canary"), checked every ingest cycle
                                                                               │
                         canary gone or unhealthy for longer than grace ──► POST CanaryMissing
                                                                               ▼
                                            same Alertmanager, routed normally on team/severity
```

1. Shared rules (one for Loki, two for Prometheus) turn canary signals into an alert
   named `Canary` with the label `canary="true"`. It fires **continuously** for every
   canary.
2. Each site's Alertmanager routes `canary="true"` to a receiver with no configs, so
   nothing is ever notified.
3. alertviewer's existing poll of each Alertmanager sees the canaries. It takes them
   out of the alert list and records them per Alertmanager in a Mongo collection,
   `Canary`. A canary registers itself the first time it is seen.
4. At the end of each ingest cycle (30s), alertviewer checks every canary. A canary
   that has been gone, or reported `canary_healthy="false"`, for longer than
   `canary.grace.seconds` becomes MISSING. alertviewer then POSTs **`CanaryMissing`** to
   **the Alertmanager the canary came from**, re-sends it every
   `canary.resend.seconds`, and resolves it when the canary returns.
5. If at least half of one source's canaries on one Alertmanager are missing (and there
   are at least 3 of them), alertviewer also sends **`CanaryPipelineDegraded`**. An
   inhibit rule then holds back the **non-critical** `CanaryMissing` alerts for that
   source. Critical ones still notify.

**Detection time:**
- Log canaries: about 9–10 minutes (5m rule window, 1m evaluation, 3m grace, 30s poll).
  Measured 9m07s in the compose stack.
- Scrape canaries: about 4–5 minutes.

**Warm-up:** when alertviewer starts, or when polling of an Alertmanager resumes after a
gap of more than 95s, canaries get one grace period before being judged. While an
Alertmanager is unreachable, its canaries aren't judged at all.

### Version requirements

| Component | Requirement | Why |
|---|---|---|
| alertviewer | the release that includes canaries | the canary registry, Canaries screen, and CanaryMissing |
| Alertmanager | ≥ 0.22 | `matchers` / `source_matchers` / `target_matchers` syntax (the compose stack runs 0.24) |
| Loki | ruler enabled | the compose stack runs 3.3.2 |
| Alloy | `loki.process` with `stage.match`, `stage.limit`, `stage.template`, `stage.output` | the compose stack runs v1.5.1 |
| Prometheus / Thanos Ruler | label templating in alerting rules | standard in both |

---

## Install order

The order matters. Do them in this sequence.

1. **Alertmanager routes, at every site.** This comes first: until the null route
   exists, canary alerts flow through the normal tree, and a catch-all receiver would
   notify on them.
2. **alertviewer upgrade.** Older versions show canaries as ordinary, permanently
   firing alerts.
3. **alertviewer self-monitoring rules.** Before you depend on canaries, make sure you'd
   hear about alertviewer itself failing.
4. **Prometheus canary rules.** Every scrape target gets a canary at once, so see
   [first-rollout noise](#first-rollout-noise).
5. **Alloy explicit-mode match stage.** Harmless until teams start logging `CANARY` lines.
6. **Loki canary rule in every tenant.**
7. **(Optional) Alloy any-logs pipeline.**
8. **Announce to service teams** with `canary-user.md`.

---

## Step 1: Alertmanager (every site)

Reference: `compose-stack/alertmanager/alertmanager.yml`

Add a receiver with no integrations, and make it the **first** child route:

```yaml
receivers:
  - name: canary-null          # no configs: anything routed here is dropped

route:
  # ...existing root settings...
  routes:
    # must stay the first route: nothing else may ever match a canary
    - receiver: canary-null
      matchers:
        - canary = "true"
      continue: false
    # ...existing routes...
```

Add the inhibit rule:

```yaml
inhibit_rules:
  - source_matchers:
      - alertname = "CanaryPipelineDegraded"
    target_matchers:
      - alertname = "CanaryMissing"
      - severity != "critical"
    equal: [ canary_source ]
```

Then check the following:

- **No other inhibit rule or silence may match `canary="true"`.** alertviewer reads
  suppressed alerts too, so this won't produce false "missing" alerts. It does make the
  Alertmanager UI misleading.
- **`CanaryMissing` must route by `team`.** It carries `team=<canary_team>` and
  `severity=<canary_severity>`. Every team that adopts canaries needs a route, exactly as
  for their hand-written alerts.
- **Add a route for `team="unowned"`** to the platform team. Scrape canaries for
  targets nobody has claimed land there.
- **`CanaryPipelineDegraded`** carries `team=<canary.pipeline.team>` (default
  `monitoring`) and `severity=warning`. Route it to the platform team.
- **Grouping:** consider `group_by: [team, canary_source]` for `CanaryMissing`, so an
  outage that affects one team arrives as one notification.

> **⚠ OPEN QUESTION: how is a call-in triggered?**
> We were told `severity=critical` means a call-in, and the design relies on that:
> `canary_severity=critical` → `severity=critical` on `CanaryMissing`. However,
> alertviewer's own "call-in only" filter reads a **`callin`** label (`true` or `1`),
> and some existing rules set `callin: 1` explicitly.
> - If production call-ins are driven by a `callin` label rather than by severity
>   routing, `CanaryMissing` needs to carry `callin` as well. That's a small change in
>   `CanaryService.missingLabels()`.
> - Confirm which mechanism applies before announcing `canary_severity=critical` to teams.

> **⚠ OPEN QUESTION: is each site's Alertmanager an HA cluster?**
> alertviewer tracks canaries **per configured `alertmanager.N`**.
> - If a site's HA members are configured as separate `alertmanager.N` entries,
>   every canary is registered once per member, and `CanaryMissing` is posted to each.
>   Alertmanager gossip deduplicates the notifications, but the Canaries screen shows
>   duplicates.
> - Prefer one entry per site that points at a load-balanced or service URL for the
>   cluster.

---

## Step 2: alertviewer

### Configuration

All settings are optional. These are the defaults:

```properties
canary.grace.seconds=180        # absent/unhealthy this long → MISSING → CanaryMissing
canary.resend.seconds=120       # re-send interval while missing (endsAt = 3x this)
canary.poll.gap.seconds=95      # AM unpolled longer than this → its canaries unjudged; warm-up on resume
canary.degraded.fraction=0.5    # CanaryPipelineDegraded when ≥ this fraction of one source's canaries are missing...
canary.degraded.min=3           # ...and at least this many of that source's canaries have ever been healthy
canary.default.severity=warning # CanaryMissing severity when the canary has no canary_severity
canary.pipeline.team=monitoring # team on CanaryPipelineDegraded: set this to the platform team's team label
canary.auto.retire.days=0       # retire canaries missing this many days (0 = never)
```

Set `canary.pipeline.team` to whatever `team` value routes to the platform team.

Canaries that have never been healthy (a target that has never come up) are left out of
the degraded calculation. Otherwise a few long-dead targets on a small site would trip it.

### Network and access

- **alertviewer now writes to Alertmanager.** It POSTs to `/api/v2/alerts`, or
  `/api/v1/alerts` for an Alertmanager configured with `api.N=v1`. Until now it only
  read. Check that every network policy, ingress, auth proxy and firewall between
  alertviewer and each Alertmanager allows **POST** to that path.
- **Every site's Alertmanager must be in `alertmanager.N`.** Only Alertmanagers that
  alertviewer polls get canaries judged.
- **Mongo:** a new collection, `Canary`, is created automatically. No migration is needed.
- **Who can retire, restore and delete canaries:** alertviewer `admin` users only. Anyone
  who can log in can view the Canaries screen.

### Self-monitoring

Canaries only work while alertviewer is checking them. alertviewer exports:

- `alertviewer_canary_last_evaluation_timestamp_seconds`
- `alertviewer_canaries{state="healthy|missing|retired"}`

They're served at `/actuator/prometheus`, which needs no login in the production profile.

Scrape it, and deploy rules that **do not depend on alertviewer**. Reference:
`compose-stack/prometheus/alertviewer.yml`:

```yaml
- alert: AlertViewerDown
  expr: up{job="alertviewer"} == 0
  for: 2m
  labels: { severity: warning, team: <platform team> }
- alert: AlertViewerCanaryCheckStale
  expr: time() - alertviewer_canary_last_evaluation_timestamp_seconds > 300
  for: 1m
  labels: { severity: warning, team: <platform team> }
```

> **⚠ OPEN QUESTION: what severity for alertviewer being down?**
> While alertviewer is down, no `CanaryMissing` alert can be raised for anything. Decide
> whether that warrants a call-in. The examples use `warning`.

---

## Step 3: Prometheus canary rules

Reference: `compose-stack/prometheus/canary.yml`. Deploy it unchanged wherever the
production alerting rules are evaluated:

```yaml
groups:
  - name: canary
    rules:
      # one canary per scrape target (targets without canary_group)
      - alert: Canary
        expr: label_replace(up{canary_group=""}, "canary_instance", "$1", "instance", "(.*)")
        labels:
          canary: "true"
          canary_source: prometheus
          canary_mode: scrape
          canary_scope: target
          canary_healthy: '{{ if eq $value 1.0 }}true{{ else }}false{{ end }}'

      # one canary per (canary_team, canary_group), healthy while any target is up
      - alert: Canary
        expr: |
          label_replace(
            max by (canary_team, canary_group, canary_severity) (up{canary_group!=""}),
            "canary_service", "$1", "canary_group", "(.*)")
        labels:
          canary: "true"
          canary_source: prometheus
          canary_mode: scrape
          canary_scope: group
          canary_healthy: '{{ if eq $value 1.0 }}true{{ else }}false{{ end }}'
```

How the rules behave:

- **They fire for every target, including down ones.** A down target carries
  `canary_healthy="false"`. This is deliberate: a target that has never come up still
  registers, and gets reported.
- **Identity:** the service name falls back to the scrape `job` when the target has no
  `canary_service`. Targets with no `canary_team` are `unowned`.
- **`canary_scope`** only exists so that promtool doesn't flag the two rules as
  duplicates.
- **Teams claim targets** by adding `canary_team` (and optionally `canary_severity` or
  `canary_group`) as target labels. See `canary-user.md`.

> **⚠ OPEN QUESTION: Thanos Ruler topology vs. per-site Alertmanagers.**
> This is the most important Thanos question. alertviewer expects each canary to arrive
> at **its own site's** Alertmanager, and sends `CanaryMissing` back there.
> - **One Thanos Ruler per site**, querying only that site and sending to that site's
>   Alertmanager: works as designed.
> - **One global Thanos Ruler** that sees every site through Thanos Query and sends to
>   **every** site's Alertmanager: every site receives every other site's canaries.
>   alertviewer would register each canary once per site, and when a canary goes
>   missing it would raise `CanaryMissing` at every site.
>   - Fix either by splitting the rule per site, filtered on the site's external label
>     (for example `up{site="X"}`), with each copy sent only to that site's
>     Alertmanager...
>   - ...or by running the canary rules in each site's Prometheus instead of in Thanos.
>
> **Decide which applies before deploying the rule.** For a first rollout, running the
> canary rules in the local Prometheus at each site is the simplest correct option.

> **⚠ OPEN QUESTION: Thanos query behaviour.** If the rules run in the Thanos Ruler:
> - **Deduplication:** with HA Prometheus pairs, make sure Query deduplicates on the
>   replica label. Without it, each target gets two identical canaries that differ only
>   by the replica label. alertviewer merges them (its identity ignores the replica
>   label, and a healthy copy wins), so this is not fatal, but Alertmanager carries
>   double the alerts.
> - **Partial responses:** set `partial_response_strategy: warn` on the canary group.
>   Then a store or Prometheus that Query can't reach makes only *its* targets'
>   canaries disappear, which is the correct signal. With `abort`, the whole group fails
>   and every Prometheus canary vanishes at once (`CanaryPipelineDegraded`).
> - **External labels:** check which external labels the ruler adds. alertviewer copies
>   `environment` (or the configured `environment.label.alternative`) from the canary
>   onto `CanaryMissing`.

### First-rollout noise

As soon as the Prometheus rules land, **every target that is already down** becomes a
`CanaryMissing` after the grace period. Most of them will be `unowned`, so they go to
the platform team.

Plan for a triage pass. For each one, either fix the target, remove it from scraping,
claim it for a team, or retire its canary on the Canaries screen. You can roll out at
`severity=warning` first, which is already the default.

---

## Step 4: Loki ruler and canary rule

References: `compose-stack/loki/loki-config.yml` (the `ruler:` block) and
`compose-stack/loki/rules/fake/canary.yml`.

The rule:

```yaml
groups:
  - name: canary
    interval: 1m
    rules:
      - alert: Canary
        expr: |
          sum by (canary_team, canary_service, canary_instance, canary_mode, canary_severity) (
            count_over_time({canary="true"} | logfmt [5m])
          ) > 0
        labels:
          canary: "true"
          canary_source: loki
```

It reads **only** `{canary="true"}` streams, which Alloy creates in step 5. Its cost
depends on the number of canary lines (about 1 a minute per canary), not on log volume.

> **⚠ OPEN QUESTION: Loki tenancy.** Production Loki has one tenant per Kubernetes
> namespace, plus others. Loki rules belong to a tenant and only see that tenant's
> streams, so **the canary rule must exist in every tenant that can hold canary
> streams**. Things to answer:
> 1. **How are tenant IDs assigned?** Is it Alloy `stage.tenant`, `loki.write`
>    `tenant_id`, or a `__tenant_id__` label from the namespace? The canary stream must
>    end up in the same tenant as the service's other logs (see step 5).
> 2. **How are Loki rules deployed per tenant today?** Ruler local storage
>    (`<dir>/<tenant>/*.yml`), object storage, or the ruler API / `lokitool rules sync`?
>    The canary rule should be generated for every tenant by the same mechanism,
>    ideally from the namespace list in gitops.
> 3. **New namespaces:** how does a new tenant get the rule automatically? Without it,
>    canaries from a new namespace silently never register.
> 4. **The "plus others" tenants** (non-K8s hosts such as Hadoop and NiFi?): where is
>    that list, and which Alloy sends to them?
>
> **Rejected alternatives:**
> - Sending all canaries to one dedicated `canary` tenant (one rule).
> - Loki federated rules across tenants.
>
> Both are simpler, but neither tests each tenant's own path. A tenant that is
> throttled, at its stream limit, or failing to load its rules would go unnoticed, and
> catching exactly that is the point.

> **⚠ OPEN QUESTION: which Alertmanager does each Loki ruler send to?**
> In the compose stack one Loki sends to site 1. In production:
> - Is there one Loki per site, or a shared one?
> - If shared, canaries must reach the right site's Alertmanager. Options:
>   - Loki's per-tenant ruler Alertmanager overrides, if tenants map to sites (verify
>     support in our Loki version);
>   - separate rulers per site.
> - Sending to every site's Alertmanager causes the same duplication problem as the
>   global Thanos Ruler above.

---

## Step 5: Alloy

### Explicit mode (needed for log canaries at all)

Reference: `compose-stack/alloy/alloy1.alloy`

Add a stage that moves lines starting with `CANARY ` into a canary stream. In Kubernetes
pipelines it must come **after** `stage.cri` / `stage.docker`, so it sees the
application's own line rather than the runtime's wrapper:

```alloy
stage.match {
  selector = "{namespace=~\".+\"} |~ \"^CANARY \""   // compose stack uses {job=~".+"}

  stage.static_labels {
    values = { canary = "true" }
  }
}
```

The line keeps all its other labels and its tenant, so it lands in the service's own
tenant. The per-line cost is one prefix regex check.

> **⚠ OPEN QUESTION: how strict should matching be?** The match requires the line to
> **start** with `CANARY `. Many applications log through frameworks that prefix a
> timestamp or level, or write JSON. Those teams have to print the canary line straight
> to stdout (which is what `canary-user.md` tells them).
> - **Alternative:** match `|= "CANARY canary_team="` anywhere in the line. That's more
>   forgiving, but the Loki rule's `logfmt` would then also parse the prefix (timestamp,
>   level), which mostly works but is less predictable, and JSON lines would still need
>   a separate rule.
> - Decide before announcing the line format.

### Any-logs mode (optional)

Reference (non-K8s, static): `compose-stack/alloy/alloy2.alloy`. Proven in the compose
stack: about 1 canary line a minute from a source writing 0–10 lines a minute.

For Kubernetes, the intended design is below. **It has not been built or tested.**
Items marked VERIFY need checking against our Alloy version.

1. **Copy the opt-in pod labels into stream labels**, in the existing `discovery.relabel`:

   ```alloy
   rule {
     source_labels = ["__meta_kubernetes_pod_label_alertviewer_canary"]
     target_label  = "canary_optin"
   }
   rule {
     source_labels = ["__meta_kubernetes_pod_label_alertviewer_canary_team"]
     target_label  = "canary_optin_team"
   }
   // likewise canary_optin_service (default it to the app label) and canary_optin_severity
   ```

   These are low-cardinality labels, and only on opted-in pods. **Drop them in the main
   pipeline** (`stage.label_drop`) so normal streams don't change. Structured metadata
   is an alternative if you'd rather not add labels at all.

2. **Send the log source to both pipelines:** the existing one and a canary one.

   ```alloy
   loki.process "canary_any_logs" {
     forward_to = [loki.write.default.receiver]

     stage.match {
       selector = "{canary_optin!=\"any-logs\"}"
       action   = "drop"
     }
     stage.limit {
       rate                = 0.0167                  // ~1 line a minute
       burst               = 1
       by_label_name       = "canary_optin_service"  // VERIFY: should key on namespace+service
       max_distinct_labels = 10000
       drop                = true
     }
     stage.template {
       source   = "canary_line"
       // VERIFY: that stream labels are readable in the template; otherwise extract them first
       template = "CANARY canary_team={{ .canary_optin_team }} canary_service={{ .canary_optin_service }} canary_mode=any-logs canary_severity={{ or .canary_optin_severity \"warning\" }}"
     }
     stage.output { source = "canary_line" }
     stage.label_keep { values = ["namespace", "canary_optin_service"] }   // plus whatever tenant routing needs
     stage.static_labels { values = { canary = "true" } }
   }
   ```

3. **Tenant:** the canary copy must land in the **same tenant** as the original. If the
   tenant is set by a stage in the main pipeline *after* the fan-out, the canary
   pipeline has to set it the same way. This is tied to the tenancy question above.

**Cost:**
- Alloy makes one extra in-memory pass per line for opted-in pods. Other pods are
  dropped at the first stage.
- Loki gets about 1 small line a minute per opted-in service.

### Non-Kubernetes hosts (Hadoop, NiFi, …)

- **Explicit mode** works unchanged if the host's Alloy pipeline has the match stage.
- **Any-logs mode:** use the static form from `alloy2.alloy`, with team and service
  written into that host's config.
- A cron job emitting the canary line proves only that log shipping works, not the
  application. Say so to the owning team.

---

## Verification checklist

After each step:

**Step 1 — Alertmanager:**
`amtool check-config` passes. `amtool config routes test canary=true` → `canary-null`.

**Step 2 — alertviewer:**
- The CANARIES menu item appears.
- `/actuator/prometheus` shows `alertviewer_canary_last_evaluation_timestamp_seconds`,
  advancing every ~30s.

**Step 3 — Prometheus rules:**
- `promtool check rules` passes.
- The rules page shows the `canary` group firing.
- `amtool alert query canary=true` lists them, with receiver `canary-null`.
- They appear on the Canaries screen within a minute, under the right Alertmanager and
  **only** that one.

**Step 4 — Loki rule:**
- `GET /loki/api/v1/rules`, per tenant, shows the `canary` group.
- After one team's first canary line, `{canary="true"}` returns the line, and the canary
  appears on the screen.

**End-to-end:** stop one test canary. Within the expected time (about 10 minutes for
logs, 5 for scrape), `CanaryMissing` arrives with the correct `team` and `severity` and
reaches that team's receiver. Restart the canary and confirm it resolves.

**Degraded:** with at least 3 healthy canaries from one source on a test site, break
that source (for example, stop the ruler). You should get one `CanaryPipelineDegraded`,
non-critical `CanaryMissing` inhibited, and critical ones still delivered.

---

## Operating it

- **Retire** canaries for things removed on purpose (Canaries screen, admin only). A
  retired canary comes back by itself if it reports again.
- **Audit trail:** every retire, restore or delete is logged at **WARN** with the user and
  the canary, whoever did it: an admin through the screen or API, or alertviewer itself
  when auto-retire is on (`user=auto-retire (...)`). Refused attempts (not an admin, or
  not logged in) and attempts on canaries that don't exist are logged at WARN too.
  Search the log for `AUDIT canary`:
  ```
  WARN ... AUDIT canary RETIRED by user=alice id=… alertmanager=site1 source=loki team=team1 service=svc instance=- severity=critical previousState=MISSING
  WARN ... AUDIT canary DELETE REFUSED for user=bob id=…: not an admin
  ```
  WARN is deliberate. Deployments normally run `net.njsdomain` at WARN, so INFO lines
  would never reach the log.
- **Auto-retire** (`canary.auto.retire.days`) is off by default. Turn it on if
  per-instance canaries churn and nobody retires them.
- **Silences** on `Canary` alerts have no effect. To quiet a known outage, silence
  `CanaryMissing`.
- **Mass disappearance** shows as `CanaryPipelineDegraded` per (Alertmanager, source).
  It resolves by itself when fewer than the threshold remain missing.
- **Restarting alertviewer** is safe. Registry state is in Mongo, and the warm-up stops
  a restart from looking like an outage. While alertviewer is down, open `CanaryMissing`
  alerts expire after about 6 minutes (3× resend), and are re-raised after restart.

---

## Open questions

| # | Area | Question | Blocks |
|---|---|---|---|
| 1 | Call-ins | Is a call-in triggered by `severity=critical` routing or by a `callin` label? If by the label, `CanaryMissing` must carry it (small code change). | announcing `canary_severity=critical` |
| 2 | Alertmanager | Is each site's Alertmanager an HA cluster, and how is it listed in alertviewer (`alertmanager.N`)? One entry per site is needed. | step 2 |
| 3 | Thanos | One Thanos Ruler per site, or a global one sending to every site? A global one breaks the per-site model unless the rules are split per site, or run in the local Prometheus instead. | step 3 |
| 4 | Thanos | Query deduplication across HA replicas, `partial_response_strategy`, and external labels on the ruler. | step 3 |
| 5 | Loki tenancy | How are tenant IDs assigned? How are rules deployed per tenant? How does a new namespace get the rule? Where is the "other tenants" list? | step 4 |
| 6 | Loki ↔ sites | Is there one Loki per site, or a shared one? Which Alertmanager does each ruler send to? | step 4 |
| 7 | Alloy | Should the canary line be matched only at the start of the line, or anywhere? What about JSON loggers? | step 5, the line format announced to teams |
| 8 | Alloy | Any-logs in K8s: opt-in mechanism (stream labels vs. structured metadata), label access in `stage.template`, the `stage.limit` key, tenant handling. Needs building and testing. | step 5 (optional) |
| 9 | Self-monitoring | Severity, and on-call ownership, for `AlertViewerDown` / `AlertViewerCanaryCheckStale`. | step 2 |
| 10 | Ownership | Which `team` value is the platform team (`canary.pipeline.team`, the `unowned` route)? | steps 1–2 |
