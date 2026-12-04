# Canaries: a guide for service teams

**Audience:** developers who deploy services to the platform and rely on its monitoring
(Prometheus, Loki, Alertmanager, alertviewer).

**In one sentence:** a canary is a signal your service sends all the time. While it keeps
arriving, it proves that if your service ever needed to fire an alert, that alert would
reach Alertmanager. When it stops arriving, you get an alert.

---

## Why this exists

The alerts you write for your service, such as "error rate too high" or "queue backing
up", only work if the whole path behind them works:

```
your service ──logs──► Alloy ──► Loki ──► Loki ruler ──────┐
             ──metrics (scrape)──► Prometheus ──► ruler ───┴──► Alertmanager ──► you
```

If any part of that path breaks for your service, your alerts go quiet. Quiet looks the
same as "everything is fine". Examples:
- your logs stop being shipped;
- your metrics endpoint stops being scraped;
- your namespace's Loki tenant hits a limit;
- a ruler stops evaluating.

A canary is an alert that fires **all the time** on purpose and travels that same path.
Alertmanager sends canaries nowhere, so they never notify anyone. alertviewer watches
them. If one stops arriving, alertviewer raises a real alert called **`CanaryMissing`**,
addressed to your team.

So a canary does not tell you that your service is healthy. It tells you that your
monitoring of your service still works. (In practice a service that is down also stops
producing canaries, so you hear about that too.)

## What you have to do

It depends on which signals you want covered. The three kinds can be combined.

| Kind | Covers | Effort |
|---|---|---|
| **Scrape canary** | metrics: "can my metric alerts fire?" | Automatic for every scraped target. Add one label to own it. |
| **Explicit log canary** | logs: "can my log alerts fire?" | Log one line a minute. |
| **Any-logs canary** | logs, with no code change | Opt in with pod labels. Only for services that log steadily. |

You never write alert rules for canaries. The platform runs one shared rule per signal type.

---

## 1. Scrape canaries (metrics)

Every target Prometheus scrapes already gets a canary, with no work on your part. It is
healthy while the scrape succeeds (`up == 1`). It goes missing when the scrape fails or
the target disappears.

Until you claim it, the canary is **`unowned`**, and its `CanaryMissing` goes to the
platform team. To claim it, give your scrape target a `canary_team` label.

**Kubernetes, ServiceMonitor or PodMonitor:**

```yaml
spec:
  endpoints:
    - port: metrics
      relabelings:
        - action: replace
          targetLabel: canary_team
          replacement: my-team
        # optional: page someone when this canary goes missing
        - action: replace
          targetLabel: canary_severity
          replacement: critical
```

Alternatively, put `canary_team: my-team` as a label on your pods and list it in the
ServiceMonitor's `podTargetLabels`.

**Outside Kubernetes (static scrape configs):** ask the platform team to add the labels
to your target in the Prometheus config.

> Labels on a scrape target are added to **every** series that target produces. That's
> normal for Prometheus. `canary_team` and `canary_severity` have one value each, so
> they are cheap.

### One canary per pod, or one per service?

By default you get **one canary per target**, which usually means per pod. That's fine
for a fixed set of hosts. For pods that come and go, each pod that disappears shows up
as a missing canary until someone retires it.

For one canary per service instead, add `canary_group`:

```yaml
        - action: replace
          targetLabel: canary_group
          replacement: my-service
```

All targets with the same `canary_team` and `canary_group` share one canary. It stays
healthy while **at least one** of them is being scraped. **For Deployments, this is
usually what you want.**

---

## 2. Explicit log canaries

Have your service write this line to its log **once a minute**:

```
CANARY canary_team=my-team canary_service=my-service
```

Optional fields:

```
CANARY canary_team=my-team canary_service=my-service canary_instance=node3 canary_severity=critical
```

Rules:
- The line must **start** with `CANARY ` (capitals, then one space). Anything in front
  of it, such as a timestamp or level from your logging framework, stops it from being
  recognised. The simplest approach is to print it straight to stdout or stderr, not
  through a structured or JSON logger.
- Fields are `key=value` separated by spaces. Values must not contain spaces.
- Once a minute is right. Anything up to every 2–3 minutes works, because the shared rule
  looks back 5 minutes. Don't log it faster than once a minute; it only adds volume.
- The line is stored in Loki like any other log line, so you can search for it.

Examples:

```java
// Java
ScheduledExecutorService canary = Executors.newSingleThreadScheduledExecutor();
canary.scheduleAtFixedRate(() ->
    System.out.println("CANARY canary_team=my-team canary_service=my-service"),
    0, 1, TimeUnit.MINUTES);
```

```python
# Python
import threading, sys
def canary():
    print("CANARY canary_team=my-team canary_service=my-service", file=sys.stdout, flush=True)
    threading.Timer(60, canary).start()
canary()
```

```go
// Go
go func() {
    for range time.Tick(time.Minute) {
        fmt.Println("CANARY canary_team=my-team canary_service=my-service")
    }
}()
```

```sh
# shell / sidecar / cron
while true; do echo "CANARY canary_team=my-team canary_service=my-service"; sleep 60; done
```

**Write the canary from inside your service if you can.** A separate cron job or sidecar
writing the line only proves the log shipping works, not that your service is alive and
logging. That is still useful for services you can't change, such as some vendor
software.

### One canary per pod, or one per service?

- **Leave `canary_instance` out** (recommended). Every replica writes the same line, and
  there is one canary for the service. It stays healthy while **any** replica's logs get
  through.
- **Set `canary_instance`** (for example to the hostname) when each instance matters on
  its own, such as fixed nodes in a cluster. Each instance is then tracked separately, and
  one that goes away shows as missing until it is retired.

---

## 3. Any-logs canaries (no code change)

If your service logs steadily, the platform can turn "this service is logging" into its
canary. Opt in by labelling your pods:

```yaml
metadata:
  labels:
    alertviewer/canary: any-logs
    alertviewer/canary-team: my-team
    alertviewer/canary-service: my-service     # optional, defaults to the app name
    alertviewer/canary-severity: critical      # optional, defaults to warning
```

Alloy keeps about one of your log lines a minute as a canary, however much you log. Your
normal logs are not changed.

**Don't use this mode if your service can be quiet for 5 minutes or more**, such as a
batch job, an idle consumer, or something that only logs errors. Its canary would go
missing every time it went quiet. Use an explicit canary instead.

> **Availability:** check with the platform team that any-logs mode is enabled in your
> cluster before you rely on it.

---

## Labels reference

| Label | Required | Meaning |
|---|---|---|
| `canary_team` | yes (otherwise `unowned`) | Your team. It becomes `team` on `CanaryMissing`, so it routes like your other alerts. Use the same value you put in `team` on your own alert rules. |
| `canary_service` | yes for logs | What the thing is. Scrape canaries default to the scrape `job` name. |
| `canary_instance` | no | Set it for one canary per instance. Leave it out for one per service. |
| `canary_severity` | no | Severity of `CanaryMissing`. Defaults to `warning`. `critical` follows the normal critical/call-in path, so only use it where a broken monitoring path is worth waking someone for. |
| `canary_group` | no, scrape only | Folds several targets into one canary. |

You don't set `canary`, `canary_source`, `canary_mode` or `canary_healthy`. The platform's
rules add them.

---

## When a canary goes missing

alertviewer sends **`CanaryMissing`** to Alertmanager. It routes like any alert your
team writes:

```
alertname       = CanaryMissing
team            = <canary_team>
severity        = <canary_severity, default warning>
canary_source   = loki | prometheus
canary_service  = <service>
canary_instance = <instance, if set>
canary_mode     = explicit | any-logs | scrape
summary         = Canary for my-service has stopped arriving via logs: alerts from it may not be reaching alertmanager
```

There are two kinds:
- **"has stopped arriving"**: the canary isn't reaching Alertmanager at all.
- **"is reporting unhealthy"**: scrape canaries only. Prometheus is running but can't
  scrape your target.

It resolves by itself once the canary is back.

**How long it takes to notice:**
- Log canaries: about **9–10 minutes** after the last line. The rule looks back
  5 minutes, then there's up to 1 minute of evaluation and a 3-minute grace period.
- Scrape canaries: about **4–5 minutes**.

These delays are deliberate. Canaries catch a monitoring path that is broken, not
second-by-second blips.

**What to check, in order:**
1. **Is the service running?**
2. **Logs:** do your recent logs show up in Grafana/Loki? Does the `CANARY` line itself
   show up? Search `{canary="true"} |= "canary_service=my-service"`.
3. **Metrics:** is the target up on the Prometheus targets page? Is the metrics endpoint
   answering?
4. **Neither:** if many teams' canaries went missing at once, the platform team gets a
   **`CanaryPipelineDegraded`** alert. While it fires, non-critical `CanaryMissing` alerts
   are held back. Critical ones still go out.

## The Canaries screen in alertviewer

Under **CANARIES** in the alertviewer menu you can see every canary, grouped by
Alertmanager (site), with:
- its state: `healthy`, `missing` or `retired`;
- its team, service, instance, source and mode;
- its severity;
- when it was last healthy;
- for a missing canary, why it's missing and whether `CanaryMissing` has been sent.

You can filter by state or search by team or service. Canary alerts never appear in the
main alert list. Only `CanaryMissing` does.

A canary appears on this screen the first time it reports. **When you onboard, check
that yours is there and healthy.**

## Retiring a canary

If you remove a service, scale it to zero for good, or replace a host, its canary goes
missing and keeps alerting. Ask an alertviewer admin to **Retire** it on the Canaries
screen:
- **Retire:** stop expecting it. If it ever reports again, it comes back on its own.
- **Delete:** forget it entirely. It also registers again if it reports.

## Maintenance windows

**Silencing the canary itself does nothing.** alertviewer still sees it.

To avoid noise during planned work, silence the **`CanaryMissing`** alert instead. For
example, a silence on `alertname=CanaryMissing` and `canary_service=my-service` for the
length of the window. For a permanent removal, retire the canary.

---

## FAQ

**Do I still need my own alerts?**
Yes. Canaries only prove that your alerts *can* fire. They don't replace them.

**Will a canary ever page me by itself?**
Only if you set `canary_severity=critical`. The canary alert itself always goes nowhere.

**I set everything up but my canary isn't on the screen.**
- Logs: check that the line starts with exactly `CANARY `, has nothing in front of it,
  and includes `canary_team` and `canary_service`.
- Metrics: check that the target appears on Prometheus's targets page.
- Allow 1–2 minutes after the first line or scrape.

**My canary shows as missing after every deployment.**
You're probably tracking per pod. Drop `canary_instance` (logs) or add `canary_group`
(metrics) to get one canary per service.

**Can I see the canary alert in Alertmanager?**
Yes. It's an ordinary alert with `alertname=Canary` and `canary="true"`, routed to the
`canary-null` receiver.
