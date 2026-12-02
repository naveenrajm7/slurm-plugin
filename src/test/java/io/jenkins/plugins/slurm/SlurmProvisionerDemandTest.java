package io.jenkins.plugins.slurm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Computer;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.TaskListener;
import hudson.slaves.Cloud;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.NodeProvisioner;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.slaves.SlaveComputer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Demand arithmetic of {@link SlurmCloud#provision} (issue #71).
 *
 * <p>Jenkins core subtracts planned and connecting agents before it calls the cloud, so the cloud
 * must not subtract the launching agents a second time. The number of Slurm jobs in flight for a
 * label has to equal the number of waiting queue items.
 */
@WithJenkins
class SlurmProvisionerDemandTest {

    private static final String LABEL = "gfx1101";

    @AfterEach
    void cleanUp() {
        JobUtils.clearProvisioningClaimsForTest();
    }

    /**
     * 18 waiting items and 9 launching agents, the shape from the live controller. Core passes
     * {@code excessWorkload = 18 - 9}. The cloud must plan the other 9, not 0.
     */
    @Test
    void launchingAgentsAreNotSubtractedTwice(JenkinsRule j) throws Exception {
        j.jenkins.setNumExecutors(0);
        StuckCloud cloud = register(j, "demand-cloud", 50);
        try {
            queueItems(j, LABEL, 18);
            Label label = j.jenkins.getLabel(LABEL);

            Collection<PlannedNode> first = cloud.provision(new Cloud.CloudState(label, 0), 9);
            assertEquals(9, first.size(), "the first 9 agents cover 9 of the 18 waiting items");
            settle(j, first);
            assertEquals(9, InProvisioning.getInProvisioningCount(label), "9 agents are launching");

            Collection<PlannedNode> second = cloud.provision(new Cloud.CloudState(label, 0), 18 - 9);
            assertEquals(9, second.size(), "core reports 18 - 9 = 9; the cloud must plan all of them");
            settle(j, second);

            Collection<PlannedNode> third = cloud.provision(new Cloud.CloudState(label, 0), 18 - 18);
            assertEquals(0, third.size());
            assertEquals(18, slurmAgents(j).size());
        } finally {
            cloud.finish(j);
        }
    }

    /** {@code excessWorkload} is an upper bound, and the queue bounds it from the other side. */
    @Test
    void neverPlansMoreAgentsThanWaitingItems(JenkinsRule j) throws Exception {
        j.jenkins.setNumExecutors(0);
        StuckCloud cloud = register(j, "bound-cloud", 50);
        try {
            queueItems(j, LABEL, 4);
            Label label = j.jenkins.getLabel(LABEL);

            Collection<PlannedNode> planned = cloud.provision(new Cloud.CloudState(label, 0), 10);
            assertEquals(4, planned.size(), "4 waiting items need 4 agents however large excessWorkload is");
            settle(j, planned);

            assertEquals(
                    0, cloud.provision(new Cloud.CloudState(label, 0), 10).size(), "every item already has an agent");
        } finally {
            cloud.finish(j);
        }
    }

    /**
     * One launching agent must not stand in for items waiting on another label expression it also
     * satisfies (issue #66).
     */
    @Test
    void overlappingLabelsAreCountedPerItem(JenkinsRule j) throws Exception {
        j.jenkins.setNumExecutors(0);
        SlurmJobTemplate a = SlurmTestHelper.createTemplate("a", "gfx942", 50);
        SlurmJobTemplate b = SlurmTestHelper.createTemplate("b", "gfx950", 50);
        StuckCloud cloud = new StuckCloud("overlap-cloud", 50);
        cloud.setJobTemplates(List.of(a, b));
        j.jenkins.clouds.add(cloud);
        try {
            queueItems(j, "gfx942", 2);
            queueItems(j, "gfx950", 2);
            queueItems(j, "gfx942||gfx950", 3);

            Collection<PlannedNode> forA = cloud.provision(new Cloud.CloudState(j.jenkins.getLabel("gfx942"), 0), 2);
            Collection<PlannedNode> forB = cloud.provision(new Cloud.CloudState(j.jenkins.getLabel("gfx950"), 0), 2);
            assertEquals(2, forA.size());
            assertEquals(2, forB.size());
            settle(j, forA);
            settle(j, forB);

            Label either = j.jenkins.getLabel("gfx942||gfx950");
            assertTrue(InProvisioning.getInProvisioningCount(either) >= 4, "four launching agents satisfy A||B");
            Collection<PlannedNode> forEither = cloud.provision(new Cloud.CloudState(either, 0), 3);
            assertEquals(3, forEither.size(), "the three A||B items still have no agent of their own");
            settle(j, forEither);
        } finally {
            cloud.finish(j);
        }
    }

    /**
     * Drives the real {@link NodeProvisioner} with agents that stay connecting, the way Slurm
     * agents do while their job is pending. N waiting items must end up with N agents. With the
     * double subtraction the provisioner stops at about N/2 once core's average of connecting
     * executors has caught up.
     */
    @Test
    void realNodeProvisionerPlansOneAgentPerWaitingItem(JenkinsRule j) throws Exception {
        j.jenkins.setNumExecutors(0);
        StuckCloud cloud = register(j, "real-cloud", 50);
        int waiting = 8;
        try {
            queueItems(j, LABEL, waiting);
            Label label = j.jenkins.getLabel(LABEL);
            NodeProvisioner.NodeProvisionerInvoker invoker = j.jenkins
                    .getExtensionList(NodeProvisioner.NodeProvisionerInvoker.class)
                    .get(0);

            // Core ramps up on its own schedule, and that is slower on a busy CI machine, so
            // wait for the agents instead of guessing when the provisioner has gone quiet.
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(150);
            while (System.currentTimeMillis() < deadline && slurmAgents(j).size() < waiting) {
                invoker.run();
                Thread.sleep(200);
            }
            // Keep driving the provisioner: it must not plan beyond the waiting items.
            for (int round = 0; round < 25; round++) {
                invoker.run();
                Thread.sleep(200);
            }

            assertEquals(
                    waiting,
                    slurmAgents(j).size(),
                    "one Slurm agent per waiting item, not half of them (connecting agents: "
                            + InProvisioning.getInProvisioningCount(label) + ")");
        } finally {
            cloud.finish(j);
        }
    }

    private static StuckCloud register(JenkinsRule j, String name, int cap) {
        SlurmJobTemplate template = SlurmTestHelper.createTemplate("gfx1101", LABEL, cap);
        template.setRunOnce(false);
        template.setIdleMinutes(60);
        StuckCloud cloud = new StuckCloud(name, cap);
        cloud.setJobTemplates(List.of(template));
        j.jenkins.clouds.add(cloud);
        return cloud;
    }

    private static void queueItems(JenkinsRule j, String labelExpression, int count) throws Exception {
        SlurmTestHelper.queueItems(j.jenkins, labelExpression, count);
    }

    private static void settle(JenkinsRule j, Collection<PlannedNode> planned) throws Exception {
        for (PlannedNode node : planned) {
            node.future.get(30, TimeUnit.SECONDS);
        }
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(30);
        while (System.currentTimeMillis() < deadline) {
            boolean allConnecting = true;
            for (Node node : slurmAgents(j)) {
                Computer computer = node.toComputer();
                if (!(computer instanceof SlaveComputer slave) || !slave.isConnecting()) {
                    allConnecting = false;
                }
            }
            if (allConnecting) {
                return;
            }
            Thread.sleep(50);
        }
    }

    private static List<Node> slurmAgents(JenkinsRule j) {
        List<Node> agents = new ArrayList<>();
        for (Node node : j.jenkins.getNodes()) {
            if (node instanceof SlurmAgent) {
                agents.add(node);
            }
        }
        return agents;
    }

    /** Cloud whose agents never connect: the launcher blocks, so the computers stay connecting. */
    public static final class StuckCloud extends SlurmCloud {
        final transient CountDownLatch release = new CountDownLatch(1);

        public StuckCloud(String name, int cap) {
            super(name, "http://127.0.0.1:9", null, "compute", cap, 1);
        }

        @Override
        protected ComputerLauncher createLauncher() {
            return new StuckLauncher(release);
        }

        void finish(JenkinsRule j) throws Exception {
            release.countDown();
            for (Node node : new ArrayList<>(j.jenkins.getNodes())) {
                if (node instanceof SlurmAgent) {
                    j.jenkins.removeNode(node);
                }
            }
            j.jenkins.clouds.remove(this);
            SlurmTestHelper.awaitLaunchThreadsSettled(j.jenkins);
        }
    }

    public static final class StuckLauncher extends ComputerLauncher {
        private final transient CountDownLatch release;

        public StuckLauncher() {
            this(null);
        }

        StuckLauncher(CountDownLatch release) {
            this.release = release;
        }

        @Override
        public void launch(SlaveComputer computer, TaskListener listener) throws InterruptedException {
            if (release != null) {
                release.await(120, TimeUnit.SECONDS);
            }
        }
    }
}
