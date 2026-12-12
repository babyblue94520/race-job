package pers.clare.racejob;

import pers.clare.racejob.vo.RaceJob;
import pers.clare.racejob.vo.RaceJobKey;
import pers.clare.racejob.vo.RaceJobStatus;

import java.util.List;

@SuppressWarnings("UnusedReturnValue")
public interface RaceJobStore {
    List<RaceJob> findAll(String instance);

    List<RaceJob> findAll(String instance, String group);

    RaceJob find(String instance, RaceJobKey jobKey);

    void insert(String instance, RaceJob job, long nextTime);

    void update(String instance, RaceJob job, long nextTime);

    void updateActive(String instance, RaceJob job, long activeTime);

    /** Updates the heartbeat for the execution identified by its claim time. */
    default void updateActive(String instance, RaceJob job, long claimTime, long activeTime) {
        updateActive(instance, job, activeTime);
    }

    void delete(String instance, RaceJobKey jobKey);

    void enable(String instance, RaceJobKey jobKey);

    void disable(String instance, RaceJobKey jobKey);

    RaceJobStatus getStatus(String instance, RaceJobKey jobKey);

    int release(String instance, RaceJobKey jobKey, long nextTime);

    int compete(String instance, RaceJobKey jobKey
            , long nextTime, long startTime);

    /** Claims an expired scheduled execution. Stores should check expiration in the same write. */
    default int reclaim(String instance, RaceJobKey jobKey, long nextTime, long startTime, long activeBefore) {
        if (release(instance, jobKey, nextTime) == 0) return 0;
        return compete(instance, jobKey, nextTime, startTime);
    }

    /**
     * Used to execute instructions.
     */
    int compete(
            String instance, RaceJobKey jobKey
            , long startTime
    );

    /** Claims a manual or dependent execution using the request time for deduplication. */
    default int competeRequested(String instance, RaceJobKey jobKey, long requestTime, long activeTime, long activeBefore) {
        return compete(instance, jobKey, requestTime);
    }

    int finish(String instance, RaceJobKey jobKey, long endTime);

    /** Completes the execution identified by its claim time. */
    default int finish(String instance, RaceJobKey jobKey, long claimTime, long endTime) {
        return finish(instance, jobKey, endTime);
    }
}
