package net.njsdomain.alertviewer.canary;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/**
 * One canary alertviewer expects to keep hearing from.
 *
 * A canary is registered the first time its always-firing Canary alert is seen and
 * is tracked per alertmanager: each alertmanager is a separate site, so the same
 * service reporting to two of them is two canaries, and a CanaryMissing alert goes
 * back to the alertmanager the canary came from.
 *
 * Identity is (alertmanager, source, team, service, instance). Severity, mode and the
 * rest are attributes: changing them updates the canary rather than creating a new one.
 *
 * Times are epoch milliseconds, 0 meaning "never".
 */
@Document(collection = "Canary")
public class CanaryEntry {

    /** why a MISSING canary is missing */
    public static final String REASON_NOT_REPORTED = "not reported";
    public static final String REASON_UNHEALTHY = "reported unhealthy";

    @Id
    private String id;

    @Indexed
    private String alertmanager;

    //loki or prometheus
    private String source;

    private String team;

    private String service;

    //empty when the canary covers the whole service rather than one instance of it
    private String instance;

    //explicit, any-logs or scrape
    private String mode;

    //severity of the CanaryMissing this canary raises
    private String severity;

    //the canary's environment label, if it carried one, copied onto CanaryMissing
    private String environment;

    //every label on the last Canary alert seen, for the details view
    private Map<String, String> labels = new HashMap<>();

    private CanaryState state = CanaryState.HEALTHY;

    //why it is MISSING; null otherwise
    private String reason;

    private long firstSeen;

    //last time the canary was reported at all
    private long lastSeen;

    //last time it was reported healthy. For log canaries that is every report; a
    //scrape canary also reports while its target is down, marked unhealthy
    private long lastHealthy;

    //when it was last healthy before going MISSING
    private long missingSince;

    //when CanaryMissing was last sent to alertmanager, 0 if it has not been
    private long lastNotified;

    private String retiredBy;

    private long retiredAt;

    public static String idFor(String alertmanager, String source, String team, String service, String instance) {
        String key = String.join("\u0000", nz(alertmanager), nz(source), nz(team), nz(service), nz(instance));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(key.getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        } catch (Exception e) {
            //SHA-256 is always there; fall back to the readable key rather than fail
            return key.replace('\u0000', '|');
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** the label set CanaryMissing carries, which is also how alertmanager tells them apart */
    public String displayName() {
        return service + ((instance == null || instance.isEmpty()) ? "" : "/" + instance);
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getAlertmanager() { return alertmanager; }
    public void setAlertmanager(String alertmanager) { this.alertmanager = alertmanager; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public String getTeam() { return team; }
    public void setTeam(String team) { this.team = team; }

    public String getService() { return service; }
    public void setService(String service) { this.service = service; }

    public String getInstance() { return instance; }
    public void setInstance(String instance) { this.instance = instance; }

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }

    public String getSeverity() { return severity; }
    public void setSeverity(String severity) { this.severity = severity; }

    public String getEnvironment() { return environment; }
    public void setEnvironment(String environment) { this.environment = environment; }

    public Map<String, String> getLabels() { return labels; }
    public void setLabels(Map<String, String> labels) { this.labels = labels; }

    public CanaryState getState() { return state; }
    public void setState(CanaryState state) { this.state = state; }

    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }

    public long getFirstSeen() { return firstSeen; }
    public void setFirstSeen(long firstSeen) { this.firstSeen = firstSeen; }

    public long getLastSeen() { return lastSeen; }
    public void setLastSeen(long lastSeen) { this.lastSeen = lastSeen; }

    public long getLastHealthy() { return lastHealthy; }
    public void setLastHealthy(long lastHealthy) { this.lastHealthy = lastHealthy; }

    public long getMissingSince() { return missingSince; }
    public void setMissingSince(long missingSince) { this.missingSince = missingSince; }

    public long getLastNotified() { return lastNotified; }
    public void setLastNotified(long lastNotified) { this.lastNotified = lastNotified; }

    public String getRetiredBy() { return retiredBy; }
    public void setRetiredBy(String retiredBy) { this.retiredBy = retiredBy; }

    public long getRetiredAt() { return retiredAt; }
    public void setRetiredAt(long retiredAt) { this.retiredAt = retiredAt; }
}
