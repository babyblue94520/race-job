package pers.clare.racejob;


import pers.clare.racejob.function.RaceJobHandler;
import pers.clare.racejob.metrics.RaceJobMetricsProvider;
import pers.clare.racejob.vo.RaceJob;
import pers.clare.racejob.vo.RaceJobKey;

import java.util.List;

@SuppressWarnings("unused")
public interface RaceJobScheduler {

    String getInstance();

    /** Returns the local statistics provider, or null if this implementation does not collect statistics. */
    default RaceJobMetricsProvider getMetricsProvider() {
        return null;
    }

    List<RaceJob> findAll();

    List<RaceJob> findAll(String group);

    RaceJob find(RaceJobKey jobKey);

    /**
     * create or modify job
     */
    void add(RaceJob job);

    void remove(RaceJobKey jobKey);

    /**
     * start job
     */
    void enable(RaceJobKey jobKey);

    /**
     * stop job
     */
    void disable(RaceJobKey jobKey);

    /**
     * add job event executor
     */
    RaceJobHandler registerHandler(String key, RaceJobHandler handler);

    /**
     * remove job event executor
     */
    void unregisterHandler(String key);

    /**
     * executor job
     */
    void execute(RaceJobKey jobKey);

    /**
     * Triggers a job immediately and passes the supplied epoch-millisecond scheduled time to its handler.
     *
     * @throws UnsupportedOperationException if this scheduler implementation does not support a supplied time
     */
    default void execute(RaceJobKey jobKey, long scheduledTime) {
        throw new UnsupportedOperationException("This scheduler does not support a supplied scheduled time");
    }

}

