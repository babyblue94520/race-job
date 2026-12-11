package pers.clare.racejob.metrics;

public interface RaceJobMetricsProvider {
    /** Returns a snapshot of statistics for the local scheduler. */
    RaceJobStats getStats();
}
