package net.njsdomain.alertviewer.canary;

import net.njsdomain.alertviewer.server.ServiceResponse;
import net.njsdomain.alertviewer.server.StateBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The Canaries screen: every canary and its health, plus retiring, restoring and
 * forgetting them. Reading is for any logged-in session; retiring, restoring and
 * deleting are for admins only, and every one of them -- done or refused -- is written
 * to the log with the user (see CanaryService.audit and refused() below).
 */
@RestController
public class CanaryEndpoint {
    private static final Logger log = LoggerFactory.getLogger(CanaryEndpoint.class);

    @Autowired StateBuffer state;
    @Autowired CanaryService canaries;

    @GetMapping(value = "/canaries", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ServiceResponse<Map<String, Object>>> list(@RequestHeader("CORTANA-TOKEN") String token) {
        if (!state.isValidSession(token)) {
            log.info("Unauthorized endpoint access: canaries");
            return new ResponseEntity<>(new ServiceResponse<>("Unauthorized, please login"), HttpStatus.UNAUTHORIZED);
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("now", System.currentTimeMillis());
            payload.put("settings", canaries.settings());
            payload.put("alertmanagers", canaries.alertmanagerStatus());
            payload.put("canaries", canaries.all());
            return new ResponseEntity<>(new ServiceResponse<>("Canaries", payload), HttpStatus.OK);
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            return new ResponseEntity<>(new ServiceResponse<>(e.getMessage()), HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @PutMapping("/canary/retire")
    public ResponseEntity<ServiceResponse<Void>> retire(@RequestHeader("CORTANA-TOKEN") String token,
                                                        @RequestParam("id") String id) {
        if (!state.isAdmin(token)) {
            return refused(token, "retire", id);
        }
        return canaries.retire(id, state.getUser(token))
                .map(c -> new ResponseEntity<>(new ServiceResponse<Void>("Canary " + c.displayName() + " retired"), HttpStatus.OK))
                .orElseGet(() -> notFound(token, "retire", id));
    }

    @PutMapping("/canary/restore")
    public ResponseEntity<ServiceResponse<Void>> restore(@RequestHeader("CORTANA-TOKEN") String token,
                                                         @RequestParam("id") String id) {
        if (!state.isAdmin(token)) {
            return refused(token, "restore", id);
        }
        return canaries.restore(id, state.getUser(token))
                .map(c -> new ResponseEntity<>(new ServiceResponse<Void>("Canary " + c.displayName() + " restored"), HttpStatus.OK))
                .orElseGet(() -> notFound(token, "restore", id));
    }

    @DeleteMapping("/canary")
    public ResponseEntity<ServiceResponse<Void>> delete(@RequestHeader("CORTANA-TOKEN") String token,
                                                        @RequestParam("id") String id) {
        if (!state.isAdmin(token)) {
            return refused(token, "delete", id);
        }
        return canaries.delete(id, state.getUser(token))
                ? new ResponseEntity<>(new ServiceResponse<>("Canary deleted"), HttpStatus.OK)
                : notFound(token, "delete", id);
    }

    /**
     * Anyone logged in may look; only admins may stop or remove a canary. A refusal is
     * logged at WARN with whoever it was, since someone trying to switch monitoring off
     * is worth knowing about whether or not it worked.
     */
    private <T> ResponseEntity<ServiceResponse<T>> refused(String token, String action, String id) {
        boolean loggedIn = state.isValidSession(token);
        log.warn("AUDIT canary " + action.toUpperCase() + " REFUSED for user="
                + (loggedIn ? state.getUser(token) : "<no session>")
                + " id=" + id + ": " + (loggedIn ? "not an admin" : "not logged in"));
        return loggedIn
                ? new ResponseEntity<>(new ServiceResponse<>("Only admins can " + action + " canaries"), HttpStatus.FORBIDDEN)
                : new ResponseEntity<>(new ServiceResponse<>("Unauthorized, please login"), HttpStatus.UNAUTHORIZED);
    }

    private <T> ResponseEntity<ServiceResponse<T>> notFound(String token, String action, String id) {
        log.warn("AUDIT canary " + action.toUpperCase() + " by user=" + state.getUser(token)
                + " id=" + id + ": no such canary, nothing changed");
        return new ResponseEntity<>(new ServiceResponse<>("No such canary"), HttpStatus.NOT_FOUND);
    }
}
