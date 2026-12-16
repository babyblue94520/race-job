package pers.clare.racejob.constant;

import lombok.experimental.UtilityClass;

@UtilityClass
public class RaceEventType {
    public static final int CHANGE = 1;
    public static final int COMPLETE = 2;
    public static final int EXECUTE = 3;
    public static final int EXECUTE_WITH_SCHEDULED_TIME = 4;
}
