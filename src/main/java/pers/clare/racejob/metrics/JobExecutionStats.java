package pers.clare.racejob.metrics;

import lombok.Value;

import java.util.Map;

/** Handler statistics for one locally tracked job. Timestamps are epoch milliseconds or zero before the event. */
@Value
public class JobExecutionStats {
    int runningCount;
    long successCount;
    long failureCount;
    long totalDurationNanos;
    long lastCompletedTime;
    long lastSuccessTime;
    Map<JobExecutionResult, Long> executionCounts;

    public JobExecutionStats(int runningCount, long successCount, long failureCount, long totalDurationNanos,
                             long lastCompletedTime, long lastSuccessTime) {
        this(runningCount, successCount, failureCount, totalDurationNanos, lastCompletedTime, lastSuccessTime, Map.of());
    }

    public JobExecutionStats(int runningCount, long successCount, long failureCount, long totalDurationNanos,
                             long lastCompletedTime, long lastSuccessTime, Map<JobExecutionResult, Long> executionCounts) {
        this.runningCount = runningCount;
        this.successCount = successCount;
        this.failureCount = failureCount;
        this.totalDurationNanos = totalDurationNanos;
        this.lastCompletedTime = lastCompletedTime;
        this.lastSuccessTime = lastSuccessTime;
        this.executionCounts = Map.copyOf(executionCounts);
    }

    public long getExecutionCount(JobExecutionResult result) {
        return executionCounts.getOrDefault(result, 0L);
    }
}
