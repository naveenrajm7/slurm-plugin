package io.jenkins.plugins.slurm;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import io.jenkins.plugins.slurm.client.ApiException;
import java.io.IOException;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides what a failed Slurm job submit means for the build that is waiting for the agent.
 *
 * <p>The Slurm error number in the response body wins over the HTTP status, because slurmrestd
 * answers some permanent job errors with HTTP 500 (issue #63) and "no node available" with 422.
 * Only {@link Kind#INVALID_JOB} can fail a build, and only when the template was written in the
 * pipeline. Every other kind leaves the build queued.
 */
final class SlurmSubmitFailure {

    /** Codes from slurm_errno.h that mean Slurm cannot place the job now, not that the job is wrong. */
    private static final Set<Integer> CANNOT_PLACE_NOW = Set.of(
            2007, // MAX_JOB_COUNT
            2014, // REQUESTED_NODE_CONFIG_UNAVAILABLE
            2015, // REQUESTED_PART_CONFIG_UNAVAILABLE
            2016, // NODES_BUSY
            2027, // IN_STANDBY_MODE
            2040, // LICENSES_UNAVAILABLE
            2050, // ACCOUNTING_POLICY (job or resource limit reached)
            2055, // RESERVATION_BUSY
            2056, // RESERVATION_NOT_USABLE
            2068, // NODE_NOT_AVAIL
            2070, // PARTITION_NOT_AVAIL
            2074, // QOS_THRES
            2078, // CAN_NOT_START_IMMEDIATELY
            2101, // PARTITION_DOWN
            2105, // SUBMISSIONS_DISABLED
            2118, // RESERVATION_MAINT
            2134); // INSUFFICIENT_GRES

    /** Codes from slurm_errno.h that stay wrong until the template changes. Some arrive as HTTP 500. */
    private static final Set<Integer> INVALID_REQUEST = Set.of(
            2000, // INVALID_PARTITION_NAME
            2001, // DEFAULT_PARTITION_NOT_SET
            2003, // JOB_MISSING_REQUIRED_PARTITION_GROUP
            2004, // REQUESTED_NODES_NOT_IN_PARTITION
            2018, // INVALID_NODE_NAME
            2029, // INVALID_FEATURE
            2045, // INVALID_ACCOUNT
            2051, // INVALID_TIME_LIMIT
            2053, // RESERVATION_INVALID
            2066, // INVALID_QOS
            2072, // INVALID_GRES
            2115, // INVALID_TRES
            2119); // INVALID_GRES_TYPE

    private static final Pattern ERROR_NUMBER = Pattern.compile("\"error_number\"\\s*:\\s*(\\d+)");

    private static final Pattern ERROR_TEXT = Pattern.compile("\"error\"\\s*:\\s*\"([^\"]+)\"");

    enum Kind {
        /** Slurm never accepted the job in a durable way: connection loss, malformed HTTP, 5xx, 405. */
        TRANSIENT,
        /** Slurm cannot place the job now: no matching node (2014), busy, down, or over a limit. */
        NO_NODE,
        /** Slurm rejected the job description. Permanent until the template changes. */
        INVALID_JOB,
        /** Anything else: auth, quota, unknown errors. The build stays queued. */
        OTHER
    }

    private SlurmSubmitFailure() {}

    static Kind classify(@CheckForNull Throwable error) {
        if (error == null) {
            return Kind.OTHER;
        }
        if (chainMentionsInvalidStatusLine(error)) {
            // A bogus status line such as HTTP/0.9 400 is not a Slurm rejection (issue #49).
            return Kind.TRANSIENT;
        }
        ApiException api = firstApiException(error);
        if (api == null) {
            return hasConnectionFailure(error) || hasPlainIoFailure(error) ? Kind.TRANSIENT : Kind.OTHER;
        }

        Integer errorNumber = slurmErrorNumber(api);
        if (errorNumber != null) {
            if (CANNOT_PLACE_NOW.contains(errorNumber)) {
                return Kind.NO_NODE;
            }
            if (INVALID_REQUEST.contains(errorNumber)) {
                return Kind.INVALID_JOB;
            }
        }

        int code = api.getCode();
        if (code == 0 || code >= 500 || code == 405) {
            return Kind.TRANSIENT;
        }
        if (code == 400 || code == 422) {
            return Kind.INVALID_JOB;
        }
        return Kind.OTHER;
    }

    /** The Slurm error text for the console, without the raw JSON envelope when it is available. */
    static String describe(@CheckForNull Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        ApiException api = firstApiException(error);
        if (api != null) {
            Integer errorNumber = slurmErrorNumber(api);
            String message = slurmErrorText(api);
            if (message == null) {
                message = api.getMessage() != null ? api.getMessage() : api.toString();
            }
            return errorNumber != null ? message + " (Slurm error " + errorNumber + ")" : message;
        }
        return error.getMessage() != null ? error.getMessage() : error.toString();
    }

    @CheckForNull
    private static String slurmErrorText(ApiException api) {
        if (api.getResponseBody() == null) {
            return null;
        }
        Matcher matcher = ERROR_TEXT.matcher(api.getResponseBody());
        return matcher.find() ? matcher.group(1) : null;
    }

    @CheckForNull
    static Integer slurmErrorNumber(ApiException api) {
        Integer fromBody = firstErrorNumber(api.getResponseBody());
        return fromBody != null ? fromBody : firstErrorNumber(api.getMessage());
    }

    @CheckForNull
    private static Integer firstErrorNumber(@CheckForNull String text) {
        if (text == null) {
            return null;
        }
        Matcher matcher = ERROR_NUMBER.matcher(text);
        return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
    }

    @CheckForNull
    private static ApiException firstApiException(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ApiException api) {
                return api;
            }
        }
        return null;
    }

    private static boolean chainMentionsInvalidStatusLine(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && message.contains("Invalid status line")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasConnectionFailure(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message == null) {
                continue;
            }
            String lower = message.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("connection reset")
                    || lower.contains("connection refused")
                    || lower.contains("broken pipe")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasPlainIoFailure(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof IOException) {
                return true;
            }
        }
        return false;
    }
}
