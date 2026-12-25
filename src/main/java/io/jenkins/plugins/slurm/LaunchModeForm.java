package io.jenkins.plugins.slurm;

import hudson.model.Descriptor;
import java.util.List;
import net.sf.json.JSONObject;

/**
 * Normalizes the launch-mode control posted by {@code f:radioBlock}.
 *
 * <p>The radio posts an object ({@code {"value":"NATIVE","agent":{...}}}) because the selected
 * block nests {@code f:property}. {@code setLaunchMode} expects the mode string, and the nested
 * agent, Pyxis, or VMoCS block must sit at the top of the form for its setter to see it. JCasC and
 * other callers that already pass a string are left unchanged.
 */
final class LaunchModeForm {

    private static final List<String> NESTED_BLOCKS = List.of("agent", "pyxis", "vmocs");

    private LaunchModeForm() {}

    static void flatten(JSONObject formData) {
        if (formData == null) {
            return;
        }
        flattenChoice(formData, "launchMode", NESTED_BLOCKS);
        // Connection mode is its own radio, outside the launch-mode blocks, and has no nested
        // properties. The form still posts an object when the control is a radioBlock.
        flattenChoice(formData, "agentConnection", List.of());
    }

    /**
     * Turns the cloud form's Federation radio, {@code {"value":"LIST","clusterNames":"a,b"}}, into
     * the {@code clusters} string. A form without the radio is left unchanged.
     *
     * @throws IllegalArgumentException when "Specific clusters" has no valid cluster name
     */
    static void flattenClusterSelection(JSONObject formData) {
        if (formData == null || !formData.has("clusterSelection")) {
            return;
        }
        Object raw = formData.remove("clusterSelection");
        JSONObject choice = raw instanceof JSONObject object ? object : new JSONObject();
        String selection = raw instanceof JSONObject ? choice.optString("value", "") : String.valueOf(raw);
        String clusters = "";
        if ("ALL".equals(selection)) {
            clusters = FederatedClusters.ALL;
        } else if ("LIST".equals(selection)) {
            clusters = FederatedClusters.normalize(choice.optString("clusterNames", ""));
            if (clusters == null) {
                throw new IllegalArgumentException(
                        "Specific clusters is selected but no cluster is named. Enter at least one cluster name.");
            }
        }
        formData.put("clusters", clusters);
    }

    /** Reports a bad template Clusters value as a form error, before any field has been bound. */
    static void checkClusters(JSONObject formData) throws Descriptor.FormException {
        try {
            FederatedClusters.normalize(formData.optString("clusters", ""));
        } catch (IllegalArgumentException e) {
            throw new Descriptor.FormException(e, "clusters");
        }
    }

    private static void flattenChoice(JSONObject formData, String field, List<String> nestedBlocks) {
        if (!formData.has(field)) {
            return;
        }
        Object raw = formData.get(field);
        if (!(raw instanceof JSONObject choice)) {
            return;
        }
        formData.put(field, choice.optString("value", ""));
        for (String block : nestedBlocks) {
            if (choice.has(block)) {
                formData.put(block, choice.get(block));
            }
        }
    }
}
