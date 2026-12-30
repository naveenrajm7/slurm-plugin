package io.jenkins.plugins.slurm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import hudson.model.Label;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.model.Result;
import hudson.model.TaskListener;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.slaves.SlaveComputer;
import io.jenkins.plugins.slurm.client.ApiException;
import io.jenkins.plugins.slurm.client.SlurmJobStatus;
import io.jenkins.plugins.slurm.client.model.JobDescMsg;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * A launch that never gets a node must not abort a waiting build. A job that was allocated and
 * then broke fails only the build that agent claimed (issue #49).
 */
@WithJenkins
class SlurmLaunchFailureTest {

    /** slurmrestd body for error 2014: no node configuration is available right now. */
    private static final String NO_NODE =
            "{\"errors\":[{\"error_number\":2014,\"error\":\"Requested node configuration is not available\"}]}";

    /** slurmrestd body for error 2045, which slurmrestd returns as HTTP 500 (issue #63). */
    private static final String INVALID_ACCOUNT =
            "{\"errors\":[{\"error_number\":2045,\"error\":\"Invalid account or account/partition combination\"}]}";

    @Test
    void transientSubmit_retriesAndLeavesBothBuildsQueued(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "transient-cloud");
        cloud.submitFailure = new ApiException(new IOException("Invalid status line: \"HTTP/0.9 400 BAD REQUEST\""));
        WaitingBuilds waiting = waitingBuilds(j);
        long failed = SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED);
        long submitted = SlurmMetrics.count(SlurmMetricNames.JOBS_SUBMITTED);
        long cancelled = SlurmMetrics.count(SlurmMetricNames.JOBS_CANCELLED);
        try {
            SlurmLauncher launcher = fastLauncher();
            SlurmAgent agent = agent(cloud, "transient-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertTrue(cloud.submits.get() >= SlurmLauncher.SUBMIT_ATTEMPTS, "submits=" + cloud.submits.get());
            assertTrue(isStillQueued(waiting.ownerA), "the claimed build must stay queued");
            assertTrue(isStillQueued(waiting.ownerB), "another build on the same label must stay queued");
            assertNotNull(launcher.getProblem());
            String problem = launcher.getProblem().getMessage();
            assertTrue(problem.contains("Slurm submit failed"), problem);
            assertTrue(problem.contains("Invalid status line"), problem);
            assertFalse(problem.contains("retention strategy"), problem);
            assertTrue(cloud.cancelled.isEmpty());
            assertEquals(failed + 1, SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED));
            assertEquals(submitted, SlurmMetrics.count(SlurmMetricNames.JOBS_SUBMITTED));
            assertEquals(cancelled, SlurmMetrics.count(SlurmMetricNames.JOBS_CANCELLED));
        } finally {
            waiting.close(j);
        }
    }

    @Test
    void transientSubmit_resaveAfterTerminate_freesTheTemplateSlot(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "race-cloud");
        SlurmJobTemplate template = cloud.getTemplateById(cloud.templateId);
        template.setInstanceCap(1);
        cloud.submitFailure = new ApiException(new IOException("Invalid status line: \"HTTP/0.9 400 BAD REQUEST\""));

        WaitingBuilds waiting = waitingBuilds(j);
        try {
            SlurmLauncher launcher = fastLauncher();
            SlurmAgent agent = new ReSavingAgent("race-agent", cloud, launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);

            SlurmProvisioningLimits limits = SlurmProvisioningLimits.get();
            assertTrue(limits.isTemplateAtCapacity(cloud, template), "the saved-back node must count toward the cap");
            assertEquals(1, limits.getTemplateCount(template.getId()));

            SlaveComputer computer = (SlaveComputer) agent.toComputer();
            assertNotNull(computer);
            assertThrows(RuntimeException.class, () -> launcher.launch(computer, TaskListener.NULL));

            assertNull(
                    j.jenkins.getNode(agent.getNodeName()), "terminate-then-save must not leave the agent registered");
            assertFalse(limits.isTemplateAtCapacity(cloud, template));
            assertEquals(0, limits.getTemplateCount(template.getId()));
            assertFalse(launcher.isLaunchSupported());
            assertTrue(cloud.submits.get() >= SlurmLauncher.SUBMIT_ATTEMPTS);
            assertTrue(cloud.cancelled.isEmpty(), "submit never returned a job id");
        } finally {
            waiting.close(j);
        }
    }

    @Test
    void surplus_resaveAfterTerminate_freesTheTemplateSlot(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "surplus-race-cloud");
        SlurmJobTemplate template = cloud.getTemplateById(cloud.templateId);
        template.setInstanceCap(1);
        SlurmLauncher launcher = fastLauncher();
        SlurmAgent agent = new ReSavingAgent("surplus-race-agent", cloud, launcher);
        j.jenkins.addNode(agent);

        SlurmProvisioningLimits limits = SlurmProvisioningLimits.get();
        assertTrue(limits.isTemplateAtCapacity(cloud, template));
        SlaveComputer computer = (SlaveComputer) agent.toComputer();
        assertNotNull(computer);
        assertThrows(RuntimeException.class, () -> launcher.launch(computer, TaskListener.NULL));

        assertNull(j.jenkins.getNode(agent.getNodeName()), "surplus cleanup must remove a saved-back node");
        assertFalse(limits.isTemplateAtCapacity(cloud, template));
        assertEquals(0, limits.getTemplateCount(template.getId()));
        assertEquals(0, cloud.submits.get(), "surplus agents must stop before submit");
        assertFalse(launcher.isLaunchSupported());
    }

    @Test
    void secondLaunch_onLeftoverNode_deletesIt(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "leftover-cloud");
        SlurmJobTemplate template = cloud.getTemplateById(cloud.templateId);
        template.setInstanceCap(1);

        SlurmLauncher launcher = fastLauncher();
        launcher.setProblem(new IOException("Slurm submit failed: Invalid status line"));
        assertFalse(launcher.isLaunchSupported());

        SlurmAgent agent = noopAgent("leftover-agent", cloud, launcher);
        j.jenkins.addNode(agent);

        SlurmProvisioningLimits limits = SlurmProvisioningLimits.get();
        assertTrue(limits.isTemplateAtCapacity(cloud, template));
        assertEquals(1, limits.getTemplateCount(template.getId()));

        SlaveComputer computer = (SlaveComputer) agent.toComputer();
        assertNotNull(computer);
        launcher.launch(computer, TaskListener.NULL);

        assertNull(j.jenkins.getNode(agent.getNodeName()));
        assertEquals(0, cloud.submits.get(), "a failed launcher must not submit another job");
        assertFalse(limits.isTemplateAtCapacity(cloud, template));
        assertEquals(0, limits.getTemplateCount(template.getId()));
    }

    @Test
    void invalidJob_inPipelineTemplate_cancelsOnlyTheClaimedBuild(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "reject-cloud");
        cloud.getTemplateById(cloud.templateId).markPipelineDefined();
        cloud.submitFailure = new ApiException(400, "Invalid partition name");
        WaitingBuilds waiting = waitingBuilds(j);
        long failed = SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED);
        long submitted = SlurmMetrics.count(SlurmMetricNames.JOBS_SUBMITTED);
        try {
            SlurmLauncher launcher = fastLauncher();
            SlurmAgent agent = agent(cloud, "reject-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertTrue(cloud.submits.get() == 1, "an invalid job must not be retried, submits=" + cloud.submits.get());
            assertFalse(isStillQueued(waiting.ownerA), "the claimed build should fail");
            assertTrue(isStillQueued(waiting.ownerB), "the other build must keep waiting");
            assertNotNull(launcher.getProblem());
            String problem = launcher.getProblem().getMessage();
            assertTrue(problem.contains("Slurm submit failed"), problem);
            assertTrue(problem.contains("Invalid partition name"), problem);
            assertFalse(problem.contains("retention strategy"), problem);
            assertEquals(failed + 1, SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED));
            assertEquals(submitted, SlurmMetrics.count(SlurmMetricNames.JOBS_SUBMITTED));
        } finally {
            waiting.close(j);
        }
    }

    @Test
    void invalidJob_inStaticTemplate_leavesBothBuildsQueued(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "static-reject-cloud");
        cloud.submitFailure = new ApiException(400, "Invalid partition name");
        WaitingBuilds waiting = waitingBuilds(j);
        try {
            SlurmLauncher launcher = fastLauncher();
            SlurmAgent agent = agent(cloud, "static-reject-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertEquals(1, cloud.submits.get(), "a rejected static template is not retried");
            assertTrue(isStillQueued(waiting.ownerA), "a bad static template must not fail the build");
            assertTrue(isStillQueued(waiting.ownerB));
            assertTrue(cloud.cancelled.isEmpty());
            assertTrue(launcher.getProblem().getMessage().contains("Invalid partition name"));
            assertEquals(
                    SlurmProvisioningBackoff.BLOCKED,
                    SlurmProvisioningBackoff.get().admit(cloud.templateId, System.currentTimeMillis()));
        } finally {
            SlurmProvisioningBackoff.get().forget(cloud.templateId);
            waiting.close(j);
        }
    }

    @Test
    void noNode2014_inPipelineTemplate_leavesBuildsQueuedAndIsNotRetried(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "no-node-cloud");
        cloud.getTemplateById(cloud.templateId).markPipelineDefined();
        cloud.submitFailure = new ApiException(422, "Requested node configuration is not available", null, NO_NODE);
        WaitingBuilds waiting = waitingBuilds(j);
        try {
            SlurmLauncher launcher = fastLauncher();
            SlurmAgent agent = agent(cloud, "no-node-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertEquals(1, cloud.submits.get(), "error 2014 is not retried within one launch");
            assertTrue(isStillQueued(waiting.ownerA), "no node available must not fail the build");
            assertTrue(isStillQueued(waiting.ownerB));
            assertTrue(cloud.cancelled.isEmpty());
            assertTrue(launcher.getProblem().getMessage().contains("(Slurm error 2014)"));
        } finally {
            SlurmProvisioningBackoff.get().forget(cloud.templateId);
            waiting.close(j);
        }
    }

    @Test
    void invalidAccount2045_inPipelineTemplate_cancelsClaimedBuildEvenWhenHttp500(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "account-cloud");
        cloud.getTemplateById(cloud.templateId).markPipelineDefined();
        cloud.submitFailure = new ApiException(500, "Invalid account", null, INVALID_ACCOUNT);
        WaitingBuilds waiting = waitingBuilds(j);
        try {
            SlurmLauncher launcher = fastLauncher();
            SlurmAgent agent = agent(cloud, "account-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertEquals(1, cloud.submits.get(), "a permanent Slurm error is not retried");
            assertFalse(isStillQueued(waiting.ownerA), "an invalid account in the pipeline should fail the build");
            assertTrue(isStillQueued(waiting.ownerB));
            assertTrue(launcher.getProblem().getMessage().contains("(Slurm error 2045)"));
        } finally {
            SlurmProvisioningBackoff.get().forget(cloud.templateId);
            waiting.close(j);
        }
    }

    @Test
    void http405_isRetriedThenLeavesBuildsQueued(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "method-cloud");
        cloud.submitFailure = new ApiException(405, "Invalid HTTP method");
        WaitingBuilds waiting = waitingBuilds(j);
        try {
            SlurmLauncher launcher = fastLauncher();
            SlurmAgent agent = agent(cloud, "method-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertEquals(SlurmLauncher.SUBMIT_ATTEMPTS, cloud.submits.get(), "405 is retried within one launch");
            assertTrue(isStillQueued(waiting.ownerA), "a transient 405 must not fail the build");
            assertTrue(isStillQueued(waiting.ownerB));
        } finally {
            SlurmProvisioningBackoff.get().forget(cloud.templateId);
            waiting.close(j);
        }
    }

    @Test
    void failedBeforeRunning_leavesBuildQueuedAndCancelsTheJob(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "prerun-cloud");
        cloud.jobId = "424202";
        WaitingBuilds waiting = waitingBuilds(j);
        try {
            SlurmLauncher launcher = fastLauncher();
            launcher.agentTimeoutOverrideMs = 30_000L;
            launcher.jobStatusSource = jobId -> new SlurmJobStatus(jobId, "FAILED", "NonZeroExitCode", "nid1");
            SlurmAgent agent = agent(cloud, "prerun-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertTrue(cloud.cancelled.contains("424202"), "cancelled=" + cloud.cancelled);
            assertTrue(isStillQueued(waiting.ownerA), "a job that failed before RUNNING gave no node");
            assertTrue(isStillQueued(waiting.ownerB));
            assertTrue(launcher.getProblem().getMessage().contains("FAILED"));
        } finally {
            SlurmProvisioningBackoff.get().forget(cloud.templateId);
            waiting.close(j);
        }
    }

    @Test
    void backingOffTemplate_isNotPlannedAgainUntilTheWindowEnds(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "backoff-cloud");
        SlurmProvisioningBackoff.get().recordFailure(cloud.templateId, System.currentTimeMillis());
        try {
            SlurmTestHelper.queueItems(j.jenkins, "not-a-queue-label", 2);

            Collection<PlannedNode> planned =
                    SlurmTestHelper.provisionAndAwait(cloud, j.jenkins, "not-a-queue-label", 2);

            assertTrue(planned.isEmpty(), "a template in backoff must not plan agents, planned=" + planned.size());
            assertEquals(0, cloud.submits.get());
        } finally {
            SlurmProvisioningBackoff.get().forget(cloud.templateId);
        }
    }

    @Test
    void probe_isNotLostWhenTheTemplateIsAtItsCap(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "probe-cap-cloud");
        cloud.getTemplateById(cloud.templateId).setInstanceCap(1);
        j.jenkins.addNode(SlurmTestHelper.createStaticAgent("holds-the-cap", cloud.name, cloud.templateId));
        SlurmProvisioningBackoff backoff = SlurmProvisioningBackoff.get();
        backoff.recordFailure(
                cloud.templateId, System.currentTimeMillis() - 2 * SlurmProvisioningBackoff.INITIAL_DELAY_MS);
        try {
            SlurmTestHelper.queueItems(j.jenkins, "not-a-queue-label", 1);
            assertTrue(SlurmTestHelper.provisionAndAwait(cloud, j.jenkins, "not-a-queue-label", 1)
                    .isEmpty());
            assertEquals(
                    SlurmProvisioningBackoff.PROBE_ONLY, backoff.admit(cloud.templateId, System.currentTimeMillis()));
        } finally {
            backoff.forget(cloud.templateId);
        }
    }

    @Test
    void pendingTimeout_cancelsSlurmJobAndLeavesTheBuildQueued(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "pending-cloud");
        cloud.jobId = "424200";
        WaitingBuilds waiting = waitingBuilds(j);
        long submitted = SlurmMetrics.count(SlurmMetricNames.JOBS_SUBMITTED);
        long failed = SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED);
        long timedOut = SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED_TIMEOUT);
        long cancelled = SlurmMetrics.count(SlurmMetricNames.JOBS_CANCELLED);
        try {
            SlurmLauncher launcher = fastLauncher();
            launcher.agentTimeoutOverrideMs = 0L;
            SlurmAgent agent = agent(cloud, "pending-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertTrue(cloud.cancelled.contains("424200"), "cancelled=" + cloud.cancelled);
            assertTrue(isStillQueued(waiting.ownerA), "a job that never ran must not fail the build");
            assertTrue(isStillQueued(waiting.ownerB));
            assertNotNull(launcher.getProblem());
            String problem = launcher.getProblem().getMessage();
            assertTrue(problem.contains("never reached RUNNING"), problem);
            assertFalse(problem.contains("retention strategy"), problem);
            assertEquals(submitted + 1, SlurmMetrics.count(SlurmMetricNames.JOBS_SUBMITTED));
            assertEquals(failed + 1, SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED));
            assertEquals(timedOut + 1, SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED_TIMEOUT));
            assertEquals(cancelled + 1, SlurmMetrics.count(SlurmMetricNames.JOBS_CANCELLED));
        } finally {
            waiting.close(j);
        }
    }

    @Test
    void failureAfterRunning_cancelsOnlyTheClaimedBuild(JenkinsRule j) throws Exception {
        RecordingCloud cloud = cloud(j, "running-cloud");
        cloud.jobId = "424201";
        WaitingBuilds waiting = waitingBuilds(j);
        long submitted = SlurmMetrics.count(SlurmMetricNames.JOBS_SUBMITTED);
        long failed = SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED);
        long timedOut = SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED_TIMEOUT);
        long cancelled = SlurmMetrics.count(SlurmMetricNames.JOBS_CANCELLED);
        try {
            SlurmLauncher launcher = fastLauncher();
            launcher.agentTimeoutOverrideMs = 30_000L;
            AtomicInteger polls = new AtomicInteger();
            launcher.jobStatusSource = jobId -> {
                if (polls.getAndIncrement() == 0) {
                    return new SlurmJobStatus(jobId, "RUNNING", null, "nid1");
                }
                return new SlurmJobStatus(jobId, "FAILED", "NonZeroExitCode", "nid1");
            };
            SlurmAgent agent = agent(cloud, "running-agent", launcher);
            agent.trackProvisioningOwner(waiting.ownerA);
            j.jenkins.addNode(agent);
            agent.toComputer().connect(false);

            awaitNodeGone(j, agent.getNodeName());
            assertTrue(polls.get() >= 2, "polls=" + polls.get());
            assertTrue(cloud.cancelled.contains("424201"), "cancelled=" + cloud.cancelled);
            assertFalse(isStillQueued(waiting.ownerA), "the build whose job broke should fail");
            assertTrue(isStillQueued(waiting.ownerB), "the other build must keep waiting");
            assertNotNull(launcher.getProblem());
            String problem = launcher.getProblem().getMessage();
            assertTrue(problem.contains("FAILED"), problem);
            assertFalse(problem.contains("retention strategy"), problem);
            assertEquals(submitted + 1, SlurmMetrics.count(SlurmMetricNames.JOBS_SUBMITTED));
            assertEquals(failed + 1, SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED));
            assertEquals(timedOut, SlurmMetrics.count(SlurmMetricNames.LAUNCH_FAILED_TIMEOUT));
            assertEquals(cancelled + 1, SlurmMetrics.count(SlurmMetricNames.JOBS_CANCELLED));
        } finally {
            waiting.close(j);
        }
    }

    private static SlurmLauncher fastLauncher() {
        SlurmLauncher launcher = new SlurmLauncher();
        launcher.submitBackoffMs = new long[] {0L, 0L, 0L};
        launcher.statusCheckIntervalMs = 0L;
        launcher.connectionPollMs = 0L;
        return launcher;
    }

    private static RecordingCloud cloud(JenkinsRule j, String name) throws Exception {
        SlurmJobTemplate template = SlurmTestHelper.createTemplate("cpu", "not-a-queue-label", 4);
        template.setScript("#!/bin/bash\necho agent\n");
        RecordingCloud cloud = new RecordingCloud(name);
        cloud.setJobTemplates(Collections.singletonList(template));
        j.jenkins.clouds.add(cloud);
        cloud.templateId = template.getId();
        return cloud;
    }

    private static SlurmAgent agent(RecordingCloud cloud, String name, SlurmLauncher launcher) throws Exception {
        return noopAgent(name, cloud, launcher);
    }

    /** Tests start launch explicitly after node registration has finished. */
    private static SlurmAgent noopAgent(String name, RecordingCloud cloud, SlurmLauncher launcher) throws Exception {
        return new SlurmAgent(
                name,
                "test agent",
                "/tmp",
                1,
                Node.Mode.NORMAL,
                "linux",
                launcher,
                SlurmTestHelper.noConnect(),
                Collections.emptyList(),
                cloud.name,
                cloud.templateId,
                "compute",
                new ProvisioningActivity.Id(cloud.name, "template", name));
    }

    /**
     * {@code terminate()} removes the node, then the production save race writes that same agent back.
     */
    private static final class ReSavingAgent extends SlurmAgent {
        ReSavingAgent(String name, RecordingCloud cloud, SlurmLauncher launcher) throws Exception {
            super(
                    name,
                    "test agent",
                    "/tmp",
                    1,
                    Node.Mode.NORMAL,
                    "linux",
                    launcher,
                    SlurmTestHelper.noConnect(),
                    Collections.emptyList(),
                    cloud.name,
                    cloud.templateId,
                    "compute",
                    new ProvisioningActivity.Id(cloud.name, "template", name));
        }

        @Override
        public void terminate() throws IOException, InterruptedException {
            super.terminate();
            Jenkins.get().addNode(this);
        }
    }

    private static WaitingBuilds waitingBuilds(JenkinsRule j) throws Exception {
        JobUtils.clearProvisioningClaimsForTest();
        j.jenkins.setNumExecutors(4);
        Label label = Label.get("testcloud");
        WorkflowRun first = scheduleWaiting(j, "wait-a-" + System.nanoTime());
        WorkflowRun second = scheduleWaiting(j, "wait-b-" + System.nanoTime());
        JobUtils.ProvisioningOwner ownerA = JobUtils.claimProvisioningOwner(label, "testcloud", "agent-a");
        JobUtils.ProvisioningOwner ownerB = JobUtils.claimProvisioningOwner(label, "testcloud", "agent-b");
        assertNotNull(ownerA);
        assertNotNull(ownerB);
        return new WaitingBuilds(first, second, ownerA, ownerB);
    }

    /** {@link Queue#getItem(long)} also returns a {@link Queue.LeftItem} after cancel. */
    private static boolean isStillQueued(JobUtils.ProvisioningOwner owner) {
        for (Queue.Item item : Queue.getInstance().getItems()) {
            if (item.getId() == owner.queueItemId) {
                return true;
            }
        }
        return false;
    }

    private static void awaitNodeGone(JenkinsRule j, String name) throws Exception {
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline) {
            if (j.jenkins.getNode(name) == null) {
                SlurmTestHelper.awaitLaunchThreadsSettled(j.jenkins);
                return;
            }
            Thread.sleep(50);
        }
        fail("agent " + name + " was still registered");
    }

    private static WorkflowRun scheduleWaiting(JenkinsRule j, String name) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition("node('testcloud') {\n  echo 'ran'\n}\n", false));
        WorkflowRun run = job.scheduleBuild2(0).waitForStart();
        j.waitForMessage("Still waiting to schedule task", run);
        return run;
    }

    private static final class WaitingBuilds {
        final WorkflowRun first;
        final WorkflowRun second;
        final JobUtils.ProvisioningOwner ownerA;
        final JobUtils.ProvisioningOwner ownerB;

        WaitingBuilds(
                WorkflowRun first,
                WorkflowRun second,
                JobUtils.ProvisioningOwner ownerA,
                JobUtils.ProvisioningOwner ownerB) {
            this.first = first;
            this.second = second;
            this.ownerA = ownerA;
            this.ownerB = ownerB;
        }

        void close(JenkinsRule j) throws Exception {
            JobUtils.clearProvisioningClaimsForTest();
            abortIfBuilding(j, second);
            abortIfBuilding(j, first);
        }
    }

    private static void abortIfBuilding(JenkinsRule j, WorkflowRun run) throws Exception {
        if (run != null && run.isBuilding() && run.getExecution() != null) {
            run.getExecution().interrupt(Result.ABORTED);
            j.waitForCompletion(run);
        }
    }

    /** Records submit and cancel calls so the test does not need a live slurmrestd. */
    private static final class RecordingCloud extends SlurmCloud {
        final transient AtomicInteger submits = new AtomicInteger();
        final transient List<String> cancelled = Collections.synchronizedList(new ArrayList<>());
        transient Exception submitFailure;
        transient String jobId = "42";
        transient String templateId;

        RecordingCloud(String name) {
            super(name, "http://127.0.0.1:9", null, "compute", 4, 1);
        }

        @Override
        public String submitJob(JobDescMsg jobDesc, TaskListener listener) throws Exception {
            submits.incrementAndGet();
            if (submitFailure != null) {
                throw submitFailure;
            }
            if (listener != null) {
                listener.getLogger().println("Job submitted with ID: " + jobId);
            }
            return jobId;
        }

        @Override
        public void cancelJob(String id, TaskListener listener) {
            cancelled.add(id);
            if (listener != null) {
                listener.getLogger().println("Canceled Slurm job: " + id);
            }
        }
    }
}
