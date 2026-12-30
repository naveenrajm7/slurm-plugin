package io.jenkins.plugins.slurm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.slurm.client.ApiException;
import io.jenkins.plugins.slurm.client.SlurmClient;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class SlurmLauncherTest {

    private static final String NO_NODE_BODY =
            "{\"errors\":[{\"error_number\":2014,\"error\":\"Requested node configuration is not available\"}]}";

    private static final String INVALID_ACCOUNT_BODY =
            "{\"errors\":[{\"error_number\":2045,\"error\":\"Invalid account or account/partition combination specified\"}]}";

    @Test
    void setProblem_storesThrowable() {
        SlurmLauncher launcher = new SlurmLauncher();
        IOException failure = new IOException("previous failure");
        launcher.setProblem(failure);
        assertSame(failure, launcher.getProblem());
    }

    @Test
    void isLaunchSupported_trueForNewLauncher() {
        assertTrue(new SlurmLauncher().isLaunchSupported());
    }

    @Test
    void setProblem_disablesAnotherLaunch() {
        SlurmLauncher launcher = new SlurmLauncher();
        launcher.setProblem(new IOException("submit failed"));
        assertTrue(launcher.isLaunchFailed());
        assertFalse(launcher.isLaunchSupported());
    }

    @Test
    void getProblem_defaultsToNull() {
        SlurmLauncher launcher = new SlurmLauncher();
        assertEquals(null, launcher.getProblem());
    }

    @Test
    void invalidStatusLine_isTransientEvenWhenTextContains400() {
        IOException statusLine = new IOException("Invalid status line: \"HTTP/0.9 400 BAD REQUEST\"");
        assertEquals(SlurmSubmitFailure.Kind.TRANSIENT, SlurmSubmitFailure.classify(statusLine));
        assertTrue(SlurmLauncher.isTransientSubmitFailure(statusLine));
        assertTrue(SlurmLauncher.isTransientSubmitFailure(new ApiException(statusLine)));
        assertEquals(
                SlurmSubmitFailure.Kind.TRANSIENT,
                SlurmSubmitFailure.classify(new ApiException(400, statusLine.getMessage())));
    }

    @Test
    void http5xxConnectionResetAnd405_areTransient() {
        assertTrue(SlurmLauncher.isTransientSubmitFailure(new ApiException(503, "slurmrestd unavailable")));
        assertTrue(SlurmLauncher.isTransientSubmitFailure(new ApiException(0, "no status")));
        assertTrue(SlurmLauncher.isTransientSubmitFailure(new IOException("Connection reset")));
        assertTrue(SlurmLauncher.isTransientSubmitFailure(new ApiException(405, "Invalid HTTP method")));
    }

    @Test
    void noNodeError2014_isNoNodeEvenWhenHttpSaysUnprocessable() {
        ApiException noNode =
                new ApiException(422, "Requested node configuration is not available", null, NO_NODE_BODY);
        assertEquals(SlurmSubmitFailure.Kind.NO_NODE, SlurmSubmitFailure.classify(noNode));
        assertFalse(SlurmLauncher.isTransientSubmitFailure(noNode));
    }

    @Test
    void invalidAccountError2045_isInvalidJobEvenWhenHttpSaysServerError() {
        ApiException invalid = new ApiException(500, "Invalid account", null, INVALID_ACCOUNT_BODY);
        assertEquals(SlurmSubmitFailure.Kind.INVALID_JOB, SlurmSubmitFailure.classify(invalid));
        assertFalse(SlurmLauncher.isTransientSubmitFailure(invalid));
    }

    @Test
    void realHttp400_isInvalidJob() {
        ApiException rejected = new ApiException(400, "Invalid partition name");
        assertEquals(SlurmSubmitFailure.Kind.INVALID_JOB, SlurmSubmitFailure.classify(rejected));
        assertFalse(SlurmLauncher.isTransientSubmitFailure(rejected));
    }

    @Test
    void authQuotaAndUnknownFailures_areOther() {
        assertEquals(SlurmSubmitFailure.Kind.OTHER, SlurmSubmitFailure.classify(new ApiException(401, "bad token")));
        assertEquals(
                SlurmSubmitFailure.Kind.OTHER, SlurmSubmitFailure.classify(new ApiException(403, "exceeded quota")));
        assertEquals(
                SlurmSubmitFailure.Kind.OTHER,
                SlurmSubmitFailure.classify(new IllegalStateException("Failed to create Slurm client")));
    }

    @Test
    void slurmErrorNumber_winsOverHttpStatus() {
        for (int number : new int[] {2007, 2015, 2016, 2050, 2070, 2101}) {
            assertEquals(SlurmSubmitFailure.Kind.NO_NODE, SlurmSubmitFailure.classify(slurmError(422, number)));
        }
        for (int number : new int[] {2000, 2029, 2045, 2066, 2072}) {
            assertEquals(SlurmSubmitFailure.Kind.INVALID_JOB, SlurmSubmitFailure.classify(slurmError(500, number)));
        }
    }

    private static ApiException slurmError(int http, int number) {
        return new ApiException(http, "rejected", null, "{\"errors\":[{\"error_number\":" + number + "}]}");
    }

    @Test
    void describe_addsSlurmErrorNumber() {
        ApiException noNode =
                new ApiException(422, "Requested node configuration is not available", null, NO_NODE_BODY);
        assertTrue(SlurmSubmitFailure.describe(noNode).contains("(Slurm error 2014)"));
    }

    @Test
    void queuedBuildMessage_saysWhyAndWhenItIsTriedAgain() {
        String noNode = SlurmLauncher.queuedBuildMessage(SlurmSubmitFailure.Kind.NO_NODE, "gfx950", 30_000L);
        assertTrue(noNode.contains("No node was allocated"), noNode);
        assertTrue(noNode.contains("still queued"), noNode);
        assertTrue(noNode.contains("'gfx950' will be tried again in 30s"), noNode);

        String invalid = SlurmLauncher.queuedBuildMessage(SlurmSubmitFailure.Kind.INVALID_JOB, "gfx950", 60_000L);
        assertTrue(invalid.contains("corrected in the cloud configuration"), invalid);
        assertTrue(invalid.contains("in 60s"), invalid);
    }

    @Test
    void jobStateFailsClaimedBuild_onlyWhenTheNodeWasAllocatedAndBroke() {
        // FAILED before RUNNING never gave this build a node
        assertFalse(SlurmLauncher.jobStateFailsClaimedBuild("FAILED", false));
        assertTrue(SlurmLauncher.jobStateFailsClaimedBuild("FAILED", true));
        // Slurm can end a pending job with DEADLINE
        assertFalse(SlurmLauncher.jobStateFailsClaimedBuild("DEADLINE", false));
        assertTrue(SlurmLauncher.jobStateFailsClaimedBuild("DEADLINE", true));
        // The node itself broke, so the build is not at fault
        assertFalse(SlurmLauncher.jobStateFailsClaimedBuild("NODE_FAIL", true));
        assertFalse(SlurmLauncher.jobStateFailsClaimedBuild("BOOT_FAIL", false));
        // A job that ran out of time or memory had a node
        assertTrue(SlurmLauncher.jobStateFailsClaimedBuild("TIMEOUT", false));
        assertTrue(SlurmLauncher.jobStateFailsClaimedBuild("OUT_OF_MEMORY", true));
    }

    @Test
    void isFailedState_recognizesTerminalStates() {
        assertTrue(SlurmClient.isFailedState("FAILED"));
        assertTrue(SlurmClient.isFailedState("CANCELLED"));
        assertTrue(SlurmClient.isFailedState("TIMEOUT"));
        assertTrue(SlurmClient.isFailedState("NODE_FAIL"));
        assertTrue(SlurmClient.isFailedState("OUT_OF_MEMORY"));
        assertFalse(SlurmClient.isFailedState("RUNNING"));
        assertFalse(SlurmClient.isFailedState("PENDING"));
        assertFalse(SlurmClient.isFailedState(null));
    }
}
