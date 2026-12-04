package net.njsdomain.alertviewer.canary;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import net.njsdomain.alertviewer.server.StateBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Anyone logged in can view canaries; only admins can retire, restore or delete them,
 * and every such attempt is logged with the user.
 */
class CanaryEndpointTest {

    private static final String ADMIN = "admin-token";
    private static final String USER = "user-token";
    private static final String NOBODY = "no-such-token";

    private CanaryEndpoint endpoint;
    private CanaryService service;
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;

    @BeforeEach
    void setUp() {
        StateBuffer state = mock(StateBuffer.class);
        when(state.isValidSession(ADMIN)).thenReturn(true);
        when(state.isValidSession(USER)).thenReturn(true);
        when(state.isAdmin(ADMIN)).thenReturn(true);
        when(state.getUser(ADMIN)).thenReturn("alice");
        when(state.getUser(USER)).thenReturn("bob");
        when(state.getUser(NOBODY)).thenReturn("unknown");

        service = mock(CanaryService.class);
        CanaryEntry c = new CanaryEntry();
        c.setId("c1");
        c.setService("svc");
        when(service.retire(anyString(), anyString())).thenReturn(Optional.of(c));
        when(service.restore(anyString(), anyString())).thenReturn(Optional.of(c));
        when(service.delete(anyString(), anyString())).thenReturn(true);

        endpoint = new CanaryEndpoint();
        endpoint.state = state;
        endpoint.canaries = service;

        logger = (Logger) LoggerFactory.getLogger(CanaryEndpoint.class);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    private List<String> warnings() {
        return logs.list.stream().filter(e -> e.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void anyLoggedInUserCanView() {
        assertEquals(HttpStatus.OK, endpoint.list(USER).getStatusCode());
        assertEquals(HttpStatus.OK, endpoint.list(ADMIN).getStatusCode());
    }

    @Test
    void notLoggedInCannotView() {
        assertEquals(HttpStatus.UNAUTHORIZED, endpoint.list(NOBODY).getStatusCode());
    }

    @Test
    void nonAdminCannotRetireRestoreOrDeleteAndIsLogged() {
        assertEquals(HttpStatus.FORBIDDEN, endpoint.retire(USER, "c1").getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, endpoint.restore(USER, "c1").getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, endpoint.delete(USER, "c1").getStatusCode());
        verify(service, never()).retire(anyString(), anyString());
        verify(service, never()).restore(anyString(), anyString());
        verify(service, never()).delete(anyString(), anyString());

        List<String> w = warnings();
        assertEquals(3, w.size());
        assertTrue(w.stream().allMatch(m -> m.contains("REFUSED") && m.contains("user=bob") && m.contains("id=c1")), w.toString());
    }

    @Test
    void anonymousCannotDeleteAndIsLogged() {
        assertEquals(HttpStatus.UNAUTHORIZED, endpoint.delete(NOBODY, "c1").getStatusCode());
        verify(service, never()).delete(anyString(), anyString());
        assertTrue(warnings().get(0).contains("DELETE REFUSED") && warnings().get(0).contains("not logged in"));
    }

    @Test
    void adminActionsGoThroughWithTheirName() {
        assertEquals(HttpStatus.OK, endpoint.retire(ADMIN, "c1").getStatusCode());
        assertEquals(HttpStatus.OK, endpoint.restore(ADMIN, "c1").getStatusCode());
        assertEquals(HttpStatus.OK, endpoint.delete(ADMIN, "c1").getStatusCode());
        verify(service).retire("c1", "alice");
        verify(service).restore("c1", "alice");
        verify(service).delete("c1", "alice");
    }

    @Test
    void adminActionOnUnknownCanaryIsLogged() {
        when(service.delete("nope", "alice")).thenReturn(false);
        assertEquals(HttpStatus.NOT_FOUND, endpoint.delete(ADMIN, "nope").getStatusCode());
        assertTrue(warnings().get(0).contains("user=alice") && warnings().get(0).contains("id=nope"));
    }
}
