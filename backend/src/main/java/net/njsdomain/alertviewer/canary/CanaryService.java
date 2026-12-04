package net.njsdomain.alertviewer.canary;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import net.njsdomain.alertviewer.data.AlertManagerConfig;
import net.njsdomain.alertviewer.data.alert.Alert;
import net.njsdomain.alertviewer.ingest.alertmananer.AlertManagerClient;
import net.njsdomain.alertviewer.server.StateBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Canary health: turns the always-firing Canary alerts into a registry of things that
 * should keep reporting, and raises CanaryMissing at alertmanager when one stops.
 *
 * The point is to prove the alert pipeline works end to end -- source, Alloy or the
 * scrape, Loki or Prometheus, the ruler, alertmanager -- for every thing that might one
 * day need to fire a real alert. A canary that stops arriving means that path is broken
 * for that thing.
 *
 * Driven by the ingester: record() once per successful poll of an alertmanager with the
 * canaries that poll found, then evaluate() once at the end of every ingest cycle.
 * Canary alerts never reach the normal alert storage.
 */
@Component
public class CanaryService {

    private static final Logger log = LoggerFactory.getLogger(CanaryService.class);

    public static final String LABEL_CANARY = "canary";
    public static final String LABEL_TEAM = "canary_team";
    public static final String LABEL_SERVICE = "canary_service";
    public static final String LABEL_INSTANCE = "canary_instance";
    public static final String LABEL_SEVERITY = "canary_severity";
    public static final String LABEL_SOURCE = "canary_source";
    public static final String LABEL_MODE = "canary_mode";
    //"false" marks a canary that is reporting but says its thing is not working, such as
    //a scrape canary for a target whose up is 0
    public static final String LABEL_HEALTHY = "canary_healthy";

    public static final String ALERT_MISSING = "CanaryMissing";
    public static final String ALERT_DEGRADED = "CanaryPipelineDegraded";

    public static final String UNOWNED = "unowned";

    @Autowired Environment env;
    @Autowired CanaryRepo repo;
    @Autowired StateBuffer state;
    @Autowired AlertManagerClient client;

    private long graceMillis;
    private long resendMillis;
    private long pollGapMillis;
    private double degradedFraction;
    private int degradedMin;
    private String defaultSeverity;
    private String pipelineTeam;
    private long autoRetireMillis;

    //per alertmanager: the last successful poll, and the start of the current unbroken
    //run of successful polls. Nothing is judged missing until a run is at least a grace
    //period old, so an alertmanager (or alertviewer) coming back from an outage gets
    //time for the rulers to resend before its canaries are called missing
    private final Map<String, Long> lastPoll = new ConcurrentHashMap<>();
    private final Map<String, Long> pollingSince = new ConcurrentHashMap<>();

    //alertmanager + "|" + source -> when CanaryPipelineDegraded was last sent
    private final Map<String, Long> degraded = new ConcurrentHashMap<>();

    private final AtomicLong lastEvaluation = new AtomicLong(0);
    private final Map<CanaryState, AtomicLong> counts = new EnumMap<>(CanaryState.class);

    @PostConstruct
    void init() {
        graceMillis = seconds("canary.grace.seconds", 180);
        resendMillis = seconds("canary.resend.seconds", 120);
        //three missed polls at the default 30s rate
        pollGapMillis = seconds("canary.poll.gap.seconds", 95);
        degradedFraction = Double.parseDouble(env.getProperty("canary.degraded.fraction", "0.5"));
        degradedMin = Integer.parseInt(env.getProperty("canary.degraded.min", "3"));
        defaultSeverity = env.getProperty("canary.default.severity", "warning");
        pipelineTeam = env.getProperty("canary.pipeline.team", "monitoring");
        autoRetireMillis = Long.parseLong(env.getProperty("canary.auto.retire.days", "0")) * 86_400_000L;

        Gauge.builder("alertviewer.canary.last.evaluation.timestamp", () -> lastEvaluation.get() / 1000.0)
                .baseUnit("seconds")
                .description("When alertviewer last evaluated canary health")
                .strongReference(true).register(Metrics.globalRegistry);
        for (CanaryState s : CanaryState.values()) {
            AtomicLong n = new AtomicLong(0);
            counts.put(s, n);
            Gauge.builder("alertviewer.canaries", n, AtomicLong::get)
                    .tag("state", s.name().toLowerCase())
                    .description("Canaries alertviewer is tracking, by state")
                    .strongReference(true).register(Metrics.globalRegistry);
        }
        log.info("Canaries: grace " + graceMillis / 1000 + "s, resend " + resendMillis / 1000
                + "s, degraded at " + degradedFraction + " of at least " + degradedMin);
    }

    private long seconds(String property, long dflt) {
        return Long.parseLong(env.getProperty(property, String.valueOf(dflt))) * 1000L;
    }

    public static boolean isCanary(Alert alert) {
        return alert != null && alert.getLabels() != null && "true".equals(alert.getLabels().get(LABEL_CANARY));
    }

    // ------------------------------------------------------------------ record

    /**
     * Record the canaries one successful poll of an alertmanager found. Called even when
     * there are none, because the poll succeeding is itself what tells evaluate() that the
     * absence of a canary means something.
     */
    public synchronized void record(AlertManagerConfig am, List<Alert> canaries) {
        long now = System.currentTimeMillis();
        Long previous = lastPoll.get(am.getName());
        if (previous == null || now - previous > pollGapMillis) {
            pollingSince.put(am.getName(), now);
            if (previous != null) {
                log.info("Polling of " + am.getName() + " resumed, canaries get a grace period before being judged");
            }
        }
        lastPoll.put(am.getName(), now);

        //one alertmanager can hold several alerts for the same canary (its scrape canary
        //briefly firing as both healthy and unhealthy, say): any healthy one wins
        Map<String, Alert> byId = new LinkedHashMap<>();
        Map<String, Boolean> healthyById = new HashMap<>();
        for (Alert a : canaries) {
            String id = idOf(am.getName(), a.getLabels());
            byId.putIfAbsent(id, a);
            boolean healthy = !"false".equalsIgnoreCase(a.getLabels().get(LABEL_HEALTHY));
            healthyById.merge(id, healthy, Boolean::logicalOr);
            if (healthy) byId.put(id, a);
        }

        List<CanaryEntry> toSave = new ArrayList<>();
        List<CanaryEntry> recovered = new ArrayList<>();
        for (Map.Entry<String, Alert> e : byId.entrySet()) {
            String id = e.getKey();
            Map<String, String> labels = e.getValue().getLabels();
            boolean healthy = healthyById.get(id);

            CanaryEntry c = repo.findById(id).orElse(null);
            if (c == null) {
                c = new CanaryEntry();
                c.setId(id);
                c.setAlertmanager(am.getName());
                c.setFirstSeen(now);
                log.info("New canary registered on " + am.getName() + ": " + describe(labels));
            }
            applyLabels(c, labels);
            c.setLastSeen(now);
            if (healthy) c.setLastHealthy(now);

            if (c.getState() == CanaryState.RETIRED) {
                log.info("Retired canary " + c.displayName() + " on " + am.getName() + " is reporting again, restoring it");
                c.setState(CanaryState.HEALTHY);
                c.setRetiredBy(null);
                c.setRetiredAt(0);
            } else if (c.getState() == CanaryState.MISSING && healthy) {
                recovered.add(c);
            }
            toSave.add(c);
        }

        if (!recovered.isEmpty()) {
            log.info(recovered.size() + " canaries on " + am.getName() + " have recovered");
            resolve(am, recovered);
        }
        repo.saveAll(toSave);
    }

    private void applyLabels(CanaryEntry c, Map<String, String> labels) {
        c.setSource(sourceOf(labels));
        c.setTeam(teamOf(labels));
        c.setService(serviceOf(labels));
        c.setInstance(blankToEmpty(labels.get(LABEL_INSTANCE)));
        String mode = labels.get(LABEL_MODE);
        if (blank(mode)) mode = "loki".equals(c.getSource()) ? "explicit" : "scrape";
        c.setMode(mode);
        String sev = labels.get(LABEL_SEVERITY);
        c.setSeverity(blank(sev) ? defaultSeverity : sev.trim());
        String envLabel = labels.get("environment");
        String alt = Alert.getAlternativeEnvironmentLabel();
        if (blank(envLabel) && alt != null) envLabel = labels.get(alt);
        c.setEnvironment(blank(envLabel) ? null : envLabel);
        c.setLabels(new HashMap<>(labels));
    }

    static String idOf(String alertmanager, Map<String, String> labels) {
        return CanaryEntry.idFor(alertmanager, sourceOf(labels), teamOf(labels), serviceOf(labels),
                blankToEmpty(labels.get(LABEL_INSTANCE)));
    }

    static String sourceOf(Map<String, String> labels) {
        String s = labels.get(LABEL_SOURCE);
        return blank(s) ? "unknown" : s.trim();
    }

    static String teamOf(Map<String, String> labels) {
        String s = labels.get(LABEL_TEAM);
        return blank(s) ? UNOWNED : s.trim();
    }

    //canary_service, else the scrape job, so an untouched target is still named sensibly
    static String serviceOf(Map<String, String> labels) {
        String s = labels.get(LABEL_SERVICE);
        if (blank(s)) s = labels.get("job");
        return blank(s) ? "unknown" : s.trim();
    }

    private static String describe(Map<String, String> labels) {
        return sourceOf(labels) + " " + teamOf(labels) + "/" + serviceOf(labels)
                + (blank(labels.get(LABEL_INSTANCE)) ? "" : "/" + labels.get(LABEL_INSTANCE));
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String blankToEmpty(String s) {
        return blank(s) ? "" : s.trim();
    }

    // ------------------------------------------------------------------ evaluate

    /**
     * Judge every canary of every alertmanager that is currently being polled, send or
     * re-send CanaryMissing for the ones that have gone, and raise CanaryPipelineDegraded
     * where most of one source's canaries have gone at once.
     *
     * An alertmanager that is not being polled successfully is skipped entirely: not
     * being able to see its canaries says nothing about them.
     */
    public synchronized void evaluate() {
        long now = System.currentTimeMillis();
        Map<CanaryState, Long> tally = new EnumMap<>(CanaryState.class);
        for (CanaryState s : CanaryState.values()) tally.put(s, 0L);

        for (AlertManagerConfig am : state.getAlertmanagers()) {
            List<CanaryEntry> entries = repo.findByAlertmanager(am.getName());
            boolean judging = isJudging(am.getName(), now);

            List<CanaryEntry> toSave = new ArrayList<>();
            List<CanaryEntry> toNotify = new ArrayList<>();
            List<CanaryEntry> toResolve = new ArrayList<>();
            Map<String, int[]> perSource = new HashMap<>(); //source -> {total, missing}

            for (CanaryEntry c : entries) {
                if (judging && c.getState() != CanaryState.RETIRED) {
                    judge(c, am.getName(), now, toSave, toNotify, toResolve);
                }
                //a canary that has never been healthy (a target that never came up) says
                //nothing about whether the pipeline has broken, so it doesn't count
                if (c.getState() != CanaryState.RETIRED && c.getLastHealthy() > 0) {
                    int[] n = perSource.computeIfAbsent(c.getSource(), k -> new int[2]);
                    n[0]++;
                    if (c.getState() == CanaryState.MISSING) n[1]++;
                }
                tally.merge(c.getState(), 1L, Long::sum);
            }

            if (!toResolve.isEmpty()) {
                resolve(am, toResolve);
                toSave.addAll(toResolve);
            }
            if (!toNotify.isEmpty() && post(am, missingAlerts(toNotify, now))) {
                for (CanaryEntry c : toNotify) c.setLastNotified(now);
            }
            if (!toSave.isEmpty()) repo.saveAll(toSave);

            if (judging) evaluateDegraded(am, perSource, now);
        }

        tally.forEach((s, n) -> counts.get(s).set(n));
        lastEvaluation.set(now);
    }

    private void judge(CanaryEntry c, String am, long now, List<CanaryEntry> toSave,
                       List<CanaryEntry> toNotify, List<CanaryEntry> toResolve) {
        //measured from the later of its last healthy report and the start of the
        //current polling run, so a fresh run never condemns anything straight away
        long since = Math.max(c.getLastHealthy() > 0 ? c.getLastHealthy() : c.getFirstSeen(),
                pollingSince.getOrDefault(am, now));
        boolean failing = now - since > graceMillis;

        if (!failing) {
            if (c.getState() == CanaryState.MISSING) {
                //record() normally does this; covers a canary whose recovery it missed
                toResolve.add(c);
            }
            return;
        }

        //in the latest successful poll means it is there but saying unhealthy
        boolean inLatestPoll = c.getLastSeen() >= lastPoll.getOrDefault(am, Long.MAX_VALUE);
        String reason = inLatestPoll ? CanaryEntry.REASON_UNHEALTHY : CanaryEntry.REASON_NOT_REPORTED;
        boolean changed = false;
        if (c.getState() != CanaryState.MISSING) {
            log.warn("Canary " + c.getTeam() + "/" + c.displayName() + " (" + c.getSource() + ") on " + am + " is MISSING: " + reason);
            c.setState(CanaryState.MISSING);
            c.setMissingSince(c.getLastHealthy() > 0 ? c.getLastHealthy() : c.getFirstSeen());
            c.setLastNotified(0);
            changed = true;
        }
        if (!reason.equals(c.getReason())) {
            c.setReason(reason);
            changed = true;
        }

        if (autoRetireMillis > 0 && now - c.getMissingSince() > autoRetireMillis) {
            audit("RETIRED", "auto-retire (missing since " + Instant.ofEpochMilli(c.getMissingSince()) + ")", c, c.getState());
            c.setState(CanaryState.RETIRED);
            c.setRetiredBy("auto-retire");
            c.setRetiredAt(now);
            toResolve.add(c);
            toSave.add(c);
            return;
        }

        if (now - c.getLastNotified() >= resendMillis) {
            toNotify.add(c);
            changed = true;
        }
        if (changed) toSave.add(c);
    }

    private boolean isJudging(String am, long now) {
        Long last = lastPoll.get(am);
        return last != null && now - last <= pollGapMillis;
    }

    private void evaluateDegraded(AlertManagerConfig am, Map<String, int[]> perSource, long now) {
        for (Map.Entry<String, int[]> e : perSource.entrySet()) {
            String key = am.getName() + "|" + e.getKey();
            int total = e.getValue()[0];
            int missing = e.getValue()[1];
            boolean isDegraded = total >= degradedMin && missing >= Math.ceil(total * degradedFraction);
            Long sent = degraded.get(key);
            if (isDegraded) {
                if (sent == null) {
                    log.warn("Canary pipeline for " + e.getKey() + " on " + am.getName() + " is degraded: "
                            + missing + " of " + total + " canaries missing");
                }
                if (sent == null || now - sent >= resendMillis) {
                    if (post(am, List.of(degradedAlert(am, e.getKey(), total, missing, now, false)))) {
                        degraded.put(key, now);
                    }
                }
            } else if (sent != null) {
                log.info("Canary pipeline for " + e.getKey() + " on " + am.getName() + " has recovered");
                if (post(am, List.of(degradedAlert(am, e.getKey(), total, missing, now, true)))) {
                    degraded.remove(key);
                }
            }
        }
        //a source whose canaries have all been retired or deleted can't be degraded
        degraded.keySet().removeIf(k -> k.startsWith(am.getName() + "|")
                && !perSource.containsKey(k.substring(am.getName().length() + 1))
                && post(am, List.of(degradedAlert(am, k.substring(am.getName().length() + 1), 0, 0, now, true))));
    }

    // ------------------------------------------------------------------ actions

    public synchronized Optional<CanaryEntry> retire(String id, String user) {
        Optional<CanaryEntry> found = repo.findById(id);
        found.ifPresent(c -> {
            CanaryState before = c.getState();
            boolean wasMissing = before == CanaryState.MISSING;
            c.setState(CanaryState.RETIRED);
            c.setRetiredBy(user);
            c.setRetiredAt(System.currentTimeMillis());
            if (wasMissing) resolveOne(c);
            repo.save(c);
            audit("RETIRED", user, c, before);
        });
        return found;
    }

    /** back into expectation; the next evaluation decides whether it is healthy */
    public synchronized Optional<CanaryEntry> restore(String id, String user) {
        Optional<CanaryEntry> found = repo.findById(id);
        found.ifPresent(c -> {
            CanaryState before = c.getState();
            c.setState(CanaryState.HEALTHY);
            c.setReason(null);
            c.setMissingSince(0);
            c.setLastNotified(0);
            c.setRetiredBy(null);
            c.setRetiredAt(0);
            repo.save(c);
            audit("RESTORED", user, c, before);
        });
        return found;
    }

    public synchronized boolean delete(String id, String user) {
        Optional<CanaryEntry> found = repo.findById(id);
        if (found.isEmpty()) return false;
        CanaryEntry c = found.get();
        if (c.getState() == CanaryState.MISSING) resolveOne(c);
        repo.delete(c);
        audit("DELETED", user, c, c.getState());
        return true;
    }

    /**
     * Who stopped or removed a canary, and what it was. Logged at WARN on purpose: the
     * deployed config runs this package at WARN, and a canary someone switched off is
     * exactly what has to be traceable later, when its service fails unnoticed.
     */
    private void audit(String action, String user, CanaryEntry c, CanaryState before) {
        log.warn("AUDIT canary " + action + " by user=" + user
                + " id=" + c.getId()
                + " alertmanager=" + c.getAlertmanager()
                + " source=" + c.getSource()
                + " team=" + c.getTeam()
                + " service=" + c.getService()
                + " instance=" + (blank(c.getInstance()) ? "-" : c.getInstance())
                + " severity=" + c.getSeverity()
                + " previousState=" + before);
    }

    private void resolveOne(CanaryEntry c) {
        AlertManagerConfig am = state.getAlertmanager(c.getAlertmanager());
        if (am != null) resolve(am, List.of(c));
    }

    // ------------------------------------------------------------------ alerts

    private void resolve(AlertManagerConfig am, List<CanaryEntry> entries) {
        long now = System.currentTimeMillis();
        List<CanaryEntry> notified = new ArrayList<>();
        for (CanaryEntry c : entries) {
            if (c.getLastNotified() > 0) notified.add(c);
            if (c.getState() == CanaryState.MISSING) c.setState(CanaryState.HEALTHY);
            c.setReason(null);
            c.setMissingSince(0);
        }
        //endsAt in the past resolves it. Only for what was actually sent
        if (!notified.isEmpty()) post(am, resolvedAlerts(notified, now));
        for (CanaryEntry c : entries) c.setLastNotified(0);
    }

    private List<Map<String, Object>> missingAlerts(List<CanaryEntry> entries, long now) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (CanaryEntry c : entries) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("labels", missingLabels(c));
            a.put("annotations", missingAnnotations(c));
            a.put("startsAt", iso(c.getMissingSince() > 0 ? c.getMissingSince() : now));
            //outlives a couple of missed re-sends, so a slow cycle never lets it lapse
            a.put("endsAt", iso(now + resendMillis * 3));
            out.add(a);
        }
        return out;
    }

    private List<Map<String, Object>> resolvedAlerts(List<CanaryEntry> entries, long now) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (CanaryEntry c : entries) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("labels", missingLabels(c));
            a.put("annotations", missingAnnotations(c));
            a.put("startsAt", iso(c.getMissingSince() > 0 ? c.getMissingSince() : now - 1000));
            a.put("endsAt", iso(now));
            out.add(a);
        }
        return out;
    }

    /**
     * What CanaryMissing carries. team and severity come from the canary's own
     * canary_team / canary_severity, so it routes like a hand-written alert. It never
     * carries canary="true": it is a real alert, not a canary.
     */
    Map<String, String> missingLabels(CanaryEntry c) {
        Map<String, String> l = new LinkedHashMap<>();
        l.put("alertname", ALERT_MISSING);
        l.put("team", c.getTeam());
        l.put("severity", c.getSeverity() == null ? defaultSeverity : c.getSeverity());
        l.put(LABEL_SOURCE, c.getSource());
        l.put(LABEL_SERVICE, c.getService());
        if (!blank(c.getInstance())) l.put(LABEL_INSTANCE, c.getInstance());
        if (!blank(c.getMode())) l.put(LABEL_MODE, c.getMode());
        if (!blank(c.getEnvironment())) l.put("environment", c.getEnvironment());
        return l;
    }

    private Map<String, String> missingAnnotations(CanaryEntry c) {
        Map<String, String> a = new LinkedHashMap<>();
        String what = c.getService() + (blank(c.getInstance()) ? "" : " (" + c.getInstance() + ")");
        String via = "loki".equals(c.getSource()) ? "logs" : "prometheus".equals(c.getSource()) ? "metrics" : c.getSource();
        if (CanaryEntry.REASON_UNHEALTHY.equals(c.getReason())) {
            a.put("summary", "Canary for " + what + " is reporting unhealthy via " + via
                    + ": its alerts may not be able to fire");
        } else {
            a.put("summary", "Canary for " + what + " has stopped arriving via " + via
                    + ": alerts from it may not be reaching alertmanager");
        }
        a.put("description", "The always-firing " + c.getSource() + " canary for team " + c.getTeam() + ", service "
                + c.getService() + (blank(c.getInstance()) ? "" : ", instance " + c.getInstance())
                + " (" + c.getMode() + " mode) was last healthy at "
                + (c.getMissingSince() > 0 ? iso(c.getMissingSince()) : "never") + ". Check that it is running, that its "
                + via + " are reaching " + c.getSource() + ", and that the " + c.getSource() + " ruler is evaluating. "
                + "Retire it on the alertviewer Canaries screen if it has been removed on purpose.");
        return a;
    }

    private Map<String, Object> degradedAlert(AlertManagerConfig am, String source, int total, int missing, long now, boolean resolved) {
        Map<String, String> l = new LinkedHashMap<>();
        l.put("alertname", ALERT_DEGRADED);
        l.put("team", pipelineTeam);
        //fixed below critical: a whole pipeline going is not a call-in by itself, and the
        //critical canaries it takes down still page on their own
        l.put("severity", "warning");
        l.put(LABEL_SOURCE, source);
        l.put("environment", am.getName());
        Map<String, String> ann = new LinkedHashMap<>();
        ann.put("summary", "Most " + source + " canaries on " + am.getName() + " have stopped arriving ("
                + missing + " of " + total + "): the " + source + " alert pipeline is likely broken");
        ann.put("description", "Non-critical CanaryMissing alerts for " + source + " are inhibited while this fires; "
                + "critical ones still notify.");
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("labels", l);
        a.put("annotations", ann);
        a.put("startsAt", iso(now - 1000));
        a.put("endsAt", iso(resolved ? now : now + resendMillis * 3));
        return a;
    }

    private boolean post(AlertManagerConfig am, List<Map<String, Object>> alerts) {
        try {
            String json = new ObjectMapper().writeValueAsString(alerts);
            return client.postAlerts(am, json);
        } catch (Exception e) {
            log.error("Could not send " + alerts.size() + " canary alerts to " + am.getName(), e);
            return false;
        }
    }

    private static String iso(long millis) {
        return Instant.ofEpochMilli(millis).truncatedTo(ChronoUnit.MILLIS).toString();
    }

    // ------------------------------------------------------------------ view

    public List<CanaryEntry> all() {
        return repo.findAll();
    }

    /** per alertmanager: whether canaries there are currently being judged, and why not */
    public List<Map<String, Object>> alertmanagerStatus() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String name : state.getAlertmanagerNames()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("lastPoll", lastPoll.getOrDefault(name, 0L));
            m.put("pollingSince", pollingSince.getOrDefault(name, 0L));
            m.put("judging", isJudging(name, now));
            List<String> sources = new ArrayList<>();
            degraded.keySet().forEach(k -> { if (k.startsWith(name + "|")) sources.add(k.substring(name.length() + 1)); });
            m.put("degraded", sources);
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> settings() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("graceSeconds", graceMillis / 1000);
        m.put("resendSeconds", resendMillis / 1000);
        m.put("degradedFraction", degradedFraction);
        m.put("degradedMin", degradedMin);
        m.put("defaultSeverity", defaultSeverity);
        m.put("autoRetireDays", autoRetireMillis / 86_400_000L);
        m.put("lastEvaluation", lastEvaluation.get());
        return m;
    }
}
