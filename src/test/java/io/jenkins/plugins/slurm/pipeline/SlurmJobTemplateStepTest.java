package io.jenkins.plugins.slurm.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.slurm.PyxisConfig;
import io.jenkins.plugins.slurm.SlurmCloud;
import io.jenkins.plugins.slurm.SlurmJobBuilder;
import io.jenkins.plugins.slurm.SlurmJobTemplate;
import io.jenkins.plugins.slurm.VmocsConfig;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SlurmJobTemplateStep} focusing on JSON configuration.
 */
public class SlurmJobTemplateStepTest {

    private SlurmCloud createTestCloud() {
        return new SlurmCloud("test", "http://localhost:6820", null, "general", 10, 60);
    }

    private SlurmCloud cloudWithMinimum(int minutes) {
        SlurmJobTemplate parent = new SlurmJobTemplate();
        parent.setName("parent");
        parent.setTimeLimit(720);
        parent.setTimeMinimum(minutes);
        SlurmCloud cloud = createTestCloud();
        cloud.setJobTemplates(java.util.Collections.singletonList(parent));
        return cloud;
    }

    private static io.jenkins.plugins.slurm.client.model.JobDescMsg jobFor(SlurmJobTemplate template) {
        template.setScript("#!/bin/bash\ntrue\n");
        return new SlurmJobBuilder(template, "time-min-agent", "http://jenkins:8080/jenkins/", "secret").build();
    }

    @Test
    public void testBasicTemplate() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setPartition("gpu");
        step.setCpus(16);
        step.setMemory("32G");
        step.setTime("02:00:00");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNotNull(template);
        assertEquals("gpu", template.getPartition());
        assertEquals(Integer.valueOf(16), template.getCpusPerTask());
    }

    @Test
    public void testTimeMinimumProperty() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setTime("720");
        step.setTimeMinimum("60");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertEquals(Integer.valueOf(720), template.getTimeLimit());
        assertEquals(Integer.valueOf(60), template.getTimeMinimum());
    }

    @Test
    public void testTimeMinimumPropertyAcceptsClockFormat() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setTime("12:00:00");
        step.setTimeMinimum("1:00:00");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertEquals(Integer.valueOf(720), template.getTimeLimit());
        assertEquals(Integer.valueOf(60), template.getTimeMinimum());
    }

    @Test
    public void testTimeMinimumAboveTimeLimitThrows() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setTime("60");
        step.setTimeMinimum("90");

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> step.buildJobTemplate(createTestCloud()));
        assertTrue(error.getMessage().contains("Minimum time limit"));
    }

    @Test
    public void testJsonTimeMinimum() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson(
                "{\"job\": {\"partition\": \"gpu\", \"time_limit\": 720, \"time_minimum\": 60, \"cpus_per_task\": 1}}");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertEquals(Integer.valueOf(720), template.getTimeLimit());
        assertEquals(Integer.valueOf(60), template.getTimeMinimum());
    }

    @Test
    public void testJsonTimeMinimumObjectForm() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson("{\"job\": {\"time_limit\": 720, \"time_minimum\": {\"set\": true, \"number\": 45}}}");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertEquals(Integer.valueOf(45), template.getTimeMinimum());
    }

    @Test
    public void testTimeMinimumPropertyOverridesJson() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson("{\"job\": {\"time_limit\": 720, \"time_minimum\": 30}}");
        step.setTimeMinimum("90");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertEquals(Integer.valueOf(90), template.getTimeMinimum());
    }

    @Test
    public void testJsonTimeMinimumZeroIsOmitted() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson("{\"job\": {\"time_limit\": 60, \"time_minimum\": 0}}");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertEquals(Integer.valueOf(0), template.getTimeMinimum());
        assertNull(jobFor(template).getTimeMinimum());
    }

    @Test
    public void disabledRestMinimum_mustStayUnset() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson("{\"job\": {\"time_limit\": 720, \"time_minimum\": {\"set\": false, \"number\": 60}}}");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNull(template.getTimeMinimum());
        assertNull(jobFor(template).getTimeMinimum());
    }

    @Test
    public void zeroJsonMinimum_mustClearInheritedMinimum() {
        SlurmCloud cloud = cloudWithMinimum(60);
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setInheritFrom("parent");
        step.setJson("{\"job\": {\"time_limit\": 720, \"time_minimum\": 0}}");

        SlurmJobTemplate template = step.buildJobTemplate(cloud);

        assertEquals(Integer.valueOf(0), template.getTimeMinimum());
        assertNull(jobFor(template).getTimeMinimum());
    }

    @Test
    public void zeroPipelineMinimum_mustClearInheritedMinimum() {
        SlurmCloud cloud = cloudWithMinimum(60);
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setInheritFrom("parent");
        step.setTime("720");
        step.setTimeMinimum("0");

        SlurmJobTemplate template = step.buildJobTemplate(cloud);

        assertEquals(Integer.valueOf(0), template.getTimeMinimum());
        assertNull(jobFor(template).getTimeMinimum());
    }

    @Test
    public void testJsonConfiguration() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        String json =
                "{\"job\": {\"partition\": \"gpu\", \"cpus_per_task\": 16, \"memory_per_node\": 32768, \"time_limit\": 120, \"tres_per_job\": \"gres/gpu:gfx1030:1\"}}";
        step.setJson(json);

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNotNull(template);
        assertEquals("gpu", template.getPartition());
        assertEquals(Integer.valueOf(16), template.getCpusPerTask());
        assertEquals(Long.valueOf(32768), template.getMemoryPerNode());
    }

    @Test
    public void testJsonWithNativeAgent() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        String json =
                "{\"job\": {\"partition\": \"compute\"}, \"agent\": {\"java_path\": \"/opt/java/bin/java\", \"jar_path\": \"/opt/jenkins/agent.jar\"}}";
        step.setJson(json);

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNotNull(template.getAgent());
        assertEquals("/opt/java/bin/java", template.getAgent().getJavaPath());
        assertEquals("/opt/jenkins/agent.jar", template.getAgent().getJarPath());
    }

    @Test
    public void testNativeAgentPropertiesOverrideJson() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        String json = "{\"job\": {\"partition\": \"compute\"}, \"agent\": {\"jar_path\": \"/old/agent.jar\"}}";
        step.setJson(json);
        step.setJarPath("/opt/jenkins/agent.jar");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertEquals("/opt/jenkins/agent.jar", template.getAgent().getJarPath());
    }

    @Test
    public void testJsonWithContainers() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        String json =
                "{\"job\": {\"partition\": \"gpu\", \"cpus_per_task\": 8}, \"pyxis\": {\"container_image\": \"nvcr.io/nvidia/pytorch:latest\", \"container_mounts\": \"/data:/data\", \"container_workdir\": \"/workspace\", \"container_mount_home\": true}}";
        step.setJson(json);

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNotNull(template);
        assertEquals("gpu", template.getPartition());
        assertEquals(Integer.valueOf(8), template.getCpusPerTask());
        assertNotNull(template.getPyxis());
        assertEquals("nvcr.io/nvidia/pytorch:latest", template.getPyxis().getContainerImage());
    }

    @Test
    public void testPropertiesOverrideJson() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();

        // Set JSON configuration
        String json = "{\"job\": {\"partition\": \"gpu\", \"cpus_per_task\": 8, \"memory_per_node\": 16384}}";
        step.setJson(json);

        // Set properties that should override JSON
        step.setCpus(16); // overrides JSON value of 8
        step.setPartition("cpu"); // overrides JSON value of "gpu"

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNotNull(template);
        assertEquals("cpu", template.getPartition());
        assertEquals(Integer.valueOf(16), template.getCpusPerTask());
    }

    @Test
    public void testAdvancedJsonFields() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        String json =
                "{\"job\": {\"account\": \"project123\", \"qos\": \"high\", \"reservation\": \"gpu_res\", \"constraints\": \"volta\", \"minimum_nodes\": 2, \"tasks\": 4}}";
        step.setJson(json);

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNotNull(template);
        assertEquals("project123", template.getAccount());
        assertEquals("high", template.getQos());
        assertEquals("gpu_res", template.getReservation());
        assertEquals("volta", template.getConstraints());
        assertEquals(Integer.valueOf(4), template.getTasks());
    }

    @Test
    public void testEmptyJson() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson("");
        step.setCpus(4);

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNotNull(template);
        assertEquals(Integer.valueOf(4), template.getCpusPerTask());
    }

    @Test
    public void testNullJson() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson(null);
        step.setCpus(4);

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertNotNull(template);
        assertEquals(Integer.valueOf(4), template.getCpusPerTask());
    }

    @Test
    public void testInvalidJsonThrows() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson("{invalid json");

        assertThrows(IllegalArgumentException.class, () -> step.buildJobTemplate(createTestCloud()));
    }

    @Test
    public void testJsonMissingJobKeyThrows() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        // Flat format without the required "job" wrapper key
        step.setJson("{\"partition\": \"gpu\", \"cpus_per_task\": 8}");

        assertThrows(IllegalArgumentException.class, () -> step.buildJobTemplate(createTestCloud()));
    }

    @Test
    public void testJsonWithVmocs() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson(
                "{\"job\": {\"partition\": \"vm\", \"cpus_per_task\": 2, \"environment\": [\"BUILD_TAG=vm-smoke\"]}, "
                        + "\"vmocs\": {\"vmImage\": \"base-ubuntu\", \"workDir\": \"/var/lib/jenkins-guest\", "
                        + "\"forwardEnv\": \"BUILD_TAG\"}}");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertTrue(template.isVmocsLaunch());
        assertNotNull(template.getVmocs());
        assertEquals("base-ubuntu", template.getVmocs().getVmImage());
        assertEquals("/var/lib/jenkins-guest", template.getVmocs().getWorkDir());
        String script = new SlurmJobBuilder(template, "vm-agent", "http://jenkins:8080/jenkins/", "top-secret")
                .build()
                .getScript();
        assertTrue(script.contains("--vm-forward-env=BUILD_TAG"));
        assertFalse(script.contains("top-secret"));
        assertFalse(script.contains("http://jenkins:8080/jenkins/"));
    }

    @Test
    public void testJsonRejectsCombinedLaunchModes() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setJson("{\"job\": {\"partition\": \"vm\"}, \"pyxis\": {\"container_image\": \"/images/agent.sqsh\"}, "
                + "\"vmocs\": {\"vm_image\": \"base-ubuntu\"}}");

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> step.buildJobTemplate(createTestCloud()));
        assertTrue(error.getMessage().contains("one launch mode"));
    }

    @Test
    public void testPropertiesRejectCombinedLaunchModes() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setPartition("vm");
        step.setVmImage("base-ubuntu");
        PyxisConfig pyxis = new PyxisConfig();
        pyxis.setContainerImage("/images/agent.sqsh");
        step.setPyxis(pyxis);

        assertThrows(IllegalArgumentException.class, () -> step.buildJobTemplate(createTestCloud()));
    }

    @Test
    public void testVmocsProperties() {
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setPartition("vm");
        step.setVmImage("base-ubuntu");
        step.setVmJavaPath("/usr/bin/java");
        step.setVmWorkDir("/var/lib/jenkins-guest");

        SlurmJobTemplate template = step.buildJobTemplate(createTestCloud());

        assertTrue(template.isVmocsLaunch());
        VmocsConfig vmocs = template.getVmocs();
        assertNotNull(vmocs);
        assertEquals("base-ubuntu", vmocs.getVmImage());
        assertEquals("/usr/bin/java", vmocs.getJavaPath());
        assertEquals("/var/lib/jenkins-guest", vmocs.getWorkDir());
    }

    @Test
    public void testInheritFrom() {
        // Create a parent template
        SlurmJobTemplate parentTemplate = new SlurmJobTemplate();
        parentTemplate.setName("parent");
        parentTemplate.setPartition("gpu");
        parentTemplate.setCpusPerTask(8);

        // Create a cloud with this template
        SlurmCloud cloud = createTestCloud();
        cloud.setJobTemplates(java.util.Collections.singletonList(parentTemplate));

        // Create a step that inherits from parent
        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setInheritFrom("parent");
        step.setCpus(16); // Override parent's cpus

        SlurmJobTemplate template = step.buildJobTemplate(cloud);

        assertNotNull(template);
        assertEquals("gpu", template.getPartition()); // Inherited
        assertEquals(Integer.valueOf(16), template.getCpusPerTask()); // Overridden
    }

    @Test
    void inheritFrom_copiesTheSavedTemplate_soTheSavedOneIsUntouched() {
        SlurmJobTemplate parent = new SlurmJobTemplate();
        parent.setName("parent");
        parent.setPartition("gpu");
        parent.setCpusPerTask(8);
        int savedCap = parent.getInstanceCap();
        SlurmCloud cloud = createTestCloud();
        cloud.setJobTemplates(java.util.Collections.singletonList(parent));

        SlurmJobTemplateStep step = new SlurmJobTemplateStep();
        step.setInheritFrom("parent");
        step.setCpus(16);

        SlurmJobTemplate template = step.buildJobTemplate(cloud);

        assertFalse(template == parent, "the step must work on a copy");
        assertFalse(
                parent.getId().equals(template.getId()),
                "removing the step's temporary template must not remove the saved one");
        assertEquals(Integer.valueOf(8), parent.getCpusPerTask(), "saved template keeps its cpus");
        assertEquals(savedCap, parent.getInstanceCap(), "the step's instance cap must not reach the saved template");
        assertEquals(Integer.valueOf(16), template.getCpusPerTask());
        assertEquals("gpu", template.getPartition());
        assertFalse(template.isPipelineDefined(), "the step execution marks pipeline templates, not buildJobTemplate");
        assertNotNull(cloud.getTemplateById(parent.getId()));
    }
}
