package pers.clare.racejob.function;

import pers.clare.racejob.vo.RaceJobSnapshot;

@FunctionalInterface
public interface RaceJobHandler {
    void execute(RaceJobSnapshot job) throws InterruptedException;
}
