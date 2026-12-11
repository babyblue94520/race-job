package pers.clare.racejob;


import org.springframework.lang.NonNull;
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

    @NonNull
    List<RaceJob> findAll();

    @NonNull
    List<RaceJob> findAll(@NonNull String group);

    RaceJob find(@NonNull RaceJobKey jobKey);

    /**
     * create or modify job
     */
    void add(@NonNull RaceJob job);

    void remove(@NonNull RaceJobKey jobKey);

    /**
     * start job
     */
    void enable(@NonNull RaceJobKey jobKey);

    /**
     * stop job
     */
    void disable(@NonNull RaceJobKey jobKey);

    /**
     * add job event executor
     */
    RaceJobHandler registerHandler(@NonNull String key, @NonNull RaceJobHandler handler);

    /**
     * remove job event executor
     */
    void unregisterHandler(@NonNull String key);

    /**
     * executor job
     */
    void execute(@NonNull RaceJobKey jobKey);

}

