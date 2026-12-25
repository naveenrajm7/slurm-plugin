package io.jenkins.plugins.slurm.pipeline;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Label;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.slurm.PyxisConfig;
import io.jenkins.plugins.slurm.SlurmCloud;
import io.jenkins.plugins.slurm.VmocsConfig;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import org.apache.commons.lang.StringUtils;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.pipeline.modeldefinition.agent.DeclarativeAgentDescriptor;
import org.jenkinsci.plugins.pipeline.modeldefinition.agent.RetryableDeclarativeAgent;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * Declarative Pipeline agent for Slurm.
 *
 * Supports two modes:
 * 1. Property-based configuration (for simple use cases)
 * 2. JSON configuration using Slurm REST API format
 *
 * Example 1: Property-based (simple fields)
 * <pre>
 * agent {
 *   slurm {
 *     cloud 'my-slurm-cluster'
 *     partition 'gpu'
 *     cpus 16
 *     memory '32G'
 *     time '720'
 *     timeMinimum '60'
 *   }
 * }
 * </pre>
 *
 * Example 2: JSON using REST API format (full control)
 * <pre>
 * agent {
 *   slurm {
 *     cloud 'my-slurm-cluster'
 *     json '''
 *       {
 *         "job": {
 *           "partition": "gpu",
 *           "time_limit": 720,
 *           "time_minimum": 60,
 *           "cpus_per_task": 16,
 *           "memory_per_node": {"set": true, "number": 32768},
 *           "tres_per_job": "gres/gpu:gfx1030:1",
 *           "required_nodes": ["node1", "node2"],
 *           "excluded_nodes": ["node3"],
 *           "constraints": "avx2"
 *         },
 *         "pyxis": {
 *           "containerImage": "/path/to/image.sqsh",
 *           "containerMountHome": true,
 *           "containerWritable": false,
 *           "containerRemap": true
 *         }
 *       }
 *     '''
 *   }
 * }
 * </pre>
 *
 * The JSON format matches Slurm REST API job_desc_msg structure,
 * allowing users to copy configurations from working REST API calls.
 */
public class SlurmDeclarativeAgent extends RetryableDeclarativeAgent<SlurmDeclarativeAgent> {

    private static final Logger LOGGER = Logger.getLogger(SlurmDeclarativeAgent.class.getName());

    // Cloud and label configuration
    @CheckForNull
    private String cloud;

    @CheckForNull
    private String label;

    /**
     * Unique label generated per declarative agent invocation.
     * Stable across getLabel()/getAsArgs() calls within one pipeline execution.
     * Ensures concurrent builds each get their own dedicated agent (no sharing).
     */
    @CheckForNull
    private String uniqueLabel;

    @CheckForNull
    private String customWorkspace;

    @CheckForNull
    private String inheritFrom; // Inherit from existing template

    // JSON configuration (alternative to property-based)
    @CheckForNull
    private String json;

    @CheckForNull
    private String jsonFile; // Path to JSON file in SCM

    // Core Slurm job submission fields
    @CheckForNull
    private String partition;

    @CheckForNull
    private String workingDir;

    @CheckForNull
    private Integer cpus; // Maps to cpus_per_task

    @CheckForNull
    private String memory; // Memory (e.g., "32G", "4096M") - maps to memory_per_node

    @CheckForNull
    private String time; // Time limit (e.g., "02:00:00", "120") - maps to time_limit

    @CheckForNull
    private String timeMinimum; // Minimum time limit (same formats as time) - maps to time_minimum

    @CheckForNull
    private String gres; // Generic resources (e.g., "gpu:gfx1030:1") - maps to tres_per_job

    @CheckForNull
    private String account; // Slurm account

    @CheckForNull
    private String qos; // Quality of Service

    @CheckForNull
    private String reservation; // Reservation name

    @CheckForNull
    private String clusters; // Federation clusters: "all" or a comma-separated list

    @CheckForNull
    private String constraints; // Required features

    @CheckForNull
    private String prefer; // Preferred features

    // Resource allocation
    @CheckForNull
    private String nodes; // Node count (e.g., "1", "1-4:2")

    @CheckForNull
    private Integer tasks; // Number of tasks

    @CheckForNull
    private Integer tasksPerNode; // Tasks per node

    @CheckForNull
    private Integer ntasksPerTres; // Tasks per TRES (e.g., per GPU)

    // Container support (Pyxis/Enroot)
    @CheckForNull
    private String containerImage; // Container image path or URI

    @CheckForNull
    private String containerMounts; // Mount specifications

    @CheckForNull
    private Boolean containerMountHome; // Mount home directory

    @CheckForNull
    private String containerWorkdir; // Working directory in container

    // Disposable VMoCS guest. Selecting these fields is mutually exclusive with native and Pyxis.
    @CheckForNull
    private String vmImage;

    @CheckForNull
    private String vmJavaPath;

    @CheckForNull
    private String vmJarPath;

    @CheckForNull
    private String vmWorkDir;

    @CheckForNull
    private String vmForwardEnv;

    // Native agent launch (without Pyxis)
    @CheckForNull
    private String javaPath;

    @CheckForNull
    private String jarPath;

    private boolean downloadJar;

    @CheckForNull
    private String setupScript;

    // I/O redirection
    @CheckForNull
    private String standardOutput; // Path to stdout

    @CheckForNull
    private String standardError; // Path to stderr

    // Agent configuration
    private int idleMinutes = 0; // Idle timeout in minutes (default: 0 = terminate immediately after build)

    private boolean runOnce = true; // Terminate after one build

    private boolean keepJobOnFailure = false; // Keep Slurm job on failure for debugging

    @DataBoundConstructor
    public SlurmDeclarativeAgent() {}

    // ====================
    // Cloud and Label
    // ====================

    @CheckForNull
    public String getCloud() {
        return cloud;
    }

    @DataBoundSetter
    public void setCloud(String cloud) {
        this.cloud = Util.fixEmpty(cloud);
    }

    /**
     * Returns a stable unique label for this declarative agent invocation.
     * Appends a nanoTime hex suffix to the user-specified label so that two
     * concurrent builds with the same label never compete for the same agent.
     * The value is generated once and cached so getLabel() and getAsArgs()
     * always agree on the same label.
     */
    @CheckForNull
    public String getLabel() {
        if (label == null) {
            return null;
        }
        if (uniqueLabel == null) {
            uniqueLabel = label + "-" + Long.toHexString(System.nanoTime());
        }
        return uniqueLabel;
    }

    public String getLabelExpression() {
        return label != null
                ? Label.parse(label).stream().map(Objects::toString).sorted().collect(Collectors.joining(" && "))
                : null;
    }

    @DataBoundSetter
    public void setLabel(String label) {
        this.label = Util.fixEmpty(label);
    }

    @CheckForNull
    public String getCustomWorkspace() {
        return customWorkspace;
    }

    @DataBoundSetter
    public void setCustomWorkspace(String customWorkspace) {
        this.customWorkspace = customWorkspace;
    }

    @CheckForNull
    public String getInheritFrom() {
        return inheritFrom;
    }

    @DataBoundSetter
    public void setInheritFrom(String inheritFrom) {
        this.inheritFrom = Util.fixEmpty(inheritFrom);
    }

    // ====================
    // JSON Configuration
    // ====================

    @CheckForNull
    public String getJson() {
        return json;
    }

    @DataBoundSetter
    public void setJson(String json) {
        this.json = Util.fixEmpty(json);
    }

    @CheckForNull
    public String getJsonFile() {
        return jsonFile;
    }

    @DataBoundSetter
    public void setJsonFile(String jsonFile) {
        this.jsonFile = Util.fixEmpty(jsonFile);
    }

    /**
     * Checks if this agent has SCM context (i.e., running in a job with SCM checkout).
     * Used to determine if we can read JSON files from the workspace.
     */
    public boolean hasScmContext(Object script) {
        try {
            if (script instanceof org.jenkinsci.plugins.workflow.cps.CpsScript) {
                org.jenkinsci.plugins.workflow.cps.CpsScript cpsScript =
                        (org.jenkinsci.plugins.workflow.cps.CpsScript) script;
                return cpsScript.getBinding().hasVariable("scm");
            }
        } catch (Exception e) {
            LOGGER.fine("Could not determine SCM context: " + e.getMessage());
        }
        return false;
    }

    // ====================
    // Core Slurm Fields
    // ====================

    @CheckForNull
    public String getPartition() {
        return partition;
    }

    @DataBoundSetter
    public void setPartition(String partition) {
        this.partition = Util.fixEmpty(partition);
    }

    @CheckForNull
    public String getWorkingDir() {
        return workingDir;
    }

    @DataBoundSetter
    public void setWorkingDir(String workingDir) {
        this.workingDir = Util.fixEmpty(workingDir);
    }

    @CheckForNull
    public Integer getCpus() {
        return cpus;
    }

    @DataBoundSetter
    public void setCpus(Integer cpus) {
        this.cpus = cpus;
    }

    @CheckForNull
    public String getMemory() {
        return memory;
    }

    @DataBoundSetter
    public void setMemory(String memory) {
        this.memory = Util.fixEmpty(memory);
    }

    @CheckForNull
    public String getTime() {
        return time;
    }

    @DataBoundSetter
    public void setTime(String time) {
        this.time = Util.fixEmpty(time);
    }

    @CheckForNull
    public String getTimeMinimum() {
        return timeMinimum;
    }

    @DataBoundSetter
    public void setTimeMinimum(String timeMinimum) {
        this.timeMinimum = Util.fixEmpty(timeMinimum);
    }

    @CheckForNull
    public String getGres() {
        return gres;
    }

    @DataBoundSetter
    public void setGres(String gres) {
        this.gres = Util.fixEmpty(gres);
    }

    @CheckForNull
    public String getAccount() {
        return account;
    }

    @DataBoundSetter
    public void setAccount(String account) {
        this.account = Util.fixEmpty(account);
    }

    @CheckForNull
    public String getQos() {
        return qos;
    }

    @DataBoundSetter
    public void setQos(String qos) {
        this.qos = Util.fixEmpty(qos);
    }

    @CheckForNull
    public String getReservation() {
        return reservation;
    }

    @DataBoundSetter
    public void setReservation(String reservation) {
        this.reservation = Util.fixEmpty(reservation);
    }

    @CheckForNull
    public String getClusters() {
        return clusters;
    }

    @DataBoundSetter
    public void setClusters(String clusters) {
        this.clusters = Util.fixEmptyAndTrim(clusters);
    }

    @CheckForNull
    public String getConstraints() {
        return constraints;
    }

    @DataBoundSetter
    public void setConstraints(String constraints) {
        this.constraints = Util.fixEmpty(constraints);
    }

    @CheckForNull
    public String getPrefer() {
        return prefer;
    }

    @DataBoundSetter
    public void setPrefer(String prefer) {
        this.prefer = Util.fixEmpty(prefer);
    }

    // ====================
    // Resource Allocation
    // ====================

    @CheckForNull
    public String getNodes() {
        return nodes;
    }

    @DataBoundSetter
    public void setNodes(String nodes) {
        this.nodes = Util.fixEmpty(nodes);
    }

    @CheckForNull
    public Integer getTasks() {
        return tasks;
    }

    @DataBoundSetter
    public void setTasks(Integer tasks) {
        this.tasks = tasks;
    }

    @CheckForNull
    public Integer getTasksPerNode() {
        return tasksPerNode;
    }

    @DataBoundSetter
    public void setTasksPerNode(Integer tasksPerNode) {
        this.tasksPerNode = tasksPerNode;
    }

    @CheckForNull
    public Integer getNtasksPerTres() {
        return ntasksPerTres;
    }

    @DataBoundSetter
    public void setNtasksPerTres(Integer ntasksPerTres) {
        this.ntasksPerTres = ntasksPerTres;
    }

    // ====================
    // Container Support
    // ====================

    @CheckForNull
    public String getContainerImage() {
        return containerImage;
    }

    @DataBoundSetter
    public void setContainerImage(String containerImage) {
        this.containerImage = Util.fixEmpty(containerImage);
    }

    @CheckForNull
    public String getContainerMounts() {
        return containerMounts;
    }

    @DataBoundSetter
    public void setContainerMounts(String containerMounts) {
        this.containerMounts = Util.fixEmpty(containerMounts);
    }

    @CheckForNull
    public Boolean getContainerMountHome() {
        return containerMountHome;
    }

    @DataBoundSetter
    public void setContainerMountHome(Boolean containerMountHome) {
        this.containerMountHome = containerMountHome;
    }

    @CheckForNull
    public String getContainerWorkdir() {
        return containerWorkdir;
    }

    @DataBoundSetter
    public void setContainerWorkdir(String containerWorkdir) {
        this.containerWorkdir = Util.fixEmpty(containerWorkdir);
    }

    // ====================
    // VMoCS guest launch
    // ====================

    @CheckForNull
    public String getVmImage() {
        return vmImage;
    }

    @DataBoundSetter
    public void setVmImage(String vmImage) {
        this.vmImage = Util.fixEmpty(vmImage);
    }

    @CheckForNull
    public String getVmJavaPath() {
        return vmJavaPath;
    }

    @DataBoundSetter
    public void setVmJavaPath(String vmJavaPath) {
        this.vmJavaPath = Util.fixEmpty(vmJavaPath);
    }

    @CheckForNull
    public String getVmJarPath() {
        return vmJarPath;
    }

    @DataBoundSetter
    public void setVmJarPath(String vmJarPath) {
        this.vmJarPath = Util.fixEmpty(vmJarPath);
    }

    @CheckForNull
    public String getVmWorkDir() {
        return vmWorkDir;
    }

    @DataBoundSetter
    public void setVmWorkDir(String vmWorkDir) {
        this.vmWorkDir = Util.fixEmpty(vmWorkDir);
    }

    @CheckForNull
    public String getVmForwardEnv() {
        return vmForwardEnv;
    }

    @DataBoundSetter
    public void setVmForwardEnv(String vmForwardEnv) {
        this.vmForwardEnv = Util.fixEmpty(vmForwardEnv);
    }

    // ====================
    // Native Agent Launch
    // ====================

    @CheckForNull
    public String getJavaPath() {
        return javaPath;
    }

    @DataBoundSetter
    public void setJavaPath(String javaPath) {
        this.javaPath = Util.fixEmpty(javaPath);
    }

    @CheckForNull
    public String getJarPath() {
        return jarPath;
    }

    @DataBoundSetter
    public void setJarPath(String jarPath) {
        this.jarPath = Util.fixEmpty(jarPath);
    }

    public boolean isDownloadJar() {
        return downloadJar;
    }

    @DataBoundSetter
    public void setDownloadJar(boolean downloadJar) {
        this.downloadJar = downloadJar;
    }

    @CheckForNull
    public String getSetupScript() {
        return setupScript;
    }

    @DataBoundSetter
    public void setSetupScript(String setupScript) {
        this.setupScript = Util.fixEmpty(setupScript);
    }

    // ====================
    // I/O Redirection
    // ====================

    @CheckForNull
    public String getStandardOutput() {
        return standardOutput;
    }

    @DataBoundSetter
    public void setStandardOutput(String standardOutput) {
        this.standardOutput = Util.fixEmpty(standardOutput);
    }

    @CheckForNull
    public String getStandardError() {
        return standardError;
    }

    @DataBoundSetter
    public void setStandardError(String standardError) {
        this.standardError = Util.fixEmpty(standardError);
    }

    // ====================
    // Agent Configuration
    // ====================

    public int getIdleMinutes() {
        return idleMinutes;
    }

    @DataBoundSetter
    public void setIdleMinutes(int idleMinutes) {
        this.idleMinutes = idleMinutes;
    }

    public boolean isRunOnce() {
        return runOnce;
    }

    @DataBoundSetter
    public void setRunOnce(boolean runOnce) {
        this.runOnce = runOnce;
    }

    public boolean isKeepJobOnFailure() {
        return keepJobOnFailure;
    }

    @DataBoundSetter
    public void setKeepJobOnFailure(boolean keepJobOnFailure) {
        this.keepJobOnFailure = keepJobOnFailure;
    }

    // ====================
    // Conversion to Arguments Map
    // ====================

    /**
     * Convert this declarative agent configuration to arguments map
     * for the SlurmJobTemplateStep.
     */
    public Map<String, Object> getAsArgs() {
        Map<String, Object> argMap = new TreeMap<>();

        if (!StringUtils.isEmpty(cloud)) {
            argMap.put("cloud", cloud);
        }
        if (label != null) {
            // Use the unique per-invocation label (same value as getLabel())
            argMap.put("label", getLabel());
        }
        if (!StringUtils.isEmpty(inheritFrom)) {
            argMap.put("inheritFrom", inheritFrom);
        }

        if (!StringUtils.isEmpty(clusters)) {
            argMap.put("clusters", clusters);
        }

        // JSON configuration takes precedence. timeMinimum and clusters still apply so a
        // Jenkinsfile can set --time-min or --clusters next to a job JSON document.
        if (!StringUtils.isEmpty(json)) {
            argMap.put("json", json);
            if (!StringUtils.isEmpty(timeMinimum)) {
                argMap.put("timeMinimum", timeMinimum);
            }
            return argMap;
        }

        // Property-based configuration
        if (!StringUtils.isEmpty(partition)) {
            argMap.put("partition", partition);
        }
        if (!StringUtils.isEmpty(workingDir)) {
            argMap.put("workingDir", workingDir);
        }
        if (cpus != null) {
            argMap.put("cpus", cpus);
        }
        if (!StringUtils.isEmpty(memory)) {
            argMap.put("memory", memory);
        }
        if (!StringUtils.isEmpty(time)) {
            argMap.put("time", time);
        }
        if (!StringUtils.isEmpty(timeMinimum)) {
            argMap.put("timeMinimum", timeMinimum);
        }
        if (!StringUtils.isEmpty(gres)) {
            argMap.put("gres", gres);
        }
        if (!StringUtils.isEmpty(account)) {
            argMap.put("account", account);
        }
        if (!StringUtils.isEmpty(qos)) {
            argMap.put("qos", qos);
        }
        if (!StringUtils.isEmpty(reservation)) {
            argMap.put("reservation", reservation);
        }
        if (!StringUtils.isEmpty(constraints)) {
            argMap.put("constraints", constraints);
        }
        if (!StringUtils.isEmpty(prefer)) {
            argMap.put("prefer", prefer);
        }
        if (!StringUtils.isEmpty(nodes)) {
            argMap.put("nodes", nodes);
        }
        if (tasks != null) {
            argMap.put("tasks", tasks);
        }
        if (tasksPerNode != null) {
            argMap.put("tasksPerNode", tasksPerNode);
        }
        if (ntasksPerTres != null) {
            argMap.put("ntasksPerTres", ntasksPerTres);
        }

        // Container configuration
        if (!StringUtils.isEmpty(containerImage)) {
            PyxisConfig pyxis = new PyxisConfig();
            pyxis.setContainerImage(containerImage);
            if (!StringUtils.isEmpty(containerMounts)) {
                pyxis.setContainerMounts(containerMounts);
            }
            if (containerMountHome != null) {
                pyxis.setContainerMountHome(containerMountHome);
            }
            if (!StringUtils.isEmpty(containerWorkdir)) {
                pyxis.setContainerWorkdir(containerWorkdir);
            }
            argMap.put("pyxis", pyxis);
        }

        if (!StringUtils.isEmpty(vmImage)
                || !StringUtils.isEmpty(vmJavaPath)
                || !StringUtils.isEmpty(vmJarPath)
                || !StringUtils.isEmpty(vmWorkDir)
                || !StringUtils.isEmpty(vmForwardEnv)) {
            VmocsConfig vmocs = new VmocsConfig();
            if (!StringUtils.isEmpty(vmImage)) {
                vmocs.setVmImage(vmImage);
            }
            if (!StringUtils.isEmpty(vmJavaPath)) {
                vmocs.setJavaPath(vmJavaPath);
            }
            if (!StringUtils.isEmpty(vmJarPath)) {
                vmocs.setJarPath(vmJarPath);
            }
            if (!StringUtils.isEmpty(vmWorkDir)) {
                vmocs.setWorkDir(vmWorkDir);
            }
            if (!StringUtils.isEmpty(vmForwardEnv)) {
                vmocs.setForwardEnv(vmForwardEnv);
            }
            argMap.put("vmocs", vmocs);
        }

        // Native agent launch (without Pyxis)
        if (!StringUtils.isEmpty(javaPath)) {
            argMap.put("javaPath", javaPath);
        }
        if (!StringUtils.isEmpty(jarPath)) {
            argMap.put("jarPath", jarPath);
        }
        if (downloadJar) {
            argMap.put("downloadJar", true);
        }
        if (!StringUtils.isEmpty(setupScript)) {
            argMap.put("setupScript", setupScript);
        }

        // I/O redirection
        if (!StringUtils.isEmpty(standardOutput)) {
            argMap.put("standardOutput", standardOutput);
        }
        if (!StringUtils.isEmpty(standardError)) {
            argMap.put("standardError", standardError);
        }

        // Agent configuration
        if (idleMinutes != 0) { // Only include if not default
            argMap.put("idleMinutes", idleMinutes);
        }
        argMap.put("runOnce", runOnce);
        argMap.put("keepJobOnFailure", keepJobOnFailure);

        return argMap;
    }

    @Extension(optional = true)
    @Symbol("slurm")
    public static class DescriptorImpl extends DeclarativeAgentDescriptor<SlurmDeclarativeAgent> {

        @NonNull
        @Override
        public String getDisplayName() {
            return "Slurm";
        }

        @SuppressWarnings("unused") // used by stapler/jelly
        public ListBoxModel doFillCloudItems() {
            ListBoxModel model = new ListBoxModel();
            model.add("", "");
            Jenkins jenkins = Jenkins.get();
            for (SlurmCloud cloud : jenkins.clouds.getAll(SlurmCloud.class)) {
                model.add(cloud.getDisplayName(), cloud.name);
            }
            return model;
        }

        @SuppressWarnings("unused") // used by stapler/jelly
        public ListBoxModel doFillInheritFromItems(@QueryParameter("cloud") String cloudName) {
            ListBoxModel model = new ListBoxModel();
            model.add("", "");

            if (!StringUtils.isEmpty(cloudName)) {
                Jenkins jenkins = Jenkins.get();
                for (SlurmCloud cloud : jenkins.clouds.getAll(SlurmCloud.class)) {
                    if (cloudName.equals(cloud.name)) {
                        if (cloud.getTemplates() != null) {
                            cloud.getTemplates().forEach(template -> model.add(template.getName(), template.getId()));
                        }
                        break;
                    }
                }
            }

            return model;
        }
    }
}
