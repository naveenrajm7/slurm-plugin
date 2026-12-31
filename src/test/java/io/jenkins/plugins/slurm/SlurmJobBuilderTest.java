package io.jenkins.plugins.slurm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.slurm.client.model.JobDescMsg;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link SlurmJobBuilder} script generation.
 */
public class SlurmJobBuilderTest {

    private static final String JENKINS_URL = "http://jenkins:8080/jenkins/";
    private static final String AGENT_NAME = "test-agent-1";
    private static final String SECRET = "abc123";

    @Test
    public void testPyxisScriptUsesContainerPaths() {
        SlurmJobTemplate template = baseTemplate();
        PyxisConfig pyxis = new PyxisConfig();
        pyxis.setContainerImage("/path/to/image.sqsh");
        template.setPyxis(pyxis);
        // launchMode inferred as PYXIS because pyxis is configured (backwards-compat)

        String script = buildScript(template);

        assertTrue(script.contains("--container-image=/path/to/image.sqsh"));
        assertTrue(script.contains(AgentLaunchConfig.CONTAINER_JAVA_PATH));
        assertTrue(script.contains(AgentLaunchConfig.CONTAINER_JAR_PATH));
        assertTrue(script.contains("-webSocket"));
        assertTrue(script.contains("-workDir /tmp/" + AGENT_NAME));
        assertFalse(script.contains("JENKINS_AGENT_ROOT"));
    }

    @Test
    public void testNativeScriptUsesConfiguredPaths() {
        SlurmJobTemplate template = baseTemplate();
        AgentLaunchConfig agent = new AgentLaunchConfig();
        agent.setJavaPath("/usr/bin/java");
        agent.setJarPath("/opt/jenkins/agent.jar");
        template.setAgent(agent);

        String script = buildScript(template);

        assertTrue(script.contains("srun -N1 -n1 /usr/bin/java -jar '/opt/jenkins/agent.jar'"));
        assertTrue(script.contains("-url " + JENKINS_URL));
        assertTrue(script.contains("-secret " + SECRET));
        assertFalse(script.contains("--container-image"));
    }

    @Test
    public void testNativeDownloadJarScript() {
        SlurmJobTemplate template = baseTemplate();
        AgentLaunchConfig agent = new AgentLaunchConfig();
        agent.setDownloadJar(true);
        template.setAgent(agent);

        String script = buildScript(template);

        assertTrue(script.contains("AGENT_JAR=\"$JENKINS_AGENT_ROOT/agent.jar\"\n"));
        assertFalse(script.contains("/tmp/jenkins/agent.jar"));
        assertFalse(script.contains("if [ ! -f"));
        assertTrue(script.contains("curl -fsSL -o \"$AGENT_JAR\" "));
        assertTrue(script.contains("--speed-time 30 \"" + JENKINS_URL + "jnlpJars/agent.jar\""));
        assertTrue(script.contains("wget -q -O \"$AGENT_JAR\" -T 30 \"" + JENKINS_URL + "jnlpJars/agent.jar\""));
        assertTrue(script.contains("java -jar \"$AGENT_JAR\""));
        assertTrue(script.contains("-workDir \"$JENKINS_AGENT_ROOT\""));
    }

    @Test
    public void testJobsAreNotRequeuedAndGeneratedScriptsRefuseARestart() {
        SlurmJobTemplate nativeTemplate = baseTemplate();
        AgentLaunchConfig agent = new AgentLaunchConfig();
        agent.setJarPath("/opt/jenkins/agent.jar");
        agent.setSetupScript("module load java/21");
        nativeTemplate.setAgent(agent);

        SlurmJobTemplate pyxisTemplate = baseTemplate();
        PyxisConfig pyxis = new PyxisConfig();
        pyxis.setContainerImage("/path/to/image.sqsh");
        pyxisTemplate.setPyxis(pyxis);

        for (SlurmJobTemplate template : List.of(nativeTemplate, pyxisTemplate, vmocsTemplate(2))) {
            JobDescMsg job = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET).build();
            assertEquals(Boolean.FALSE, job.getRequeue());
            // First command after the shell options, so a restarted job touches nothing.
            assertTrue(
                    job.getScript()
                            .startsWith("#!/bin/bash\nset -euo pipefail\n"
                                    + "if [ \"${SLURM_RESTART_COUNT:-0}\" -gt 0 ]; then\n"),
                    job.getScript());
        }

        SlurmJobTemplate custom = baseTemplate();
        custom.setScript("#!/bin/bash\necho custom\n");
        JobDescMsg job = new SlurmJobBuilder(custom, AGENT_NAME, JENKINS_URL, SECRET).build();
        assertEquals(Boolean.FALSE, job.getRequeue());
        assertEquals("#!/bin/bash\necho custom\n", job.getScript());
    }

    /** Runs the generated script with stub {@code curl} and {@code srun} commands. */
    @Nested
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "runs the generated bash script")
    class DownloadJarExecutionTest {

        @TempDir
        Path temp;

        private Path bin;
        private Path workdir;

        @BeforeEach
        void createDirectories() throws IOException {
            bin = Files.createDirectory(temp.resolve("bin"));
            workdir = Files.createDirectory(temp.resolve("work"));
            // Succeeds only when the jar passed after -jar is complete.
            writeStub(
                    "srun",
                    "touch \"" + temp + "/srun-called\"\n"
                            + "while [ \"$1\" != -jar ]; do shift; done\n"
                            + "[ \"$(cat \"$2\")\" = complete ]\n");
            // The script only sleeps between download attempts.
            writeStub("sleep", "exit 0\n");
        }

        @Test
        void simultaneousLaunchesEachRunACompleteJar() throws Exception {
            writeStub("curl", "printf comp > \"$3\"\n/bin/sleep 1\nprintf lete >> \"$3\"\n");

            List<Process> launches = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                launches.add(launch("agent-" + i));
            }

            for (int i = 0; i < launches.size(); i++) {
                assertEquals(0, exitCode(launches.get(i)), "agent-" + i + ": " + log("agent-" + i));
                assertFalse(Files.exists(workdir.resolve("agents/agent-" + i)));
            }
            assertFalse(Files.exists(workdir.resolve("agent.jar")));
        }

        @Test
        void corruptSharedJarIsIgnored() throws Exception {
            Files.writeString(workdir.resolve("agent.jar"), "comp");
            writeStub("curl", "printf complete > \"$3\"\n");

            assertEquals(0, exitCode(launch(AGENT_NAME)), log(AGENT_NAME));
        }

        @Test
        void droppedConnectionIsRetried() throws Exception {
            writeStub(
                    "curl",
                    "echo call >> \"" + temp + "/curl-calls\"\n"
                            + "printf comp > \"$3\"\n"
                            + "[ \"$(wc -l < \"" + temp + "/curl-calls\")\" -ge 2 ] || exit 56\n"
                            + "printf complete > \"$3\"\n");

            assertEquals(0, exitCode(launch(AGENT_NAME)), log(AGENT_NAME));
            assertEquals(2, Files.readAllLines(temp.resolve("curl-calls")).size());
        }

        @Test
        void failedDownloadStopsTheLaunchAndLeavesNoJar() throws Exception {
            writeStub("curl", "echo call >> \"" + temp + "/curl-calls\"\nprintf comp > \"$3\"\nexit 56\n");

            assertEquals(1, exitCode(launch(AGENT_NAME)), log(AGENT_NAME));

            assertEquals(3, Files.readAllLines(temp.resolve("curl-calls")).size());
            assertFalse(Files.exists(temp.resolve("srun-called")));
            assertFalse(Files.exists(workdir.resolve("agents/" + AGENT_NAME)));
            assertFalse(Files.exists(workdir.resolve("agent.jar")));
        }

        @Test
        void restartedJobStopsBeforeTheAgentStarts() throws Exception {
            writeStub("curl", "echo call >> \"" + temp + "/curl-calls\"\nprintf complete > \"$3\"\n");

            assertEquals(1, exitCode(launch(AGENT_NAME, "1")), log(AGENT_NAME));

            assertTrue(log(AGENT_NAME).contains("Slurm restarted this job"), log(AGENT_NAME));
            assertFalse(Files.exists(temp.resolve("curl-calls")));
            assertFalse(Files.exists(temp.resolve("srun-called")));
            assertFalse(Files.exists(workdir.resolve("agents/" + AGENT_NAME)));
        }

        private Process launch(String agentName) throws IOException {
            return launch(agentName, null);
        }

        private Process launch(String agentName, String restartCount) throws IOException {
            SlurmJobTemplate template = baseTemplate();
            template.setCurrentWorkingDirectory(workdir.toString());
            AgentLaunchConfig agent = new AgentLaunchConfig();
            agent.setDownloadJar(true);
            template.setAgent(agent);
            String script = new SlurmJobBuilder(template, agentName, JENKINS_URL, SECRET)
                    .build()
                    .getScript();

            Path scriptFile = Files.writeString(temp.resolve(agentName + ".sh"), script);
            ProcessBuilder process = new ProcessBuilder("bash", scriptFile.toString());
            process.environment().put("PATH", bin + ":/usr/local/bin:/usr/bin:/bin");
            process.environment().remove("SLURM_RESTART_COUNT");
            if (restartCount != null) {
                process.environment().put("SLURM_RESTART_COUNT", restartCount);
            }
            process.redirectErrorStream(true);
            process.redirectOutput(temp.resolve(agentName + ".log").toFile());
            return process.start();
        }

        private int exitCode(Process process) throws InterruptedException {
            boolean finished = process.waitFor(60, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
            }
            assertTrue(finished, "script did not finish");
            return process.exitValue();
        }

        private String log(String agentName) throws IOException {
            return Files.readString(temp.resolve(agentName + ".log"));
        }

        private void writeStub(String name, String body) throws IOException {
            Path stub = Files.writeString(bin.resolve(name), "#!/bin/bash\n" + body);
            assertTrue(stub.toFile().setExecutable(true));
        }
    }

    @Test
    public void testTimeMinimumIsSentOnlyWhenPositive() {
        SlurmJobTemplate template = baseTemplate();
        template.setLaunchMode("NATIVE");
        AgentLaunchConfig agent = new AgentLaunchConfig();
        agent.setJarPath("/opt/jenkins/agent.jar");
        template.setAgent(agent);
        template.setTimeLimit(720);

        JobDescMsg omitted = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET).build();
        assertNull(omitted.getTimeMinimum());

        template.setTimeMinimum(0);
        omitted = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET).build();
        assertNull(omitted.getTimeMinimum());

        template.setTimeMinimum(60);
        JobDescMsg job = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET).build();
        assertNotNull(job.getTimeMinimum());
        assertEquals(Boolean.TRUE, job.getTimeMinimum().getSet());
        assertEquals(60, job.getTimeMinimum().getNumber().intValue());
        assertEquals(720, job.getTimeLimit().getNumber().intValue());
    }

    @Test
    public void testNativeScriptIsolatesWorkspacePerAgent() {
        SlurmJobTemplate template = baseTemplate();
        template.setCurrentWorkingDirectory("/var/jenkins_home/");
        AgentLaunchConfig agent = new AgentLaunchConfig();
        agent.setJarPath("/opt/jenkins/agent.jar");
        template.setAgent(agent);

        JobDescMsg job = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET).build();
        String script = job.getScript();

        assertEquals("/var/jenkins_home/", job.getCurrentWorkingDirectory());
        assertTrue(script.contains("JENKINS_AGENT_ROOT='/var/jenkins_home/agents/" + AGENT_NAME + "'"));
        assertTrue(script.contains("mkdir -p \"$JENKINS_AGENT_ROOT\""));
        assertTrue(script.contains("trap 'rm -rf \"$JENKINS_AGENT_ROOT\"' EXIT"));
        assertTrue(script.contains("trap 'exit 143' TERM"));
        assertTrue(script.contains("-workDir \"$JENKINS_AGENT_ROOT\""));
        assertFalse(script.contains("-workDir /tmp/" + AGENT_NAME));
        assertEquals(
                "/var/jenkins_home/agents/" + AGENT_NAME,
                SlurmJobBuilder.nativeAgentRoot("/var/jenkins_home/", AGENT_NAME));
        assertEquals("/tmp/jenkins/agents/" + AGENT_NAME, SlurmJobBuilder.nativeAgentRoot("  ", AGENT_NAME));
    }

    @Test
    public void testPerAgentWorkspaceSkippedForCustomScriptAndPyxis() {
        SlurmJobTemplate nativeTemplate = baseTemplate();
        assertTrue(SlurmJobBuilder.usesPerAgentWorkspace(nativeTemplate));

        nativeTemplate.setScript("#!/bin/bash\necho custom\n");
        assertFalse(SlurmJobBuilder.usesPerAgentWorkspace(nativeTemplate));

        SlurmJobTemplate pyxisTemplate = baseTemplate();
        pyxisTemplate.setLaunchMode("PYXIS");
        PyxisConfig pyxis = new PyxisConfig();
        pyxis.setContainerImage("/path/to/image.sqsh");
        pyxisTemplate.setPyxis(pyxis);
        assertFalse(SlurmJobBuilder.usesPerAgentWorkspace(pyxisTemplate));
    }

    @Test
    public void testNativeSetupScript() {
        SlurmJobTemplate template = baseTemplate();
        AgentLaunchConfig agent = new AgentLaunchConfig();
        agent.setJarPath("/opt/jenkins/agent.jar");
        agent.setSetupScript("module load java/21\n# comment\nexport FOO=bar");
        template.setAgent(agent);

        String script = buildScript(template);

        assertTrue(script.contains("module load java/21"));
        assertTrue(script.contains("export FOO=bar"));
        assertFalse(script.contains("# comment"));
    }

    @Test
    public void testCloudDefaultsUsedWhenTemplateHasNoAgent() {
        SlurmJobTemplate template = baseTemplate();

        AgentLaunchConfig cloudAgent = new AgentLaunchConfig();
        cloudAgent.setJavaPath("/opt/jenkins/jdk-17/bin/java");
        cloudAgent.setJarPath("/opt/jenkins/agent.jar");

        SlurmJobBuilder builder = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET, cloudAgent);
        String script = builder.build().getScript();

        assertTrue(script.contains("/opt/jenkins/jdk-17/bin/java"));
        assertTrue(script.contains("'/opt/jenkins/agent.jar'"));
    }

    @Test
    public void testMissingLaunchConfigFails() {
        SlurmJobTemplate template = baseTemplate();

        SlurmJobBuilder builder = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET);
        assertThrows(IllegalStateException.class, builder::build);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tests for explicit launchMode field
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * When {@code launchMode} is explicitly set to {@code "PYXIS"} the builder must
     * generate a Pyxis/Enroot script, regardless of whether an AgentLaunchConfig is
     * also present on the template.
     */
    @Nested
    class LaunchModeExplicitTest {

        @Test
        void explicitPyxisMode_generatesPyxisScript() {
            SlurmJobTemplate template = baseTemplate();
            template.setLaunchMode("PYXIS");
            PyxisConfig pyxis = new PyxisConfig();
            pyxis.setContainerImage("/images/myapp.sqsh");
            template.setPyxis(pyxis);

            String script = buildScript(template);

            assertTrue(script.contains("--container-image=/images/myapp.sqsh"));
            assertTrue(script.contains(AgentLaunchConfig.CONTAINER_JAVA_PATH));
            assertTrue(script.contains(AgentLaunchConfig.CONTAINER_JAR_PATH));
        }

        @Test
        void explicitNativeMode_generatesNativeScript() {
            SlurmJobTemplate template = baseTemplate();
            template.setLaunchMode("NATIVE");
            AgentLaunchConfig agent = new AgentLaunchConfig();
            agent.setJarPath("/opt/jenkins/agent.jar");
            template.setAgent(agent);

            String script = buildScript(template);

            assertFalse(script.contains("--container-image"));
            assertTrue(script.contains("-jar '/opt/jenkins/agent.jar'"));
        }

        @Test
        void nativeModeWithPyxisAlsoPresent_doesNotUsePyxis() {
            // When the user has launchMode=NATIVE but an old pyxis config is still
            // stored (e.g. after switching modes in the UI), the builder must honour
            // the explicit mode and NOT use the Pyxis config.
            SlurmJobTemplate template = baseTemplate();
            template.setLaunchMode("NATIVE");

            PyxisConfig pyxis = new PyxisConfig();
            pyxis.setContainerImage("/images/myapp.sqsh");
            template.setPyxis(pyxis);

            AgentLaunchConfig agent = new AgentLaunchConfig();
            agent.setJarPath("/opt/jenkins/agent.jar");
            template.setAgent(agent);

            String script = buildScript(template);

            assertFalse(script.contains("--container-image"));
            assertTrue(script.contains("-jar '/opt/jenkins/agent.jar'"));
        }

        @Test
        void pyxisModeWithoutContainerImage_throwsIllegalState() {
            SlurmJobTemplate template = baseTemplate();
            template.setLaunchMode("PYXIS");
            // No PyxisConfig set → must fail with a clear message.

            SlurmJobBuilder builder = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET);
            assertThrows(IllegalStateException.class, builder::build);
        }

        @Test
        void pyxisModeWithEmptyContainerImage_throwsIllegalState() {
            SlurmJobTemplate template = baseTemplate();
            template.setLaunchMode("PYXIS");
            PyxisConfig pyxis = new PyxisConfig(); // containerImage is "" by default
            template.setPyxis(pyxis);

            SlurmJobBuilder builder = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET);
            assertThrows(IllegalStateException.class, builder::build);
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Tests for launchMode inference (backwards-compatibility)
    // ─────────────────────────────────────────────────────────────────────────

    @Nested
    class LaunchModeInferenceTest {

        @Test
        void noConfigAtAll_defaultsToNativeMode() {
            SlurmJobTemplate t = new SlurmJobTemplate();
            // launchMode field is null → must infer NATIVE (pyxis is null)
            assertTrue(t.isNativeLaunch());
            assertFalse(t.isPyxisLaunch());
        }

        @Test
        void pyxisConfigured_noExplicitMode_infersPyxis() {
            SlurmJobTemplate t = new SlurmJobTemplate();
            PyxisConfig pyxis = new PyxisConfig();
            pyxis.setContainerImage("/path/to/img.sqsh");
            t.setPyxis(pyxis);
            // Legacy template without launchMode set → infer from pyxis presence.
            assertTrue(t.isPyxisLaunch());
            assertFalse(t.isNativeLaunch());
        }

        @Test
        void explicitNativeMode_overridesInference_evenWhenPyxisPresent() {
            SlurmJobTemplate t = new SlurmJobTemplate();
            PyxisConfig pyxis = new PyxisConfig();
            pyxis.setContainerImage("/path/to/img.sqsh");
            t.setPyxis(pyxis);
            t.setLaunchMode("NATIVE");

            assertTrue(t.isNativeLaunch());
            assertFalse(t.isPyxisLaunch());
        }

        @Test
        void setLaunchMode_unknownValue_defaultsToNative() {
            SlurmJobTemplate t = new SlurmJobTemplate();
            t.setLaunchMode("UNKNOWN_VALUE");
            assertTrue(t.isNativeLaunch());
        }

        @Test
        void explicitVmocsMode_isNotInferredFromStoredConfig() {
            SlurmJobTemplate t = new SlurmJobTemplate();
            t.setVmocs(vmocs("base-ubuntu"));
            assertTrue(t.isNativeLaunch());
            assertFalse(t.isVmocsLaunch());

            t.setLaunchMode("VMOCS");
            assertTrue(t.isVmocsLaunch());
            assertFalse(t.isNativeLaunch());
            assertFalse(t.isPyxisLaunch());
        }
    }

    @Nested
    class VmocsLaunchTest {

        @Test
        void downloadsJarInsideGuestAndKeepsSecretOutOfScript() {
            SlurmJobTemplate template = vmocsTemplate(2);
            template.setEnvironment("[\"FOO=bar\",\"JENKINS_SECRET=from-user\"]");
            template.getVmocs().setForwardEnv("FOO,MISSING");

            JobDescMsg job = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET).build();
            String script = job.getScript();

            assertTrue(script.contains("--vm-image=base-ubuntu"));
            assertTrue(script.contains("--cpus-per-task=2"));
            assertTrue(script.contains("--kill-on-bad-exit=1"));
            assertTrue(script.contains("--export=ALL"));
            assertTrue(script.contains("--vm-forward-env=JENKINS_URL"));
            assertTrue(script.contains("--vm-forward-env=JENKINS_SECRET"));
            assertTrue(script.contains("--vm-forward-env=JENKINS_AGENT_NAME"));
            assertTrue(script.contains("--vm-forward-env=SLURM_JOB_ID"));
            assertTrue(script.contains("--vm-forward-env=FOO"));
            assertFalse(script.contains("--vm-forward-env=MISSING"));
            assertTrue(script.contains("jnlpJars/agent.jar"));
            assertTrue(script.contains("curl"));
            assertTrue(script.contains("wget"));
            assertTrue(script.contains("JenkinsAgentJarDownloader.java"));
            assertTrue(script.contains("-webSocket"));
            assertFalse(script.contains(SECRET));
            assertFalse(script.contains(JENKINS_URL));
            assertFalse(script.contains("--container-image"));
            assertFalse(script.contains("from-user"));

            assertTrue(job.getEnvironment().contains("JENKINS_URL=" + JENKINS_URL));
            assertTrue(job.getEnvironment().contains("JENKINS_SECRET=" + SECRET));
            assertTrue(job.getEnvironment().contains("JENKINS_AGENT_NAME=" + AGENT_NAME));
            assertTrue(job.getEnvironment().contains("FOO=bar"));
            assertEquals("/var/lib/jenkins-guest", SlurmJobBuilder.remoteFilesystem(template, AGENT_NAME));
        }

        @Test
        void preinstalledJarSkipsDownload() {
            SlurmJobTemplate template = vmocsTemplate(1);
            template.getVmocs().setJarPath("/opt/jenkins/agent.jar");

            String script = buildScript(template);

            assertTrue(script.contains("/opt/jenkins/agent.jar"));
            assertFalse(script.contains("curl"));
            assertFalse(script.contains("JenkinsAgentJarDownloader"));
            assertFalse(script.contains(SECRET));
        }

        @Test
        void quotesGuestWorkDirectory() {
            SlurmJobTemplate template = vmocsTemplate(1);
            template.getVmocs().setWorkDir("/tmp/jenkins agent");

            String script = buildScript(template);

            assertTrue(script.contains("/tmp/jenkins agent"));
            assertTrue(script.contains("'\"'\"'"));
            assertEquals("/tmp/jenkins agent", SlurmJobBuilder.remoteFilesystem(template, AGENT_NAME));
        }

        @Test
        void selectedModeIgnoresStoredPyxisConfig() {
            SlurmJobTemplate template = vmocsTemplate(1);
            PyxisConfig pyxis = new PyxisConfig();
            pyxis.setContainerImage("/images/myapp.sqsh");
            template.setPyxis(pyxis);

            String script = buildScript(template);

            assertTrue(script.contains("--vm-image=base-ubuntu"));
            assertFalse(script.contains("--container-image"));
        }

        @Test
        void customScriptKeepsTemplateWorkingDirectory() {
            SlurmJobTemplate template = vmocsTemplate(1);
            template.setScript("#!/bin/bash\necho custom\n");

            assertFalse(SlurmJobBuilder.usesPerAgentWorkspace(template));
            assertEquals("/tmp/jenkins", SlurmJobBuilder.remoteFilesystem(template, AGENT_NAME));
        }

        @Test
        void missingOrInvalidTemplateFails() {
            SlurmJobTemplate missing = baseTemplate();
            missing.setLaunchMode("VMOCS");
            assertThrows(
                    IllegalStateException.class,
                    () -> new SlurmJobBuilder(missing, AGENT_NAME, JENKINS_URL, SECRET).build());

            SlurmJobTemplate invalid = vmocsTemplate(1);
            invalid.getVmocs().setVmImage("not a template");
            assertThrows(
                    IllegalStateException.class,
                    () -> new SlurmJobBuilder(invalid, AGENT_NAME, JENKINS_URL, SECRET).build());
        }
    }

    @Nested
    class EnvironmentTest {

        @Test
        void commaSeparatedValuesStayIntact() {
            SlurmJobTemplate template = baseTemplate();
            template.setEnvironment("[\"NUMBER_OF_EXECUTORS=1\",\"DOCKER_GPU_MASK_0=0,1,2,3\","
                    + "\"DOCKER_GPU_MASK_ROCR_0=--env ROCR_VISIBLE_DEVICES=0,1,2,3\"]");

            List<String> env = buildEnvironment(template);

            assertTrue(env.contains("NUMBER_OF_EXECUTORS=1"));
            assertTrue(env.contains("DOCKER_GPU_MASK_0=0,1,2,3"));
            assertTrue(env.contains("DOCKER_GPU_MASK_ROCR_0=--env ROCR_VISIBLE_DEVICES=0,1,2,3"));
            assertFalse(env.stream().anyMatch(entry -> entry.startsWith("\"") || entry.contains("\"DOCKER")));
        }

        @Test
        void singleValueWithoutCommaStillRoundTrips() {
            SlurmJobTemplate template = baseTemplate();
            template.setEnvironment("[\"DOCKER_GPU_MASK_0=0\"]");

            List<String> env = buildEnvironment(template);

            assertTrue(env.contains("DOCKER_GPU_MASK_0=0"));
        }

        @Test
        void spacesAndEscapedQuotesArePreserved() {
            SlurmJobTemplate template = baseTemplate();
            template.setEnvironment("[\"GREETING=say \\\"hello, world\\\"\",\"CONFIG={\\\"a\\\":1}\"]");

            List<String> env = buildEnvironment(template);

            assertTrue(env.contains("GREETING=say \"hello, world\""));
            assertTrue(env.contains("CONFIG={\"a\":1}"));
        }

        @Test
        void requiredPathVariablesAreNotOverridden() {
            SlurmJobTemplate template = baseTemplate();
            template.setEnvironment("[\"PATH=/evil/bin\",\"LD_LIBRARY_PATH=/evil/lib\",\"OK=1\"]");

            List<String> env = buildEnvironment(template);

            assertEquals("PATH=/usr/local/bin:/usr/bin:/bin", env.get(0));
            assertEquals("LD_LIBRARY_PATH=/usr/local/lib:/usr/lib", env.get(1));
            assertTrue(env.contains("OK=1"));
            assertFalse(env.contains("PATH=/evil/bin"));
            assertFalse(env.contains("LD_LIBRARY_PATH=/evil/lib"));
        }

        @Test
        void invalidJsonKeepsOnlyRequiredVariables() {
            SlurmJobTemplate template = baseTemplate();
            template.setEnvironment("[not-json");

            List<String> env = buildEnvironment(template);

            assertEquals(List.of("PATH=/usr/local/bin:/usr/bin:/bin", "LD_LIBRARY_PATH=/usr/local/lib:/usr/lib"), env);
        }

        @Test
        void nonArrayEnvironmentIsIgnored() {
            SlurmJobTemplate template = baseTemplate();
            template.setEnvironment("VISIBLE_DEVICES=0,1,2,3");

            List<String> env = buildEnvironment(template);

            assertEquals(List.of("PATH=/usr/local/bin:/usr/bin:/bin", "LD_LIBRARY_PATH=/usr/local/lib:/usr/lib"), env);
        }

        @Test
        void entriesWithoutEqualsAreDropped() {
            SlurmJobTemplate template = baseTemplate();
            template.setEnvironment("[\"NOEQUALS\",\"OK=1\",\"\"]");

            List<String> env = buildEnvironment(template);

            assertTrue(env.contains("OK=1"));
            assertFalse(env.contains("NOEQUALS"));
            assertEquals(3, env.size());
        }
    }

    private static VmocsConfig vmocs(String image) {
        VmocsConfig vmocs = new VmocsConfig();
        vmocs.setVmImage(image);
        vmocs.setWorkDir("/var/lib/jenkins-guest");
        return vmocs;
    }

    private static SlurmJobTemplate vmocsTemplate(int cpus) {
        SlurmJobTemplate template = baseTemplate();
        template.setLaunchMode("VMOCS");
        template.setCpusPerTask(cpus);
        template.setVmocs(vmocs("base-ubuntu"));
        return template;
    }

    private static SlurmJobTemplate baseTemplate() {
        SlurmJobTemplate template = new SlurmJobTemplate("native", "linux");
        template.setPartition("compute");
        template.setCurrentWorkingDirectory("/tmp/jenkins");
        return template;
    }

    private static String buildScript(SlurmJobTemplate template) {
        SlurmJobBuilder builder = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET);
        JobDescMsg job = builder.build();
        return job.getScript();
    }

    @Nested
    class CloudLaunchDefaultTest {

        @Test
        void templateWithoutModeUsesCloudVmocs() {
            SlurmCloud cloud = cloudWithVmocs();
            SlurmJobTemplate template = baseTemplate();

            String script = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET, cloud)
                    .build()
                    .getScript();

            assertTrue(script.contains("--vm-image=base-ubuntu"));
            assertTrue(script.contains("/opt/guest/java"));
            assertFalse(script.contains(SECRET));
            assertEquals("/tmp/jenkins", SlurmJobBuilder.remoteFilesystem(cloud, template, AGENT_NAME));
        }

        @Test
        void explicitNativeTemplateIgnoresCloudVmocs() {
            SlurmCloud cloud = cloudWithVmocs();
            SlurmJobTemplate template = baseTemplate();
            template.setLaunchMode("NATIVE");
            AgentLaunchConfig agent = new AgentLaunchConfig();
            agent.setJarPath("/opt/jenkins/agent.jar");
            template.setAgent(agent);

            String script = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET, cloud)
                    .build()
                    .getScript();

            assertTrue(script.contains("'/opt/jenkins/agent.jar'"));
            assertFalse(script.contains("--vm-image="));
        }

        @Test
        void legacyPyxisTemplateKeepsPyxisWhenCloudDefaultsToVmocs() {
            SlurmCloud cloud = cloudWithVmocs();
            SlurmJobTemplate template = baseTemplate();
            PyxisConfig pyxis = new PyxisConfig();
            pyxis.setContainerImage("/images/agent.sqsh");
            template.setPyxis(pyxis);

            String script = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET, cloud)
                    .build()
                    .getScript();

            assertTrue(script.contains("--container-image=/images/agent.sqsh"));
            assertFalse(script.contains("--vm-image="));
        }

        @Test
        void templateVmocsOverridesImageAndInheritsCloudJava() {
            SlurmCloud cloud = cloudWithVmocs();
            SlurmJobTemplate template = baseTemplate();
            template.setLaunchMode("VMOCS");
            VmocsConfig vmocs = new VmocsConfig();
            vmocs.setVmImage("gpu-guest");
            template.setVmocs(vmocs);

            String script = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET, cloud)
                    .build()
                    .getScript();

            assertTrue(script.contains("--vm-image=gpu-guest"));
            assertTrue(script.contains("/opt/guest/java"));
        }

        @Test
        void cloudInboundJnlpOmitsWebSocketForEveryGeneratedMode() {
            SlurmCloud cloud = cloudWithVmocs();
            cloud.setAgentConnection("JNLP");

            SlurmJobTemplate vmocsTemplate = baseTemplate();
            String vmocsScript = new SlurmJobBuilder(vmocsTemplate, AGENT_NAME, JENKINS_URL, SECRET, cloud)
                    .build()
                    .getScript();
            assertFalse(vmocsScript.contains("-webSocket"));
            assertTrue(vmocsScript.contains("-workDir"));

            cloud.setLaunchMode("PYXIS");
            PyxisConfig pyxis = new PyxisConfig();
            pyxis.setContainerImage("/images/agent.sqsh");
            cloud.setPyxis(pyxis);
            cloud.setVmocs(null);
            String pyxisScript = new SlurmJobBuilder(baseTemplate(), AGENT_NAME, JENKINS_URL, SECRET, cloud)
                    .build()
                    .getScript();
            assertTrue(pyxisScript.contains("--container-image=/images/agent.sqsh"));
            assertFalse(pyxisScript.contains("-webSocket"));

            cloud.setLaunchMode("NATIVE");
            AgentLaunchConfig agent = new AgentLaunchConfig();
            agent.setJarPath("/opt/jenkins/agent.jar");
            cloud.setAgent(agent);
            cloud.setPyxis(null);
            String nativeScript = new SlurmJobBuilder(baseTemplate(), AGENT_NAME, JENKINS_URL, SECRET, cloud)
                    .build()
                    .getScript();
            assertTrue(nativeScript.contains("'/opt/jenkins/agent.jar'"));
            assertFalse(nativeScript.contains("-webSocket"));
        }

        @Test
        void templateWebSocketOverridesCloudInboundJnlp() {
            SlurmCloud cloud = cloudWithVmocs();
            cloud.setAgentConnection("JNLP");
            SlurmJobTemplate template = baseTemplate();
            template.setAgentConnection("WEBSOCKET");

            String script = new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET, cloud)
                    .build()
                    .getScript();

            assertTrue(script.contains("-webSocket"));
        }

        @Test
        void templateInboundJnlpOverridesDefaultWebSocket() {
            SlurmJobTemplate template = baseTemplate();
            template.setLaunchMode("NATIVE");
            AgentLaunchConfig agent = new AgentLaunchConfig();
            agent.setJarPath("/opt/jenkins/agent.jar");
            template.setAgent(agent);
            template.setAgentConnection("JNLP");

            String script = buildScript(template);

            assertTrue(script.contains("'/opt/jenkins/agent.jar'"));
            assertFalse(script.contains("-webSocket"));
        }

        @Test
        void customScriptIsNotRewritten() {
            SlurmJobTemplate template = baseTemplate();
            template.setScript("#!/bin/bash\necho custom-launcher\n");
            template.setAgentConnection("JNLP");

            assertEquals("#!/bin/bash\necho custom-launcher\n", buildScript(template));
        }

        private static SlurmCloud cloudWithVmocs() {
            SlurmCloud cloud = new SlurmCloud("test", "http://localhost:6820", null, "general", 1, 5);
            cloud.setLaunchMode("VMOCS");
            VmocsConfig vmocs = new VmocsConfig();
            vmocs.setVmImage("base-ubuntu");
            vmocs.setJavaPath("/opt/guest/java");
            cloud.setVmocs(vmocs);
            return cloud;
        }
    }

    private static List<String> buildEnvironment(SlurmJobTemplate template) {
        template.setScript("#!/bin/bash\ntrue\n");
        return new SlurmJobBuilder(template, AGENT_NAME, JENKINS_URL, SECRET)
                .build()
                .getEnvironment();
    }
}
