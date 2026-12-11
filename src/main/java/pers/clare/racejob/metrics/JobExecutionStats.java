package pers.clare.racejob.metrics;

import lombok.Value;

/** Handler statistics for one locally tracked job. Timestamps are epoch milliseconds or zero before the event. */
@Value
public class JobExecutionStats {
    int runningCount;
    long successCount;
    long failureCount;
    long totalDurationNanos;
    long lastCompletedTime;
    long lastSuccessTime;
}
