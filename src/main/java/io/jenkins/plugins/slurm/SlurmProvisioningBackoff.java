package io.jenkins.plugins.slurm;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.HashMap;
import java.util.Map;

/**
 * Pauses provisioning for a template after a launch that left its build queued (issue #74).
 *
 * <p>Without a pause, a waiting build whose template cannot get a node is planned again every
 * few seconds, and each attempt submits a Slurm job. The first failure opens a short window with
 * no new agents for that template. When the window ends, one probe agent is allowed through. A
 * failed probe doubles the window up to {@link #MAX_DELAY_MS}. A submit that Slurm accepts ends
 * the backoff.
 *
 * <p>Failures from the same round do not stack: while a window is open, further failures leave
 * the window alone.
 */
final class SlurmProvisioningBackoff {

    static final long INITIAL_DELAY_MS = 30_000L;
    static final long MAX_DELAY_MS = 300_000L;

    /** A probe that never reported back (its build was aborted before submit) stops blocking after this. */
    static final long PROBE_STALE_MS = MAX_DELAY_MS;

    /** {@link #admit} result: the template is not restricted. */
    static final int UNLIMITED = Integer.MAX_VALUE;

    /** {@link #admit} result: the template is paused. */
    static final int BLOCKED = 0;

    /** {@link #admit} result: only one probe agent may be planned. */
    static final int PROBE_ONLY = 1;

    private static final SlurmProvisioningBackoff INSTANCE = new SlurmProvisioningBackoff();

    private final Map<String, State> states = new HashMap<>();

    static SlurmProvisioningBackoff get() {
        return INSTANCE;
    }

    /** Per-template backoff state. Guarded by the enclosing instance. */
    private static final class State {
        int failures;
        long retryAt;
        boolean probing;
        long probeStartedAt;
    }

    /**
     * How many agents this template may plan at {@code now}.
     *
     * <p>This does not reserve the probe: the caller may still find the template at its cap. Call
     * {@link #probePlanned} once the agent is planned.
     */
    synchronized int admit(@NonNull String templateId, long now) {
        State state = states.get(templateId);
        if (state == null || state.failures == 0) {
            return UNLIMITED;
        }
        if (now < state.retryAt) {
            return BLOCKED;
        }
        boolean probeInFlight = state.probing && now - state.probeStartedAt < PROBE_STALE_MS;
        if (probeInFlight) {
            return BLOCKED;
        }
        return PROBE_ONLY;
    }

    /**
     * Marks the probe admitted by {@link #admit} as in flight. The launch reports its result through
     * {@link #recordSuccess} or {@link #recordFailure}.
     */
    synchronized void probePlanned(@NonNull String templateId, long now) {
        State state = states.get(templateId);
        if (state != null) {
            state.probing = true;
            state.probeStartedAt = now;
        }
    }

    /**
     * Records a launch that left its build queued.
     *
     * @return how long this template waits before the next attempt, in milliseconds
     */
    synchronized long recordFailure(@NonNull String templateId, long now) {
        State state = states.computeIfAbsent(templateId, k -> new State());
        if (state.probing || (state.failures > 0 && now >= state.retryAt)) {
            state.probing = false;
            state.failures++;
        } else if (state.failures == 0) {
            state.failures = 1;
        } else {
            // Same round as a failure that already opened the window.
            return Math.max(0L, state.retryAt - now);
        }
        long delay = delayFor(state.failures);
        state.retryAt = now + delay;
        return delay;
    }

    /** Slurm accepted a job for this template, so the next build may plan agents normally. */
    synchronized void recordSuccess(@NonNull String templateId) {
        states.remove(templateId);
    }

    /** Drops state for a template that no longer exists, such as a finished pipeline template. */
    synchronized void forget(@NonNull String templateId) {
        states.remove(templateId);
    }

    /** Test helper: current window length for a template, or 0 when it is not backing off. */
    synchronized long currentDelayMs(@NonNull String templateId) {
        State state = states.get(templateId);
        return state == null || state.failures == 0 ? 0L : delayFor(state.failures);
    }

    static long delayFor(int failures) {
        int shift = Math.min(Math.max(failures - 1, 0), 30);
        return Math.min(MAX_DELAY_MS, INITIAL_DELAY_MS << shift);
    }
}
