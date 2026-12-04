package net.njsdomain.alertviewer.canary;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.njsdomain.alertviewer.data.AlertManagerConfig;
import net.njsdomain.alertviewer.data.alert.Alert;
import net.njsdomain.alertviewer.ingest.alertmananer.AlertManagerClient;
import net.njsdomain.alertviewer.server.StateBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class CanaryServiceTest {

    private final Map<String, CanaryEntry> store = new HashMap<>();
    private final List<Map<String, Object>> posted = new ArrayList<>();
    private final Map<String, String> props = new HashMap<>();
    private final AlertManagerConfig am1 = new AlertManagerConfig(1, "am1", "http://am1", "v2");
    private final AlertManagerConfig am2 = new AlertManagerConfig(2, "am2", "http://am2", "v1");
    private CanaryService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        CanaryRepo repo = mock(CanaryRepo.class);
        when(repo.findById(anyString())).thenAnswer(i -> Optional.ofNullable(store.get(i.getArgument(0, String.class))));
        when(repo.findByAlertmanager(anyString())).thenAnswer(i -> store.values().stream()
                .filter(c -> c.getAlertmanager().equals(i.getArgument(0))).collect(Collectors.toList()));
        when(repo.findAll()).thenAnswer(i -> new ArrayList<>(store.values()));
        when(repo.saveAll(any())).thenAnswer(i -> {
            for (CanaryEntry c : (Iterable<CanaryEntry>) i.getArgument(0)) store.put(c.getId(), c);
            return null;
        });
        when(repo.save(any())).thenAnswer(i -> { CanaryEntry c = i.getArgument(0); store.put(c.getId(), c); return c; });
        doAnswer(i -> store.remove(i.getArgument(0, CanaryEntry.class).getId())).when(repo).delete(any());

        AlertManagerClient client = mock(AlertManagerClient.class);
        when(client.postAlerts(any(), anyString())).thenAnswer(i -> {
            List<Map<String, Object>> alerts = new ObjectMapper().readValue(i.getArgument(1, String.class),
                    new TypeReference<List<Map<String, Object>>>() {});
            for (Map<String, Object> a : alerts) a.put("_am", i.getArgument(0, AlertManagerConfig.class).getName());
            posted.addAll(alerts);
            return true;
        });

        StateBuffer state = mock(StateBuffer.class);
        Collection<AlertManagerConfig> ams = List.of(am1, am2);
        when(state.getAlertmanagers()).thenReturn(ams);
        when(state.getAlertmanagerNames()).thenReturn(List.of("am1", "am2"));
        when(state.getAlertmanager("am1")).thenReturn(am1);
        when(state.getAlertmanager("am2")).thenReturn(am2);

        Environment env = mock(Environment.class);
        when(env.getProperty(anyString(), anyString())).thenAnswer(i -> props.getOrDefault(i.getArgument(0), i.getArgument(1)));

        props.put("canary.grace.seconds", "0");
        props.put("canary.resend.seconds", "0");

        service = new CanaryService();
        service.env = env;
        service.repo = repo;
        service.client = client;
        service.state = state;
    }

    private void start() {
        service.init();
    }

    private static Alert canary(String... kv) {
        Map<String, String> labels = new HashMap<>();
        labels.put("alertname", "Canary");
        labels.put("canary", "true");
        for (int i = 0; i < kv.length; i += 2) labels.put(kv[i], kv[i + 1]);
        Alert a = new Alert();
        a.setLabels(labels);
        return a;
    }

    private static Alert logCanary(String service) {
        return canary("canary_source", "loki", "canary_team", "team1", "canary_service", service,
                "canary_severity", "critical");
    }

    private static void tick() throws InterruptedException {
        Thread.sleep(5);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, String>> postedLabels(String alertname) {
        return posted.stream().map(a -> (Map<String, String>) a.get("labels"))
                .filter(l -> alertname.equals(l.get("alertname"))).collect(Collectors.toList());
    }

    private CanaryEntry only() {
        assertEquals(1, store.size());
        return store.values().iterator().next();
    }

    @Test
    void recognisesCanaries() {
        assertTrue(CanaryService.isCanary(canary()));
        Alert notCanary = canary();
        notCanary.getLabels().put("canary", "false");
        assertFalse(CanaryService.isCanary(notCanary));
        assertFalse(CanaryService.isCanary(new Alert()));
    }

    @Test
    void registersAndStaysHealthyWithinGrace() {
        props.put("canary.grace.seconds", "600");
        start();
        service.record(am1, List.of(logCanary("svc")));
        service.evaluate();
        CanaryEntry c = only();
        assertEquals(CanaryState.HEALTHY, c.getState());
        assertEquals("team1", c.getTeam());
        assertEquals("svc", c.getService());
        assertEquals("explicit", c.getMode());
        assertEquals("critical", c.getSeverity());
        assertTrue(posted.isEmpty());
    }

    @Test
    void missingCanaryRaisesCanaryMissingOnItsOwnAlertmanager() throws Exception {
        start();
        service.record(am2, List.of(logCanary("svc")));
        tick();
        service.record(am2, List.of());
        service.evaluate();

        CanaryEntry c = only();
        assertEquals(CanaryState.MISSING, c.getState());
        assertEquals(CanaryEntry.REASON_NOT_REPORTED, c.getReason());
        List<Map<String, String>> missing = postedLabels("CanaryMissing");
        assertEquals(1, missing.size());
        Map<String, String> l = missing.get(0);
        assertEquals("team1", l.get("team"));
        assertEquals("critical", l.get("severity"));
        assertEquals("svc", l.get("canary_service"));
        assertNull(l.get("canary"), "CanaryMissing must not itself look like a canary");
        assertEquals("am2", posted.get(0).get("_am"));
    }

    @Test
    void recoveryResolvesCanaryMissing() throws Exception {
        start();
        service.record(am1, List.of(logCanary("svc")));
        tick();
        service.record(am1, List.of());
        service.evaluate();
        posted.clear();

        service.record(am1, List.of(logCanary("svc")));
        assertEquals(CanaryState.HEALTHY, only().getState());
        assertEquals(1, posted.size());
        Instant endsAt = Instant.parse((String) posted.get(0).get("endsAt"));
        assertFalse(endsAt.isAfter(Instant.now()), "resolution must end the alert");
    }

    @Test
    void unhealthyScrapeCanaryIsMissing() throws Exception {
        start();
        Alert down = canary("canary_source", "prometheus", "job", "node", "instance", "h:1",
                "canary_instance", "h:1", "canary_healthy", "false");
        service.record(am1, List.of(down));
        tick();
        service.record(am1, List.of(down));
        service.evaluate();
        CanaryEntry c = only();
        assertEquals(CanaryState.MISSING, c.getState());
        assertEquals(CanaryEntry.REASON_UNHEALTHY, c.getReason());
        assertEquals("node", c.getService(), "service falls back to the scrape job");
        assertEquals("unowned", c.getTeam());
        assertEquals("warning", postedLabels("CanaryMissing").get(0).get("severity"));
    }

    @Test
    void alertmanagerNotBeingPolledIsNotJudged() throws Exception {
        start();
        service.record(am1, List.of(logCanary("svc")));
        tick();
        //am1 not polled again; with the default 95s poll gap it still counts as polled,
        //so shrink the gap to prove an unpolled alertmanager is left alone
        props.put("canary.poll.gap.seconds", "0");
        service.init();
        tick();
        service.evaluate();
        assertEquals(CanaryState.HEALTHY, only().getState());
        assertTrue(posted.isEmpty());
    }

    @Test
    void massDisappearanceRaisesNonCriticalPipelineAlert() throws Exception {
        start();
        service.record(am1, List.of(logCanary("a"), logCanary("b"), logCanary("c")));
        tick();
        service.record(am1, List.of());
        service.evaluate();
        assertEquals(3, postedLabels("CanaryMissing").size(), "individual alerts still go; alertmanager inhibits");
        List<Map<String, String>> degraded = postedLabels("CanaryPipelineDegraded");
        assertEquals(1, degraded.size());
        assertEquals("warning", degraded.get(0).get("severity"));
        assertEquals("loki", degraded.get(0).get("canary_source"));
    }

    @Test
    void neverHealthyCanariesDoNotMakeThePipelineDegraded() throws Exception {
        start();
        Alert down1 = canary("canary_source", "prometheus", "job", "a", "canary_healthy", "false");
        Alert down2 = canary("canary_source", "prometheus", "job", "b", "canary_healthy", "false");
        Alert up = canary("canary_source", "prometheus", "job", "c");
        service.record(am1, List.of(down1, down2, up));
        tick();
        service.record(am1, List.of(down1, down2, up));
        service.evaluate();
        //with a zero grace "c" may be judged too; the never-healthy two certainly are
        assertTrue(postedLabels("CanaryMissing").size() >= 2);
        assertTrue(postedLabels("CanaryPipelineDegraded").isEmpty(),
                "two never-healthy canaries out of three are not a pipeline outage");
    }

    @Test
    void retiredCanaryIsNotReportedAndComesBackWhenSeen() throws Exception {
        start();
        service.record(am1, List.of(logCanary("svc")));
        service.retire(only().getId(), "tester");
        tick();
        service.record(am1, List.of());
        service.evaluate();
        assertEquals(CanaryState.RETIRED, only().getState());
        assertTrue(postedLabels("CanaryMissing").isEmpty());

        service.record(am1, List.of(logCanary("svc")));
        assertEquals(CanaryState.HEALTHY, only().getState());
    }

    @Test
    void retireRestoreAndDeleteAreAuditedAtWarnWithTheUser() {
        start();
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(CanaryService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs = new ch.qos.logback.core.read.ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            service.record(am1, List.of(logCanary("svc")));
            String id = only().getId();
            service.retire(id, "alice");
            service.restore(id, "bob");
            service.delete(id, "carol");
            List<String> audit = logs.list.stream()
                    .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.startsWith("AUDIT")).collect(Collectors.toList());
            assertEquals(3, audit.size(), audit.toString());
            assertTrue(audit.get(0).contains("RETIRED by user=alice") && audit.get(0).contains("service=svc")
                    && audit.get(0).contains("team=team1") && audit.get(0).contains("alertmanager=am1"), audit.get(0));
            assertTrue(audit.get(1).contains("RESTORED by user=bob"), audit.get(1));
            assertTrue(audit.get(2).contains("DELETED by user=carol"), audit.get(2));
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void sameServiceOnTwoAlertmanagersIsTwoCanaries() {
        start();
        service.record(am1, List.of(logCanary("svc")));
        service.record(am2, List.of(logCanary("svc")));
        assertEquals(2, store.size());
    }
}
