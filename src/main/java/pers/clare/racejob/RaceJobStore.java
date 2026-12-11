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

    void delete(String instance, RaceJobKey jobKey);

    void enable(String instance, RaceJobKey jobKey);

    void disable(String instance, RaceJobKey jobKey);

    RaceJobStatus getStatus(String instance, RaceJobKey jobKey);

    int release(String instance, RaceJobKey jobKey, long nextTime);

    int compete(String instance, RaceJobKey jobKey
            , long nextTime, long startTime);

    /**
     * Used to execute instructions.
     */
    int compete(
            String instance, RaceJobKey jobKey
            , long startTime
    );

    int finish(String instance, RaceJobKey jobKey, long endTime);

}
