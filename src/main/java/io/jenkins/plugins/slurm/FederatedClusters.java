package io.jenkins.plugins.slurm;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The value of Slurm's {@code --clusters} option, sent as {@code job_desc_msg.clusters}: either
 * {@code all} or a comma-separated list of cluster names. Clouds, templates and pipelines share
 * these rules.
 */
final class FederatedClusters {

    static final String ALL = "all";

    private static final Pattern CLUSTER_NAME = Pattern.compile("[A-Za-z0-9_.-]+");

    private FederatedClusters() {}

    /**
     * Trims the names, drops empty and repeated ones, and writes {@code all} in lower case.
     *
     * @return the normalized value, or {@code null} when no cluster is named
     * @throws IllegalArgumentException for a malformed name, or {@code all} mixed with names
     */
    @CheckForNull
    static String normalize(@CheckForNull String clusters) {
        if (Util.fixEmptyAndTrim(clusters) == null) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>();
        for (String part : clusters.split(",")) {
            String name = part.trim();
            if (name.isEmpty()) {
                continue;
            }
            if (!CLUSTER_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid cluster name '" + name
                        + "'. Use 'all' or a comma-separated list of names, for example clusterA,clusterB.");
            }
            names.add(ALL.equalsIgnoreCase(name) ? ALL : name);
        }
        if (names.contains(ALL) && names.size() > 1) {
            throw new IllegalArgumentException("Use either 'all' or a list of cluster names, not both.");
        }
        return names.isEmpty() ? null : String.join(",", names);
    }
}
