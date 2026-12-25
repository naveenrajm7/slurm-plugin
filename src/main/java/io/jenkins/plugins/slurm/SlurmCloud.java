package io.jenkins.plugins.slurm;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.domains.DomainRequirement;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Descriptor;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.security.ACL;
import hudson.slaves.AbstractCloudImpl;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import io.jenkins.plugins.slurm.client.ApiException;
import io.jenkins.plugins.slurm.client.SlurmApiVersion;
import io.jenkins.plugins.slurm.client.SlurmClient;
import io.jenkins.plugins.slurm.client.SlurmJobStatus;
import io.jenkins.plugins.slurm.client.SlurmPingInfo;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.cloudstats.ProvisioningActivity;
import org.jenkinsci.plugins.cloudstats.TrackedPlannedNode;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/**
 * Slurm Cloud implementation for Jenkins.
 *
 * This class represents a Slurm cluster as a Jenkins cloud provider,
 * allowing Jenkins to dynamically provision build agents by communicating
 * with the Slurm REST API (slurmrestd) for job submission, monitoring, and cancellation.
 */
public class SlurmCloud extends AbstractCloudImpl {

    private static final Logger LOGGER = Logger.getLogger(SlurmCloud.class.getName());

    /**
     * Minimum idle window for {@code OnceRetentionStrategy} before the first build is assigned.
     * Prevents tearing down an agent (and orphaning its Slurm job) while {@code node('label')}
     * is still waiting to schedule.
     */
    static final int MIN_ONCE_RETENTION_IDLE_MINUTES = 5;

    /** Attempts to find a free agent name before giving up. */
    private static final int MAX_AGENT_NAME_ATTEMPTS = 1000;

    private final String slurmRestApiUrl;
    private final String credentialsId;
    private final String defaultPartition;
    private final int maxAgents;
    private final int agentTimeoutMinutes;
    private String jenkinsUrl; // Optional - if not set, will auto-detect

    /**
     * Slurm REST API version to use, as a path segment such as {@code v0.0.44}. Null means the
     * client picks the newest supported version the server answers on.
     */
    private String apiVersion;

    /**
     * Federation members that jobs may run on: {@code all} or a comma-separated list of names.
     * Null sends nothing, so Slurm applies its own default.
     */
    private String clusters;

    private List<SlurmJobTemplate> jobTemplates;
    private boolean usageRestricted = false;
    private AgentLaunchConfig agent;
    private PyxisConfig pyxis;
    private VmocsConfig vmocs;

    /**
     * Cloud-wide launch mode for templates that do not choose their own. Null means the mode is
     * inferred from whichever default block is configured.
     */
    private String launchMode;

    /**
     * How generated agents connect. Null means WebSocket, which is what every generated launcher
     * did before this field existed. {@code JNLP} omits {@code -webSocket}.
     */
    private String agentConnection;

    private SlurmGarbageCollection garbageCollection;

    /**
     * Distinguishes agent names generated in the same millisecond.
     * Not persisted: Jenkins may restore this cloud without running field initializers.
     */
    private transient AtomicLong agentNameSequence;

    /**
     * Serializes the exists-check and {@code addNode} so one name cannot replace another.
     * Not persisted: see {@link #agentNameSequence}.
     */
    private transient Object agentRegistrationLock;

    @DataBoundConstructor
    public SlurmCloud(
            String name,
            String slurmRestApiUrl,
            String credentialsId,
            String defaultPartition,
            int maxAgents,
            int agentTimeoutMinutes) {
        super(name, String.valueOf(maxAgents > 0 ? maxAgents : 10));
        this.slurmRestApiUrl =
                slurmRestApiUrl != null && !slurmRestApiUrl.trim().isEmpty()
                        ? slurmRestApiUrl
                        : "http://localhost:6820";
        this.credentialsId = credentialsId;
        this.defaultPartition = defaultPartition;
        this.maxAgents = maxAgents > 0 ? maxAgents : 10;
        this.agentTimeoutMinutes = agentTimeoutMinutes > 0 ? agentTimeoutMinutes : 60;
        this.jenkinsUrl = null; // Will be set via DataBoundSetter or auto-detected
        this.jobTemplates = new ArrayList<>();
    }

    // Getters for configuration values
    public String getSlurmRestApiUrl() {
        return slurmRestApiUrl;
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    public String getDefaultPartition() {
        return defaultPartition;
    }

    public int getMaxAgents() {
        return maxAgents;
    }

    public int getAgentTimeoutMinutes() {
        return agentTimeoutMinutes;
    }

    public String getJenkinsUrl() {
        return jenkinsUrl;
    }

    @DataBoundSetter
    public void setJenkinsUrl(String jenkinsUrl) {
        this.jenkinsUrl = jenkinsUrl;
    }

    /**
     * @return the configured REST API version path segment, or {@code null} for auto-detect
     */
    @CheckForNull
    public String getApiVersion() {
        return apiVersion;
    }

    /**
     * @param apiVersion a supported version such as {@code v0.0.44}; blank selects auto-detect
     * @throws IllegalArgumentException for a version this plugin does not support
     */
    @DataBoundSetter
    public void setApiVersion(@CheckForNull String apiVersion) {
        String trimmed = hudson.Util.fixEmptyAndTrim(apiVersion);
        if (trimmed != null && SlurmApiVersion.fromWireName(trimmed) == null) {
            throw new IllegalArgumentException("Unsupported Slurm REST API version '" + trimmed + "'. Supported: "
                    + SlurmApiVersion.supportedWireNames() + ", or leave empty to auto-detect.");
        }
        this.apiVersion = trimmed;
    }

    /**
     * The configured version as an enum. A saved value this plugin release no longer supports is
     * treated as auto-detect, so an old configuration still loads and connects.
     */
    @CheckForNull
    SlurmApiVersion getConfiguredApiVersion() {
        SlurmApiVersion version = SlurmApiVersion.fromWireName(apiVersion);
        if (version == null && apiVersion != null) {
            LOGGER.warning("Slurm cloud " + name + ": configured REST API version " + apiVersion
                    + " is not supported by this plugin release; auto-detecting instead");
        }
        return version;
    }

    /**
     * @return {@code all}, a comma-separated list of cluster names, or {@code null} when not set
     */
    @CheckForNull
    public String getClusters() {
        return clusters;
    }

    /**
     * @param clusters {@code all} or a comma-separated list of names; blank means not set
     * @throws IllegalArgumentException for a malformed name, or {@code all} mixed with names
     */
    @DataBoundSetter
    public void setClusters(@CheckForNull String clusters) {
        this.clusters = FederatedClusters.normalize(clusters);
    }

    /** Selected Federation radio on the cloud form: {@code NONE}, {@code ALL} or {@code LIST}. */
    @NonNull
    public String getClusterSelection() {
        if (clusters == null) {
            return "NONE";
        }
        return FederatedClusters.ALL.equals(clusters) ? "ALL" : "LIST";
    }

    /** Text box value on the cloud form: the named clusters, or null unless names are configured. */
    @CheckForNull
    public String getClusterNames() {
        return "LIST".equals(getClusterSelection()) ? clusters : null;
    }

    public List<SlurmJobTemplate> getJobTemplates() {
        return jobTemplates != null ? jobTemplates : new ArrayList<>();
    }

    @DataBoundSetter
    public void setJobTemplates(List<SlurmJobTemplate> jobTemplates) {
        List<SlurmJobTemplate> templates = jobTemplates != null ? jobTemplates : new ArrayList<>();
        for (SlurmJobTemplate template : templates) {
            if (template != null) {
                template.validateExclusiveLaunchConfiguration();
            }
        }
        this.jobTemplates = templates;
    }

    public boolean isUsageRestricted() {
        return usageRestricted;
    }

    @DataBoundSetter
    public void setUsageRestricted(boolean usageRestricted) {
        this.usageRestricted = usageRestricted;
    }

    /**
     * Default native agent launch settings for templates on this cloud that run in Native mode.
     * A template that selects Native may override individual fields.
     */
    @CheckForNull
    public AgentLaunchConfig getAgent() {
        return agent;
    }

    @DataBoundSetter
    public void setAgent(AgentLaunchConfig agent) {
        this.agent = agent;
    }

    /**
     * Default Pyxis settings for templates on this cloud that run in Pyxis mode.
     */
    @CheckForNull
    public PyxisConfig getPyxis() {
        return pyxis;
    }

    @DataBoundSetter
    public void setPyxis(PyxisConfig pyxis) {
        this.pyxis = pyxis;
    }

    /**
     * Default VMoCS settings for templates on this cloud that run in VMoCS mode.
     */
    @CheckForNull
    public VmocsConfig getVmocs() {
        return vmocs;
    }

    @DataBoundSetter
    public void setVmocs(VmocsConfig vmocs) {
        this.vmocs = vmocs;
    }

    /**
     * Launch mode used by templates that have not saved their own. A cloud saved before this field
     * existed reports native unless a Pyxis image or VMoCS template name is configured.
     */
    @NonNull
    public String getLaunchMode() {
        if (launchMode != null) {
            return launchMode;
        }
        if (vmocs != null && vmocs.isConfigured()) {
            return "VMOCS";
        }
        if (pyxis != null && pyxis.isConfigured()) {
            return "PYXIS";
        }
        return "NATIVE";
    }

    /** True when the cloud form or JCasC saved Native, Pyxis, or VMoCS. */
    public boolean isExplicitLaunchMode() {
        return launchMode != null;
    }

    /** Convenience for Jelly EL: {@code ${instance.nativeLaunch}}. */
    public boolean isNativeLaunch() {
        return "NATIVE".equals(getLaunchMode());
    }

    /** Convenience for Jelly EL: {@code ${instance.pyxisLaunch}}. */
    public boolean isPyxisLaunch() {
        return "PYXIS".equals(getLaunchMode());
    }

    /** Convenience for Jelly EL: {@code ${instance.vmocsLaunch}}. */
    public boolean isVmocsLaunch() {
        return "VMOCS".equals(getLaunchMode());
    }

    @DataBoundSetter
    public void setLaunchMode(String launchMode) {
        if ("PYXIS".equals(launchMode)) {
            this.launchMode = "PYXIS";
        } else if ("VMOCS".equals(launchMode)) {
            this.launchMode = "VMOCS";
        } else if (launchMode == null || launchMode.isBlank()) {
            this.launchMode = null;
        } else {
            this.launchMode = "NATIVE";
        }
    }

    /**
     * Connection mode for generated launchers on this cloud: {@code WEBSOCKET} or {@code JNLP}.
     * Saved clouds that predate the field report WebSocket.
     */
    @NonNull
    public String getAgentConnection() {
        return isInboundJnlp() ? "JNLP" : "WEBSOCKET";
    }

    /** True when generated agents should pass {@code -webSocket}. */
    public boolean isWebSocketConnection() {
        return !isInboundJnlp();
    }

    /** True when generated agents should use the controller's inbound TCP agent port. */
    public boolean isInboundJnlp() {
        return "JNLP".equals(agentConnection);
    }

    @DataBoundSetter
    public void setAgentConnection(String agentConnection) {
        this.agentConnection = "JNLP".equals(agentConnection) ? "JNLP" : null;
    }

    /**
     * Drops default blocks for the modes that are not selected. A cloud that has not saved a mode
     * keeps whatever blocks were already stored.
     */
    public void retainSelectedLaunchConfiguration() {
        if (!isExplicitLaunchMode()) {
            return;
        }
        switch (getLaunchMode()) {
            case "PYXIS":
                agent = null;
                vmocs = null;
                break;
            case "VMOCS":
                agent = null;
                pyxis = null;
                break;
            default:
                pyxis = null;
                vmocs = null;
                break;
        }
    }

    /**
     * Rejects a cloud that configures more than one launch default. The selected mode's block is
     * the only one that should remain after {@link #retainSelectedLaunchConfiguration()}.
     */
    public void validateExclusiveLaunchConfiguration() {
        int configured = 0;
        if (agent != null && agent.isConfigured()) {
            configured++;
        }
        if (pyxis != null && pyxis.isConfigured()) {
            configured++;
        }
        if (vmocs != null && vmocs.isConfigured()) {
            configured++;
        }
        if (configured > 1) {
            throw new IllegalArgumentException(
                    "Select one launch mode. Native agent launch, Pyxis, and VMoCS cannot be combined.");
        }
    }

    @CheckForNull
    public SlurmGarbageCollection getGarbageCollection() {
        return garbageCollection;
    }

    @DataBoundSetter
    public void setGarbageCollection(@CheckForNull SlurmGarbageCollection garbageCollection) {
        this.garbageCollection = garbageCollection;
    }

    /**
     * Finds a suitable job template for the given label.
     * Uses the template utility class to get filtered templates.
     */
    public SlurmJobTemplate getJobTemplateFor(@CheckForNull Label label) {
        // Use utility class to get filtered templates
        SlurmJobTemplate template = SlurmJobTemplateUtils.getTemplateByLabel(this, label);

        if (template != null) {
            return template;
        }

        // No default fallback - require explicit template configuration
        LOGGER.warning("No matching template found for label " + (label != null ? label.getName() : "none"));
        return null;
    }

    /**
     * Adds a dynamic (temporary) job template to this cloud.
     * Used by pipeline steps to temporarily register templates.
     *
     * @param template The template to add
     */
    public synchronized void addDynamicTemplate(@NonNull SlurmJobTemplate template) {
        if (jobTemplates == null) {
            jobTemplates = new ArrayList<>();
        }

        // Template label should be unique - we'll use that for identification
        LOGGER.fine("Adding dynamic template: " + template.getLabel());
        jobTemplates.add(template);
    }

    /**
     * Removes a dynamic (temporary) job template from this cloud.
     * Used by pipeline steps to clean up after execution.
     *
     * @param template The template to remove
     */
    public synchronized void removeDynamicTemplate(@NonNull SlurmJobTemplate template) {
        removeDynamicTemplateById(template.getId());
    }

    /**
     * Removes a dynamic template by its unique ID.
     * Preferred over {@link #removeDynamicTemplate} for concurrent use because
     * two pipeline runs with the same label won't remove each other's templates.
     *
     * @param id the template UUID
     * @return true if a template was found and removed
     */
    public synchronized boolean removeDynamicTemplateById(@NonNull String id) {
        if (jobTemplates == null) return false;
        LOGGER.fine("Removing dynamic template by id: " + id);
        return jobTemplates.removeIf(t -> id.equals(t.getId()));
    }

    /**
     * Gets all templates including both configured and dynamic ones.
     *
     * @return All templates
     */
    @NonNull
    public List<SlurmJobTemplate> getTemplates() {
        return getJobTemplates();
    }

    @Override
    public Collection<PlannedNode> provision(@NonNull Cloud.CloudState state, int excessWorkload) {
        SlurmLimitRegistrationResults limitRegistrationResults = new SlurmLimitRegistrationResults(this);
        try {
            return doProvision(state, excessWorkload, limitRegistrationResults);
        } catch (RuntimeException e) {
            limitRegistrationResults.unregisterAll();
            throw e;
        }
    }

    private Collection<PlannedNode> doProvision(
            @NonNull Cloud.CloudState state,
            int excessWorkload,
            @NonNull SlurmLimitRegistrationResults limitRegistrationResults) {
        // Extract label from state
        Label label = state.getLabel();

        // Get currently provisioning agents for this label
        Set<String> allInProvisioning = InProvisioning.getAllInProvisioning(label);
        LOGGER.log(Level.FINE, "In provisioning for label {0}: {1}", new Object[] {label, allInProvisioning});

        // Jenkins core has already subtracted planned and connecting agents (and idle executors)
        // from excessWorkload before it calls provision(). Subtracting the launching agents here
        // again would stop submission at half of the queue (issue #71). Instead the demand is
        // bounded by the queued items no launching agent has claimed yet. Core's connecting term is
        // a moving average that lags, so excessWorkload alone can still overshoot for a few rounds.
        int unclaimedItems = JobUtils.countUnclaimedBuildableItems(label);
        int toBeProvisioned = Math.max(0, Math.min(excessWorkload, unclaimedItems));

        LOGGER.info("Slurm Cloud: Provision request for label=" + label + ", excessWorkload="
                + excessWorkload + ", unclaimedQueueItems="
                + unclaimedItems + ", inProvisioning="
                + allInProvisioning.size() + ", toBeProvisioned="
                + toBeProvisioned);

        if (toBeProvisioned <= 0) {
            LOGGER.fine("Slurm Cloud: Nothing to provision - every queued item for the label has an agent");
            return Collections.emptyList();
        }

        // Folder usage restriction: never provision agents that would then be blocked by
        // SlurmQueueTaskDispatcher.canTake(). Without this, a build in a folder that is not
        // permitted to use this restricted cloud would loop forever — provision → agent
        // connects → dispatcher blocks → idle teardown cancels the Slurm job → re-provision —
        // silently burning real Slurm allocations. We cap provisioning to the number of queued
        // requesters whose folder actually permits this cloud.
        if (usageRestricted) {
            int permittedRequesters = countPermittedRequesters(label);
            if (permittedRequesters <= 0) {
                LOGGER.info("Slurm Cloud '" + name + "': not provisioning for label "
                        + (label != null ? label.getName() : "none")
                        + " — no queued job is permitted to use this usage-restricted cloud. "
                        + "Grant access in the folder's Slurm configuration (Folder > Configure > Slurm), "
                        + "or disable 'Restrict usage' on the cloud.");
                return Collections.emptyList();
            }
            toBeProvisioned = Math.min(toBeProvisioned, permittedRequesters);
        }

        // Get templates that match this label
        List<SlurmJobTemplate> templates = getTemplatesFor(label);
        if (templates.isEmpty()) {
            LOGGER.warning(
                    "Slurm Cloud: No template configured for label: " + (label != null ? label.getName() : "none"));
            return Collections.emptyList();
        }

        List<PlannedNode> plannedNodes = new ArrayList<>();
        // Names reserved by this provision() call. A millisecond timestamp is shared by every
        // iteration of the loop below, so the planned set has to keep them distinct.
        Set<String> reservedNames = new HashSet<>();

        // Try each template until we satisfy the workload or run out of capacity
        for (SlurmJobTemplate jobTemplate : templates) {
            LOGGER.log(Level.FINE, "Template for label \"{0}\": {1}", new Object[] {label, jobTemplate.getName()});

            while (toBeProvisioned > 0) {
                SlurmLimitRegistrationResults.Registration registration =
                        limitRegistrationResults.register(jobTemplate, 1);
                if (registration == null) {
                    break;
                }
                try {
                    PlannedNode plannedNode = createPlannedNode(jobTemplate, label, registration, reservedNames);
                    plannedNodes.add(plannedNode);
                    toBeProvisioned--;
                } catch (RuntimeException e) {
                    registration.release(this);
                    throw e;
                }
            }

            // Stop iterating if we've satisfied the full workload
            if (toBeProvisioned <= 0) {
                break;
            }
        }

        LOGGER.info("Slurm Cloud: Planned " + plannedNodes.size() + " agents");
        return plannedNodes;
    }

    /**
     * Get all templates that can handle the given label.
     * Similar to K8s plugin's getTemplatesFor().
     */
    @NonNull
    private List<SlurmJobTemplate> getTemplatesFor(@CheckForNull Label label) {
        List<SlurmJobTemplate> matchingTemplates = new ArrayList<>();
        List<SlurmJobTemplate> allTemplates = getJobTemplates();

        if (allTemplates == null || allTemplates.isEmpty()) {
            return matchingTemplates;
        }

        for (SlurmJobTemplate template : allTemplates) {
            if (template.canTake(label)) {
                matchingTemplates.add(template);
            }
        }

        return matchingTemplates;
    }

    /**
     * Counts the queued, buildable items requesting {@code label} whose owning job resides in a
     * folder permitted to use this (usage-restricted) cloud.
     *
     * <p>Used to avoid provisioning agents that {@link SlurmQueueTaskDispatcher} would immediately
     * block, which would otherwise create an infinite provision/cancel loop. When the requester
     * cannot be resolved to a {@link Job} (e.g. a non-job task), it is counted as permitted so we
     * do not regress non-folder workloads.
     *
     * @param label the label being provisioned for
     * @return the number of permitted queued requesters
     */
    private int countPermittedRequesters(@CheckForNull Label label) {
        int permitted = 0;
        for (Queue.BuildableItem item : Jenkins.get().getQueue().getBuildableItems()) {
            Label assigned = item.getAssignedLabel();
            if (label != null && (assigned == null || !assigned.getName().equals(label.getName()))) {
                continue;
            }
            Queue.Task ownerTask = item.task.getOwnerTask();
            if (ownerTask instanceof Job) {
                if (SlurmFolderProperty.isAllowed(this, (Job<?, ?>) ownerTask)) {
                    permitted++;
                }
            } else {
                // Unknown task type — cannot evaluate folder permissions; do not block it.
                permitted++;
            }
        }
        return permitted;
    }

    /**
     * Count how many agents for this template are currently in provisioning.
     * This checks the in-provisioning set to see how many agent names match
     * the pattern for this template.
     */
    private int countInProvisioningForTemplate(SlurmJobTemplate template, Set<String> inProvisioning) {
        if (inProvisioning.isEmpty()) {
            return 0;
        }

        // Agent names follow pattern: cloudName-templateName-timestamp-sequence
        String templatePrefix = name + "-" + template.getName() + "-";
        int count = 0;

        for (String agentName : inProvisioning) {
            if (agentName.startsWith(templatePrefix)) {
                count++;
            }
        }

        return count;
    }

    /**
     * Creates a planned node for the given job template and label.
     */
    private PlannedNode createPlannedNode(
            SlurmJobTemplate jobTemplate,
            @CheckForNull Label label,
            @NonNull SlurmLimitRegistrationResults.Registration registration,
            @NonNull Set<String> reservedNames) {
        String agentName = generateAgentName(jobTemplate, reservedNames);
        // Claim before the node is registered. launch() starts as soon as the computer exists,
        // and two agents planned in this call must watch two different queue items.
        JobUtils.ProvisioningOwner provisioningOwner =
                JobUtils.claimProvisioningOwner(label, jobTemplate.getAgentLabelString(), agentName);

        // Create cloud-stats tracking ID for this provisioning activity
        ProvisioningActivity.Id cloudStatsId = new ProvisioningActivity.Id(
                this.name, // cloud name
                jobTemplate.getName(), // template name
                agentName // agent name
                );

        // Use cloud-stats' TrackedPlannedNode for automatic activity tracking
        return new TrackedPlannedNode(
                cloudStatsId,
                1, // numExecutors — always 1 per agent; cpusPerTask is a Slurm resource, not Jenkins concurrency
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        beforeAgentRegistration(agentName);

                        LOGGER.info(
                                "Slurm Cloud: Creating agent " + agentName + " with template " + jobTemplate.getName());

                        // 1. Create the Slurm launcher (no-arg constructor)
                        hudson.slaves.ComputerLauncher launcher = createLauncher();

                        // 2. Create retention strategy based on template configuration.
                        // Mirrors the Kubernetes plugin's determineRetentionStrategy():
                        // - runOnce=true (default): OnceRetentionStrategy — agent terminates after
                        //   the first build completes; idleMinutes is the grace period before
                        //   forced teardown. Prevents agent reuse across pipeline runs.
                        // - runOnce=false: CloudRetentionStrategy — agent stays alive for
                        //   idleMinutes and can serve multiple consecutive builds (opt-in reuse).
                        hudson.slaves.RetentionStrategy<?> retentionStrategy;
                        if (jobTemplate.isRunOnce()) {
                            // OnceRetentionStrategy(0) fires check() immediately when the agent goes online
                            // (NodeProvisioner.update() triggers it before any build is scheduled), so
                            // we enforce a minimum idle window to give Jenkins time to assign the build.
                            int retentionTimeout =
                                    Math.max(MIN_ONCE_RETENTION_IDLE_MINUTES, jobTemplate.getIdleMinutes());
                            retentionStrategy = new org.jenkinsci.plugins.durabletask.executors.OnceRetentionStrategy(
                                    retentionTimeout);
                            LOGGER.info("Using OnceRetentionStrategy (retentionTimeout=" + retentionTimeout
                                    + ") for agent: " + agentName + " — agent will not be reused after first build");
                        } else {
                            retentionStrategy = new hudson.slaves.CloudRetentionStrategy(jobTemplate.getIdleMinutes());
                            LOGGER.info("Using CloudRetentionStrategy (idleMinutes=" + jobTemplate.getIdleMinutes()
                                    + ") for agent: " + agentName + " — agent can be reused within idle window");
                        }

                        // 3. Create the Slurm agent with proper constructor parameters.
                        // Native launch: remoteFS is a private subdirectory of the template
                        // working directory. VMoCS uses the guest work directory. Pyxis and
                        // custom scripts keep the template directory.
                        String remoteFs = SlurmJobBuilder.remoteFilesystem(this, jobTemplate, agentName);
                        SlurmAgent agent = new SlurmAgent(
                                agentName, // name
                                "Slurm agent from template " + jobTemplate.getName(), // description
                                remoteFs, // remoteFS
                                1, // numExecutors — always 1; cpusPerTask is a Slurm resource, not Jenkins concurrency
                                jobTemplate.getNodeUsageMode(), // mode
                                jobTemplate.getAgentLabelString(), // labelString
                                launcher, // launcher
                                retentionStrategy, // retentionStrategy
                                new java.util.ArrayList<>(), // nodeProperties (empty)
                                this.name, // cloudName
                                jobTemplate.getId(), // templateId
                                jobTemplate.getPartition(), // partition
                                cloudStatsId // cloud-stats tracking ID
                                );

                        // 4. Wire build console listener (K8s pattern)
                        // slurmJobTemplate() / declarative agent set it on the template.
                        // Otherwise use the build this agent claimed, so two waiters on the same
                        // label do not share one console. A label scan is only the fallback.
                        hudson.model.TaskListener buildListener = jobTemplate.getListenerOrNull();
                        if (buildListener == null && provisioningOwner != null) {
                            buildListener = JobUtils.listenerFor(provisioningOwner.run);
                        }
                        if (buildListener == null && label != null) {
                            buildListener = JobUtils.findRunListenerForLabel(jobTemplate.getAgentLabelString());
                        }
                        if (buildListener != null && buildListener != hudson.model.TaskListener.NULL) {
                            agent.setRunListener(buildListener);
                            LOGGER.fine("Set build TaskListener on agent for provisioning status");
                        }
                        if (provisioningOwner != null) {
                            agent.trackProvisioningOwner(provisioningOwner);
                        }

                        // 5. Add agent to Jenkins. Never replace a node that is already registered:
                        // addNode() swaps by name, and the replaced object is the one launch()
                        // would otherwise keep updating.
                        addAgentIfAbsent(agent);

                        LOGGER.info("Slurm Cloud: Agent " + agentName + " created successfully");

                        // 5. Get the computer and trigger the launcher to submit Slurm job
                        hudson.model.Computer computer = agent.toComputer();
                        if (computer == null) {
                            LOGGER.severe("Slurm Cloud: Computer is null for agent " + agentName);
                            // Remove the node since we can't launch it
                            Jenkins.get().removeNode(agent);
                            throw new IOException("Computer is null for agent " + agentName);
                        }

                        LOGGER.info("Slurm Cloud: Triggering launcher for agent " + agentName);

                        // Trigger the launcher asynchronously (Kubernetes plugin pattern)
                        // The launcher will:
                        // 1. Submit Slurm job
                        // 2. Poll job status (RUNNING/FAILED)
                        // 3. Wait for agent JNLP connection
                        // 4. On failure: cancel job, set offline, throw → removes from capacity
                        // 5. Write errors to build console via agent.getRunListener()
                        computer.connect(false); // Starts async LaunchThread

                        // Return immediately - don't block the provisioning thread
                        // The launcher handles all waiting and failure scenarios
                        LOGGER.info("Agent " + agentName + " created, launcher triggered");
                        return agent;

                    } catch (Exception e) {
                        registration.release(SlurmCloud.this);
                        // The launcher keeps the claim when the node was registered; it is released
                        // on connect or terminate. Drop it here only if the node never landed.
                        if (provisioningOwner != null && Jenkins.get().getNode(agentName) == null) {
                            JobUtils.releaseProvisioningClaim(provisioningOwner.queueItemId);
                        }
                        LOGGER.severe("Failed to create Slurm agent " + agentName + ": " + e.getMessage());
                        throw new RuntimeException(e);
                    }
                }));
    }

    /**
     * Holds agent registration until the caller is ready.
     *
     * <p>Production provisioning does nothing here. Tests override it so cloud-stats activities
     * exist before {@code connect()} starts the launcher.
     */
    protected void beforeAgentRegistration(@NonNull String agentName) {}

    /**
     * Launcher for a newly planned agent. Tests override this to simulate a Slurm submission.
     */
    @NonNull
    protected hudson.slaves.ComputerLauncher createLauncher() {
        return new SlurmLauncher();
    }

    /**
     * Registers {@code agent} unless Jenkins already has that node name.
     *
     * <p>{@link Jenkins#addNode} replaces an existing node. Replacing an agent that is already
     * launching leaves {@code launch()} holding a different instance from the one Jenkins tracks,
     * so the Slurm job id never lands on the registered agent.
     */
    void addAgentIfAbsent(@NonNull SlurmAgent agent) throws IOException {
        synchronized (agentRegistrationLock()) {
            String agentName = agent.getNodeName();
            Node existing = Jenkins.get().getNode(agentName);
            if (existing != null) {
                throw new IOException("Refusing to replace existing Jenkins node '" + agentName
                        + "'. Another agent with that name is already registered.");
            }
            Jenkins.get().addNode(agent);
        }
    }

    @NonNull
    private Object agentRegistrationLock() {
        synchronized (this) {
            if (agentRegistrationLock == null) {
                agentRegistrationLock = new Object();
            }
            return agentRegistrationLock;
        }
    }

    @NonNull
    private AtomicLong agentNameSequence() {
        synchronized (this) {
            if (agentNameSequence == null) {
                agentNameSequence = new AtomicLong();
            }
            return agentNameSequence;
        }
    }

    /**
     * Generates an agent name that is unique within {@code reservedNames} and among nodes already
     * registered in Jenkins. A millisecond timestamp alone collides when one {@code provision()}
     * call plans more than one agent.
     */
    private String generateAgentName(@NonNull SlurmJobTemplate jobTemplate, @NonNull Set<String> reservedNames) {
        String prefix = name + "-" + jobTemplate.getName() + "-";
        String agentName = nextAgentName(
                prefix,
                System::currentTimeMillis,
                agentNameSequence()::incrementAndGet,
                candidate -> reservedNames.contains(candidate) || Jenkins.get().getNode(candidate) != null);
        reservedNames.add(agentName);
        return agentName;
    }

    /**
     * Allocates {@code prefix + millis + "-" + sequence}, skipping names {@code unavailable} reports
     * as taken.
     */
    @NonNull
    static String nextAgentName(
            @NonNull String prefix,
            @NonNull LongSupplier clockMillis,
            @NonNull LongSupplier sequence,
            @NonNull Predicate<String> unavailable) {
        for (int attempt = 0; attempt < MAX_AGENT_NAME_ATTEMPTS; attempt++) {
            String candidate = prefix + clockMillis.getAsLong() + "-" + sequence.getAsLong();
            if (!unavailable.test(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to allocate a unique agent name with prefix '" + prefix + "'");
    }

    /**
     * Gets the current number of agents using a specific job template.
     */
    private int getCurrentTemplateAgentCount(SlurmJobTemplate jobTemplate) {
        int count = 0;
        for (Node node : Jenkins.get().getNodes()) {
            if (node instanceof SlurmAgent) {
                SlurmAgent slurmAgent = (SlurmAgent) node;
                // Check if this agent belongs to our cloud and uses this specific template
                if (this.name.equals(slurmAgent.getCloudName())
                        && jobTemplate.getId().equals(slurmAgent.getTemplateId())) {
                    count++;
                }
            }
        }
        return count;
    }

    @Override
    public boolean canProvision(@NonNull Cloud.CloudState state) {
        // Get the label from the state
        Label label = state.getLabel();

        LOGGER.fine("canProvision called for label: " + (label != null ? label.getName() : "none"));

        // Check if we have a template that can handle this label
        SlurmJobTemplate template = getJobTemplateFor(label);

        if (template == null) {
            LOGGER.fine("No template available for label: " + (label != null ? label.getName() : "none")
                    + ". Available templates: "
                    + (jobTemplates != null ? jobTemplates.size() : 0));
            if (jobTemplates != null && !jobTemplates.isEmpty()) {
                LOGGER.fine("Available template labels: "
                        + jobTemplates.stream().map(t -> t.getLabel()).toList());
            }
            return false;
        }

        LOGGER.fine("Found matching template: " + template.getName());

        SlurmProvisioningLimits limits = SlurmProvisioningLimits.get();
        if (limits.isCloudAtCapacity(this)) {
            LOGGER.fine("Cannot provision - at maximum agent capacity");
            return false;
        }
        if (limits.isTemplateAtCapacity(this, template)) {
            LOGGER.fine("Cannot provision - template instance cap reached");
            return false;
        }

        return true;
    }

    /**
     * Submits a Slurm job via the REST API.
     *
     * @param jobDesc The job description to submit
     * @param listener The task listener for logging
     * @return The Slurm job ID, or null if submission failed
     * @throws Exception if submission fails
     */
    public String submitJob(
            io.jenkins.plugins.slurm.client.model.JobDescMsg jobDesc, hudson.model.TaskListener listener)
            throws Exception {

        LOGGER.info("Submitting Slurm job with name: " + jobDesc.getName());

        // Get the Slurm client for this cloud
        SlurmClient client = SlurmClientProvider.createClient(this);

        if (client == null) {
            throw new Exception("Failed to create Slurm client - check cloud configuration");
        }

        try {
            // Create job submit request
            io.jenkins.plugins.slurm.client.model.JobSubmitReq submitReq =
                    new io.jenkins.plugins.slurm.client.model.JobSubmitReq();
            submitReq.setJob(jobDesc);

            // Submit the job
            io.jenkins.plugins.slurm.client.model.OpenapiJobSubmitResponse response = client.submitJob(submitReq);

            if (response == null) {
                throw new Exception("Job submission returned null response");
            }

            // Extract job ID from response
            String jobId = extractJobId(response);

            if (jobId != null && !jobId.isEmpty()) {
                LOGGER.info("Slurm job submitted successfully: " + jobId);
                listener.getLogger().println("Job submitted with ID: " + jobId);
                return jobId;
            } else {
                throw new Exception("Job submission succeeded but no job ID was returned");
            }

        } catch (Exception e) {
            String failureMsg = e.getMessage() != null ? e.getMessage() : e.toString();
            LOGGER.severe("Failed to submit Slurm job: " + failureMsg);
            listener.getLogger().println("[Slurm] Job submission failed: " + failureMsg);
            listener.error(failureMsg);
            throw e;
        }
    }

    /**
     * Extracts the job ID from a job submission response.
     */
    private String extractJobId(io.jenkins.plugins.slurm.client.model.OpenapiJobSubmitResponse response) {
        // The response should contain job_id in the result
        if (response.getJobId() != null) {
            return String.valueOf(response.getJobId());
        }

        // Check errors list for information
        if (response.getErrors() != null && !response.getErrors().isEmpty()) {
            LOGGER.warning("Job submission response contains errors");
            for (io.jenkins.plugins.slurm.client.model.OpenapiError error : response.getErrors()) {
                LOGGER.warning("  Error: " + error.getError());
            }
        }

        return null;
    }

    /**
     * Cancels a Slurm job.
     *
     * @param jobId The Slurm job ID to cancel
     * @param listener Optional task listener for logging
     */
    public void cancelJob(String jobId, @CheckForNull hudson.model.TaskListener listener) {
        if (jobId == null || jobId.isEmpty()) {
            LOGGER.warning("Cannot cancel job - no job ID provided");
            return;
        }

        LOGGER.info("Canceling Slurm job: " + jobId);

        try {
            SlurmClient client = SlurmClientProvider.createClient(this);

            if (client == null) {
                LOGGER.warning("Failed to get Slurm client for job cancellation");
                return;
            }

            client.cancelJob(jobId);

            LOGGER.info("Slurm job canceled: " + jobId);
            if (listener != null) {
                listener.getLogger().println("Canceled Slurm job: " + jobId);
            }

        } catch (Exception e) {
            LOGGER.warning("Failed to cancel Slurm job " + jobId + ": " + e.getMessage());
            if (listener != null) {
                listener.error("Failed to cancel job: " + e.getMessage());
            }
        }
    }

    /**
     * Job state for the reaper. {@code null} means slurmrestd has no record of the job.
     *
     * @throws ApiException when the client is missing or the request failed for a reason other
     *     than a missing job. Callers must not treat that as "the job is gone".
     */
    @CheckForNull
    SlurmJobStatus fetchJobStatus(@NonNull String jobId) throws ApiException {
        final SlurmClient client;
        try {
            client = SlurmClientProvider.createClient(this);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(e);
        }
        if (client == null) {
            throw new ApiException(0, "Slurm client is not available");
        }
        return client.getJobStatus(jobId);
    }

    // Template management methods for web UI navigation

    /**
     * Gets the descriptor for SlurmJobTemplate for creating new templates.
     */
    public Descriptor<SlurmJobTemplate> getTemplateDescriptor() {
        return Jenkins.get().getDescriptor(SlurmJobTemplate.class);
    }

    /**
     * Checks if the current user has manage permission.
     */
    public boolean hasManagePermission() {
        return Jenkins.get().hasPermission(Jenkins.MANAGE);
    }

    /**
     * Creates a new job template.
     * Called from new.jelly form submission.
     */
    public void doCreate(org.kohsuke.stapler.StaplerRequest req, org.kohsuke.stapler.StaplerResponse rsp)
            throws Exception {
        Jenkins.get().checkPermission(Jenkins.MANAGE);

        net.sf.json.JSONObject formData = req.getSubmittedForm();
        LaunchModeForm.flatten(formData);
        LaunchModeForm.checkClusters(formData);
        SlurmJobTemplate template = req.bindJSON(SlurmJobTemplate.class, formData);
        try {
            template.retainSelectedLaunchConfiguration();
            template.validateExclusiveLaunchConfiguration();
        } catch (IllegalArgumentException e) {
            req.setAttribute("errorMessage", e.getMessage());
            req.getView(this, "new").forward(req, rsp);
            return;
        }

        // Validate template name is provided
        String name = template.getName();
        if (name == null || name.trim().isEmpty()) {
            req.setAttribute("errorMessage", "Job template name is required");
            req.getView(this, "new").forward(req, rsp);
            return;
        }

        if (jobTemplates == null) {
            jobTemplates = new ArrayList<>();
        }

        // Validate template name is unique
        for (SlurmJobTemplate existing : jobTemplates) {
            if (existing.getName().equals(name)) {
                req.setAttribute("errorMessage", "Template name must be unique: " + name);
                req.getView(this, "new").forward(req, rsp);
                return;
            }
        }

        jobTemplates.add(template);
        Jenkins.get().save();

        rsp.sendRedirect("templates");
    }

    /**
     * Gets a specific job template by name.
     * Used for individual template configuration pages.
     */
    public SlurmJobTemplate getTemplate(String name) {
        if (jobTemplates == null) return null;

        for (SlurmJobTemplate template : jobTemplates) {
            if (template.getName().equals(name)) {
                return template;
            }
        }
        return null;
    }

    /**
     * Gets a specific job template by ID (UUID).
     * Used by agents to look up their template.
     */
    public SlurmJobTemplate getTemplateById(String templateId) {
        if (jobTemplates == null || templateId == null) return null;

        for (SlurmJobTemplate template : jobTemplates) {
            if (templateId.equals(template.getId())) {
                return template;
            }
        }
        return null;
    }

    /**
     * Removes a template from this cloud.
     * Called by the template's delete method.
     */
    public void removeTemplate(SlurmJobTemplate template) {
        if (jobTemplates != null) {
            jobTemplates.removeIf(t -> t.getId().equals(template.getId()));
        }
    }

    /**
     * Checks if the current user has manage permission.
     * Used by templates for permission checks.
     */
    public void checkManagePermission() {
        Jenkins.get().checkPermission(Jenkins.MANAGE);
    }

    /**
     * Gets the URL for the templates page.
     * Used for redirects after template operations.
     */
    public String getTemplatesUrl() {
        return getUrl() + "templates";
    }

    /**
     * Provides access to templates via URLs like /cloud/cloudname/template/templatename
     * This is the method that will be called when accessing template URLs.
     */
    public Object getDynamic(String token) {
        if ("template".equals(token)) {
            return new TemplateUrlHandler();
        }
        return null;
    }

    /**
     * Inner class to handle template URL routing.
     */
    public class TemplateUrlHandler {
        public SlurmJobTemplate getDynamic(String templateName) {
            return getTemplate(templateName);
        }
    }

    @Extension
    @Symbol("slurm")
    public static class DescriptorImpl extends Descriptor<Cloud> {

        /**
         * Preserves statically-configured job templates when the cloud is reconfigured
         * via the Jenkins UI.
         *
         * <p>Templates are managed through a separate page ({@code /cloud/name/templates})
         * and are not included in the cloud {@code config.jelly} form.  Without this
         * override the default {@code newInstance()} would reconstruct the cloud from
         * {@code @DataBoundConstructor}, initialising {@code jobTemplates} to an empty
         * list and silently discarding every template the user had saved.
         *
         * <p>Three cases handled:
         * <ol>
         *   <li>Normal edit (no rename): {@code getCloud(newName)} finds the existing cloud.</li>
         *   <li>Rename: {@code getCloud(newName)} returns null; the old cloud is found by
         *       walking the Stapler request ancestor stack.</li>
         *   <li>JCasC / programmatic: {@code super.newInstance()} may already have bound
         *       templates (e.g. from YAML).  In that case the bound templates are kept
         *       and the copy is skipped entirely.</li>
         * </ol>
         */
        @Override
        public Cloud newInstance(org.kohsuke.stapler.StaplerRequest req, net.sf.json.JSONObject formData)
                throws FormException {
            // radioBlock posts launchMode as an object. Flatten it before Stapler binds a String.
            LaunchModeForm.flatten(formData);
            try {
                LaunchModeForm.flattenClusterSelection(formData);
            } catch (IllegalArgumentException e) {
                throw new FormException(e, "clusterNames");
            }
            SlurmCloud newCloud = (SlurmCloud) super.newInstance(req, formData);
            newCloud.retainSelectedLaunchConfiguration();
            try {
                newCloud.validateExclusiveLaunchConfiguration();
            } catch (IllegalArgumentException e) {
                throw new FormException(e, "launchMode");
            }

            // If super already bound templates (JCasC / test injection), keep them as-is.
            if (!newCloud.getJobTemplates().isEmpty()) {
                return newCloud;
            }

            // Locate the existing cloud whose templates should be preserved.
            // 1. Same-name edit: look up directly by the new (unchanged) name.
            Cloud existing = Jenkins.get().getCloud(newCloud.name);

            // 2. Rename: the new name has no match; find the old SlurmCloud via the
            //    Stapler ancestor stack (present when editing from /cloud/<name>/configure).
            if (!(existing instanceof SlurmCloud) && req != null) {
                for (org.kohsuke.stapler.Ancestor ancestor : req.getAncestors()) {
                    if (ancestor.getObject() instanceof SlurmCloud sc) {
                        existing = sc;
                        break;
                    }
                }
            }

            if (existing instanceof SlurmCloud existingCloud) {
                List<SlurmJobTemplate> existingTemplates = existingCloud.getJobTemplates();
                if (!existingTemplates.isEmpty()) {
                    newCloud.setJobTemplates(new ArrayList<>(existingTemplates));
                }
            }
            return newCloud;
        }

        @Override
        public String getDisplayName() {
            return "Slurm";
        }

        public FormValidation doCheckSlurmRestApiUrl(@QueryParameter String value) {
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.error("Slurm REST API URL is required");
            }

            // Basic URL validation
            try {
                java.net.URL url = new java.net.URL(value);
                if (!"http".equals(url.getProtocol()) && !"https".equals(url.getProtocol())) {
                    return FormValidation.error("URL must use http or https protocol");
                }
                return FormValidation.ok();
            } catch (java.net.MalformedURLException e) {
                return FormValidation.error("Invalid URL format. Example: http://slurm-controller:6820");
            }
        }

        public FormValidation doCheckMaxAgents(@QueryParameter String value) {
            try {
                int max = Integer.parseInt(value);
                if (max <= 0) {
                    return FormValidation.error("Maximum agents must be greater than 0");
                }
                return FormValidation.ok();
            } catch (NumberFormatException e) {
                return FormValidation.error("Invalid number");
            }
        }

        /** Checks the text box under "Specific clusters", which must name at least one cluster. */
        public FormValidation doCheckClusterNames(@QueryParameter String value) {
            try {
                return FederatedClusters.normalize(value) == null
                        ? FormValidation.error("Enter at least one cluster name")
                        : FormValidation.ok();
            } catch (IllegalArgumentException e) {
                return FormValidation.error(e.getMessage());
            }
        }

        /** Auto-detect plus every REST API version this plugin release supports, newest first. */
        @RequirePOST
        public ListBoxModel doFillApiVersionItems() {
            Jenkins.get().checkPermission(Jenkins.MANAGE);

            ListBoxModel items = new ListBoxModel();
            items.add("Auto-detect (newest version the server serves)", "");
            for (SlurmApiVersion version : SlurmApiVersion.newestFirst()) {
                items.add(
                        version.getWireName() + " (Slurm " + version.getAddedIn() + " and later, removed in "
                                + version.getRemovedIn() + ")",
                        version.getWireName());
            }
            return items;
        }

        public ListBoxModel doFillCredentialsIdItems(@AncestorInPath Item item) {
            StandardListBoxModel result = new StandardListBoxModel();
            if (item == null) {
                if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                    return result.includeEmptyValue();
                }
            } else {
                if (!item.hasPermission(Item.EXTENDED_READ) && !item.hasPermission(CredentialsProvider.USE_ITEM)) {
                    return result.includeEmptyValue();
                }
            }

            return result.includeEmptyValue()
                    .includeAs(ACL.SYSTEM, item, StringCredentials.class)
                    .includeCurrentValue(null);
        }

        /**
         * Test connection to Slurm REST API.
         * Similar to Kubernetes plugin's test connection functionality.
         */
        @RequirePOST
        public FormValidation doTestConnection(
                @QueryParameter("slurmRestApiUrl") String slurmRestApiUrl,
                @QueryParameter("credentialsId") String credentialsId,
                @QueryParameter("apiVersion") String apiVersion) {
            Jenkins.get().checkPermission(Jenkins.MANAGE);

            if (slurmRestApiUrl == null || slurmRestApiUrl.trim().isEmpty()) {
                return FormValidation.error("Slurm REST API URL is required");
            }

            String requestedVersion = hudson.Util.fixEmptyAndTrim(apiVersion);
            SlurmApiVersion configuredVersion = SlurmApiVersion.fromWireName(requestedVersion);
            if (requestedVersion != null && configuredVersion == null) {
                return FormValidation.error("Unsupported Slurm REST API version '" + requestedVersion + "'. Supported: "
                        + SlurmApiVersion.supportedWireNames());
            }

            try {
                // Validate URL format first
                java.net.URL url = new java.net.URL(slurmRestApiUrl);
                if (!"http".equals(url.getProtocol()) && !"https".equals(url.getProtocol())) {
                    return FormValidation.error("URL must use http or https protocol");
                }

                // Test connection using ping endpoint
                String pingResult = testSlurmConnection(slurmRestApiUrl, credentialsId, configuredVersion);
                return FormValidation.ok(pingResult);

            } catch (java.net.MalformedURLException e) {
                return FormValidation.error("Invalid URL format: " + e.getMessage());
            } catch (Exception e) {
                return FormValidation.error("Connection failed: " + e.getMessage());
            }
        }

        /**
         * Tests the connection to Slurm REST API using the ping endpoint with OpenAPI client.
         * Validates both REST API connectivity and JWT token authentication.
         */
        private String testSlurmConnection(
                String apiUrl, String credentialsId, @CheckForNull SlurmApiVersion configuredVersion) throws Exception {
            // Normalize API URL - ensure it doesn't end with slash
            String baseUrl = apiUrl.replaceAll("/+$", "");

            LOGGER.info("Testing Slurm connection to: " + baseUrl);

            // Retrieve JWT token from credentials
            String authToken = getAuthTokenFromCredentials(credentialsId);
            if (authToken == null || authToken.trim().isEmpty()) {
                throw new Exception("No authentication token provided. Please configure JWT token credentials.");
            }

            try {
                SlurmClient client = new SlurmClient(baseUrl, authToken, configuredVersion);

                // Resolve the REST API version first: a server that serves none of the supported
                // versions, or a rejected token, is reported with its own message.
                SlurmApiVersion version;
                try {
                    version = client.getApiVersion();
                } catch (ApiException e) {
                    if (e.getCode() == 401 || e.getCode() == 403) {
                        throw new Exception("slurmrestd rejected the token (HTTP " + e.getCode()
                                + "). Please verify your JWT token credentials.");
                    }
                    throw e;
                }

                // Test ping and get detailed controller information
                SlurmPingInfo slurmInfo = client.getSlurmInfo();

                if (slurmInfo == null) {
                    throw new Exception("Ping failed - no response from Slurm REST API on " + version
                            + ". Check if slurmrestd is running"
                            + (configuredVersion != null ? " and serves that API version." : "."));
                }

                // Check if controller is actually responding
                if (slurmInfo.getResponding() == null || !slurmInfo.getResponding()) {
                    // REST API is up but controller is not responding - likely auth issue
                    StringBuilder errorMsg = new StringBuilder();
                    errorMsg.append("Slurm REST API is reachable but controller is not responding.\n\n");

                    if (slurmInfo.getPinged() != null && !slurmInfo.getPinged().isEmpty()) {
                        errorMsg.append("Pinged: ")
                                .append(slurmInfo.getPinged())
                                .append("\n\n");
                    }

                    errorMsg.append("This usually indicates:\n");
                    errorMsg.append("• Invalid or expired JWT token\n");
                    errorMsg.append("• Insufficient token permissions\n");
                    errorMsg.append("• slurmctld service is down\n\n");
                    errorMsg.append("Please verify your JWT token credentials.");

                    LOGGER.warning("Controller not responding: " + errorMsg.toString());
                    throw new Exception(errorMsg.toString());
                }

                // Successfully connected - build detailed status message
                StringBuilder statusMsg = new StringBuilder();
                statusMsg.append("✓ Successfully connected to Slurm controller\n\n");

                // Controller information
                if (slurmInfo.getHostname() != null) {
                    statusMsg
                            .append("Hostname: ")
                            .append(slurmInfo.getHostname())
                            .append("\n");
                }

                if (slurmInfo.getVersion() != null) {
                    statusMsg.append("Version: ").append(slurmInfo.getVersion()).append("\n");
                }

                if (slurmInfo.getCluster() != null) {
                    statusMsg.append("Cluster: ").append(slurmInfo.getCluster()).append("\n");
                }

                if (slurmInfo.getMode() != null) {
                    statusMsg.append("Mode: ").append(slurmInfo.getMode()).append("\n");
                }

                if (slurmInfo.getPrimary() != null) {
                    statusMsg
                            .append("Primary Controller: ")
                            .append(slurmInfo.getPrimary() ? "Yes" : "No")
                            .append("\n");
                }

                if (slurmInfo.getLatency() != null) {
                    statusMsg.append("Latency: ").append(slurmInfo.getLatency()).append(" µs\n");
                }

                if (slurmInfo.getPinged() != null) {
                    statusMsg
                            .append("Ping Result: ")
                            .append(slurmInfo.getPinged())
                            .append("\n");
                }

                statusMsg
                        .append("REST API version: ")
                        .append(version)
                        .append(configuredVersion != null ? " (configured" : " (auto-detected")
                        .append("; Slurm stops serving it in ")
                        .append(version.getRemovedIn())
                        .append(")\n");

                statusMsg.append("\nAPI URL: ").append(baseUrl);
                statusMsg.append("\nAuthentication: ✓ Valid JWT token");

                LOGGER.info("Slurm connection test successful");
                return statusMsg.toString();

            } catch (Exception e) {
                LOGGER.warning("Slurm connection test failed: " + e.getMessage());

                // Re-throw with better context if not already formatted
                if (e.getMessage() != null
                        && (e.getMessage().contains("controller is not responding")
                                || e.getMessage().contains("no response from Slurm REST API")
                                || e.getMessage().contains("No authentication token")
                                || e.getMessage().contains("rejected the token")
                                || e.getMessage().contains("serves none of the REST API versions"))) {
                    throw e;
                }

                throw new Exception("Failed to connect to Slurm REST API at " + baseUrl + ".\n\nError: "
                        + e.getMessage() + "\n\nTroubleshooting:\n"
                        + "• Verify slurmrestd is running and accessible\n"
                        + "• Check network connectivity and firewall rules\n"
                        + "• Ensure URL format is correct (http://host:6820)");
            }
        }

        /**
         * Retrieves authentication token from Jenkins credentials.
         * Looks up Secret Text credentials containing JWT token.
         */
        private String getAuthTokenFromCredentials(String credentialsId) {
            if (credentialsId == null || credentialsId.trim().isEmpty()) {
                LOGGER.warning("No credentials ID provided for Slurm authentication");
                return null;
            }

            try {
                // Use the lookupCredentials method instead
                List<StringCredentials> credentials = CredentialsProvider.lookupCredentials(
                        StringCredentials.class, (Item) null, ACL.SYSTEM, Collections.<DomainRequirement>emptyList());

                for (StringCredentials credential : credentials) {
                    if (credentialsId.equals(credential.getId())) {
                        Secret secret = credential.getSecret();
                        String token = Secret.toString(secret);
                        LOGGER.info("Successfully retrieved JWT token from credentials ID: " + credentialsId);
                        return token;
                    }
                }

                LOGGER.warning("Could not find Secret Text credentials with ID: " + credentialsId);
                return null;

            } catch (Exception e) {
                LOGGER.severe("Failed to retrieve credentials: " + e.getMessage());
                return null;
            }
        }
    }
}
