package pers.clare.racejob.impl;

import pers.clare.racejob.metrics.JobExecutionResult;
import pers.clare.racejob.metrics.JobExecutionStats;
import pers.clare.racejob.metrics.RaceJobMetricsProvider;
import pers.clare.racejob.metrics.RaceJobStats;
import pers.clare.racejob.vo.RaceJobKey;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

final class RaceJobMetricsCollector implements RaceJobMetricsProvider {
    private final Map<RaceJobKey, RaceJobContext> jobContexts;
    private final BooleanSupplier schedulerRunning;
    private final LongAdder reloadErrors = new LongAdder();
    private final LongAdder heartbeatErrors = new LongAdder();
    private final LongAdder executionErrors = new LongAdder();

    RaceJobMetricsCollector(Map<RaceJobKey, RaceJobContext> jobContexts, BooleanSupplier schedulerRunning) {
        this.jobContexts = jobContexts;
        this.schedulerRunning = schedulerRunning;
    }

    void recordReloadError() {
        reloadErrors.increment();
    }

    void recordHeartbeatError() {
        heartbeatErrors.increment();
    }

    void recordExecutionError() {
        executionErrors.increment();
    }

    long startHandler(RaceJobContext context) {
        context.getMetrics().start();
        return System.nanoTime();
    }

    void finishHandler(RaceJobContext context, boolean success, long startedNanos) {
        long durationNanos = System.nanoTime() - startedNanos;
        context.getMetrics().finish(success, durationNanos, System.currentTimeMillis());
    }

    @Override
    public RaceJobStats getStats() {
        var jobs = new HashMap<RaceJobKey, JobExecutionStats>();
        jobContexts.forEach((key, context) ->
                jobs.put(new RaceJobKey(key.getGroup(), key.getName()), context.getMetrics().snapshot()));
        return new RaceJobStats(schedulerRunning.getAsBoolean(), reloadErrors.sum(), heartbeatErrors.sum(),
                executionErrors.sum(), jobs);
    }

    // Each context owns an accumulator so an old execution can finish after its job is removed.
    static final class JobMetrics {
        private final Map<JobExecutionResult, Long> executionCounts = new HashMap<>();
        private int running;
        private long successes;
        private long failures;
        private long totalDurationNanos;
        private long lastCompletedTime;
        private long lastSuccessTime;

        private synchronized void start() {
            running++;
        }

        private synchronized void finish(boolean success, long durationNanos, long completedTime) {
            running--;
            totalDurationNanos += durationNanos;
            lastCompletedTime = Math.max(lastCompletedTime, completedTime);
            if (success) {
                successes++;
                lastSuccessTime = Math.max(lastSuccessTime, completedTime);
            } else {
                failures++;
            }
        }

        synchronized void recordExecutionResult(JobExecutionResult result) {
            executionCounts.merge(result, 1L, Long::sum);
        }

        private synchronized JobExecutionStats snapshot() {
            return new JobExecutionStats(running, successes, failures, totalDurationNanos,
                    lastCompletedTime, lastSuccessTime, executionCounts);
        }
    }
}
