package pers.clare.racejob.metrics;

import lombok.Value;
import pers.clare.racejob.vo.RaceJobKey;

import java.util.Map;

/** Local scheduler state and counters, reset when the scheduler instance is recreated. */
@Value
public class RaceJobStats {
    boolean schedulerRunning;
    long reloadErrorCount;
    long heartbeatErrorCount;
    long executionErrorCount;
    Map<RaceJobKey, JobExecutionStats> jobs;

    public RaceJobStats(boolean schedulerRunning, long reloadErrorCount, long heartbeatErrorCount,
                        long executionErrorCount, Map<RaceJobKey, JobExecutionStats> jobs) {
        this.schedulerRunning = schedulerRunning;
        this.reloadErrorCount = reloadErrorCount;
        this.heartbeatErrorCount = heartbeatErrorCount;
        this.executionErrorCount = executionErrorCount;
        this.jobs = Map.copyOf(jobs);
    }
}
