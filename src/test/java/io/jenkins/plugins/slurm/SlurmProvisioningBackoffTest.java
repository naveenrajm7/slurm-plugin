package io.jenkins.plugins.slurm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class SlurmProvisioningBackoffTest {

    private static final long T0 = 1_000_000L;

    private static SlurmProvisioningBackoff fresh() {
        return new SlurmProvisioningBackoff();
    }

    private static String template() {
        return UUID.randomUUID().toString();
    }

    @Test
    void untouchedTemplate_isNotRestricted() {
        assertEquals(SlurmProvisioningBackoff.UNLIMITED, fresh().admit(template(), T0));
    }

    @Test
    void firstFailure_blocksUntilTheWindowEnds() {
        SlurmProvisioningBackoff backoff = fresh();
        String id = template();

        long delay = backoff.recordFailure(id, T0);

        assertEquals(SlurmProvisioningBackoff.INITIAL_DELAY_MS, delay);
        assertEquals(SlurmProvisioningBackoff.BLOCKED, backoff.admit(id, T0 + delay - 1));
    }

    @Test
    void afterTheWindow_onlyOneProbeIsAdmittedAtATime() {
        SlurmProvisioningBackoff backoff = fresh();
        String id = template();
        backoff.recordFailure(id, T0);
        long afterWindow = T0 + SlurmProvisioningBackoff.INITIAL_DELAY_MS;

        assertEquals(SlurmProvisioningBackoff.PROBE_ONLY, backoff.admit(id, afterWindow));
        // Nothing was planned (for example the template is at its cap), so the probe is still available.
        assertEquals(SlurmProvisioningBackoff.PROBE_ONLY, backoff.admit(id, afterWindow));
        backoff.probePlanned(id, afterWindow);
        assertEquals(SlurmProvisioningBackoff.BLOCKED, backoff.admit(id, afterWindow + 1));
    }

    @Test
    void failedProbe_doublesTheWindow() {
        SlurmProvisioningBackoff backoff = fresh();
        String id = template();
        backoff.recordFailure(id, T0);
        long probeAt = T0 + SlurmProvisioningBackoff.INITIAL_DELAY_MS;
        backoff.probePlanned(id, probeAt);

        long delay = backoff.recordFailure(id, probeAt);

        assertEquals(2 * SlurmProvisioningBackoff.INITIAL_DELAY_MS, delay);
        assertEquals(SlurmProvisioningBackoff.BLOCKED, backoff.admit(id, probeAt + delay - 1));
        assertEquals(SlurmProvisioningBackoff.PROBE_ONLY, backoff.admit(id, probeAt + delay));
    }

    @Test
    void window_capsAtFiveMinutes() {
        assertEquals(30_000L, SlurmProvisioningBackoff.delayFor(1));
        assertEquals(60_000L, SlurmProvisioningBackoff.delayFor(2));
        assertEquals(240_000L, SlurmProvisioningBackoff.delayFor(4));
        assertEquals(SlurmProvisioningBackoff.MAX_DELAY_MS, SlurmProvisioningBackoff.delayFor(5));
        assertEquals(SlurmProvisioningBackoff.MAX_DELAY_MS, SlurmProvisioningBackoff.delayFor(50));
    }

    @Test
    void concurrentFailuresInOneRound_doNotStackTheWindow() {
        SlurmProvisioningBackoff backoff = fresh();
        String id = template();

        long first = backoff.recordFailure(id, T0);
        long second = backoff.recordFailure(id, T0 + 5_000L);

        assertEquals(SlurmProvisioningBackoff.INITIAL_DELAY_MS, first);
        assertEquals(SlurmProvisioningBackoff.INITIAL_DELAY_MS - 5_000L, second);
        assertEquals(SlurmProvisioningBackoff.INITIAL_DELAY_MS, backoff.currentDelayMs(id));
    }

    @Test
    void acceptedSubmit_clearsTheBackoff() {
        SlurmProvisioningBackoff backoff = fresh();
        String id = template();
        backoff.recordFailure(id, T0);

        backoff.recordSuccess(id);

        assertEquals(SlurmProvisioningBackoff.UNLIMITED, backoff.admit(id, T0 + 1));
        assertEquals(0L, backoff.currentDelayMs(id));
    }

    @Test
    void probeThatNeverReported_stopsBlockingAfterStale() {
        SlurmProvisioningBackoff backoff = fresh();
        String id = template();
        backoff.recordFailure(id, T0);
        long probeAt = T0 + SlurmProvisioningBackoff.INITIAL_DELAY_MS;
        backoff.probePlanned(id, probeAt);

        // The build was aborted before submit, so no result ever arrives.
        long later = probeAt + SlurmProvisioningBackoff.PROBE_STALE_MS;
        assertEquals(SlurmProvisioningBackoff.PROBE_ONLY, backoff.admit(id, later));
    }

    @Test
    void forget_dropsTheState() {
        SlurmProvisioningBackoff backoff = fresh();
        String id = template();
        backoff.recordFailure(id, T0);

        backoff.forget(id);

        assertEquals(SlurmProvisioningBackoff.UNLIMITED, backoff.admit(id, T0 + 1));
    }
}
