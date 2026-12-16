package pers.clare.racejob.impl;

import lombok.Getter;
import lombok.extern.log4j.Log4j2;
import pers.clare.racejob.vo.RaceJobEntity;

import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

@Log4j2
@Getter
class RaceJobContext {
    private volatile RaceJobEntity job;
    private ScheduledFuture<?> future;
    private volatile String cron;
    private volatile String timezone;
    private final AtomicBoolean executing = new AtomicBoolean();
    private volatile Long claimTime;
    private volatile long scheduleVersion = 0;

    private final RaceJobMetricsCollector.JobMetrics metrics = new RaceJobMetricsCollector.JobMetrics();

    synchronized void updateJob(RaceJobEntity job) {
        this.job = job;
        if (Objects.equals(this.cron, this.job.getCron())
            && Objects.equals(this.timezone, this.job.getTimezone())
            && this.job.getEnabled()
        ) {
            return;
        }
        this.stop();
        this.cron = this.job.getCron();
        this.timezone = this.job.getTimezone();
    }

    boolean needSchedule() {
        if (this.job == null || !this.job.getEnabled() || this.cron == null || this.cron.isEmpty()) return false;
        return this.future == null;
    }

    void stop() {
        ScheduledFuture<?> temp;
        synchronized (this) {
            temp = this.future;
            this.future = null;
            this.cron = null;
            this.timezone = null;
            this.scheduleVersion++;
        }
        if (temp == null) return;

        try {
            temp.cancel(false);
        } catch (Exception e) {
            log.warn(e.getMessage(), e);
        } finally {
            log.debug("Stopped old task.");
        }
    }

    void setFuture(ScheduledFuture<?> future) {
        this.future = future;
    }

    synchronized void clearFuture(long version) {
        if (scheduleVersion == version) {
            future = null;
        }
    }

    boolean tryExecute() {
        return executing.compareAndSet(false, true);
    }

    void start(long claimTime) {
        this.claimTime = claimTime;
    }

    void end() {
        claimTime = null;
        executing.set(false);
    }
}
