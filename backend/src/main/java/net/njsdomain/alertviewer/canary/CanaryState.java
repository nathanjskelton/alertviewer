package net.njsdomain.alertviewer.canary;

/**
 * Where a canary stands.
 *
 * HEALTHY: reported (and reported healthy) within the grace period.
 * MISSING: not reported, or reported unhealthy, for longer than the grace period. A
 *          CanaryMissing alert is being sent to the canary's alertmanager.
 * RETIRED: taken out of expectation by hand (or by auto-retire). Nothing is sent for it.
 *          If it ever reports again it comes back as HEALTHY by itself.
 */
public enum CanaryState {
    HEALTHY,
    MISSING,
    RETIRED
}
