package pers.clare.racejob.impl;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import pers.clare.racejob.RaceJobAutoConfiguration;
import pers.clare.racejob.RaceJobProperties;
import pers.clare.racejob.RaceJobScheduler;
import pers.clare.racejob.RaceJobStore;
import pers.clare.racejob.metrics.JobExecutionResult;
import pers.clare.racejob.metrics.JobExecutionStats;
import pers.clare.racejob.metrics.RaceJobMetricsProvider;
import pers.clare.racejob.vo.RaceJob;
import pers.clare.racejob.vo.RaceJobStatus;

import static pers.clare.racejob.metrics.JobExecutionResult.CompletionOutcome.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RaceJobMetricsTest {
    @Test
    void recordsOnlyExecutionsThatAcquireTheJob() {
        RaceJobProperties properties = new RaceJobProperties();
        RaceJobStore store = mock(RaceJobStore.class);
        RaceJob job = RaceJob.builder().group("billing").name("close").key("close").build();
        String instance = properties.getInstance();
        when(store.find(instance, job.toKey())).thenReturn(null, RaceJobSchedulerImpl.toEntity(job));
        when(store.getStatus(instance, job.toKey())).thenReturn(new RaceJobStatus(0, 0L, 0L, true));
        when(store.competeRequested(eq(instance), eq(job.toKey()), anyLong(), anyLong(), anyLong())).thenReturn(0, 1);
        when(store.finish(eq(instance), eq(job.toKey()), anyLong(), anyLong()))
                .thenReturn(1, 1).thenThrow(new IllegalStateException("completion write failure")).thenReturn(0);

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RaceJobAutoConfiguration.class))
                .withBean(RaceJobProperties.class, () -> properties)
                .withBean(RaceJobStore.class, () -> store)
                .run(context -> {
                    RaceJobScheduler scheduler = context.getBean(RaceJobScheduler.class);
                    RaceJobMetricsProvider metrics = scheduler.getMetricsProvider();
                    assertFalse(metrics.getStats().isSchedulerRunning());
                    scheduler.add(job);
                    scheduler.registerHandler(job.getKey(), ignored ->
                            assertEquals(1, metrics.getStats().getJobs().get(job.toKey()).getRunningCount()));

                    scheduler.execute(job.toKey());
                    JobExecutionStats before = metrics.getStats().getJobs().get(job.toKey());
                    assertEquals(0, before.getSuccessCount());
                    assertEquals(0, before.getFailureCount());
                    assertTrue(before.getExecutionCounts().isEmpty());
                    scheduler.execute(job.toKey());
                    scheduler.registerHandler(job.getKey(), ignored -> {
                        throw new IllegalStateException("handler failure");
                    });
                    scheduler.execute(job.toKey());

                    JobExecutionStats after = metrics.getStats().getJobs().get(job.toKey());
                    assertEquals(1, after.getSuccessCount());
                    assertEquals(1, after.getFailureCount());
                    assertEquals(0, after.getRunningCount());
                    assertTrue(after.getTotalDurationNanos() > 0);
                    assertTrue(after.getLastSuccessTime() > 0);
                    assertTrue(after.getLastCompletedTime() >= after.getLastSuccessTime());
                    assertEquals(0, before.getSuccessCount());
                    assertEquals(1, after.getExecutionCount(new JobExecutionResult(true, RECORDED)));
                    assertEquals(1, after.getExecutionCount(new JobExecutionResult(false, RECORDED)));

                    scheduler.registerHandler(job.getKey(), ignored -> {});
                    scheduler.execute(job.toKey());
                    scheduler.execute(job.toKey());
                    scheduler.registerHandler(job.getKey(), ignored -> {
                        throw new AssertionError("handler aborted");
                    });
                    assertThrows(AssertionError.class, () -> scheduler.execute(job.toKey()));

                    JobExecutionStats results = metrics.getStats().getJobs().get(job.toKey());
                    assertEquals(1, results.getExecutionCount(new JobExecutionResult(true, WRITE_ERROR)));
                    assertEquals(1, results.getExecutionCount(new JobExecutionResult(true, CLAIM_LOST)));
                    assertEquals(1, results.getExecutionCount(new JobExecutionResult(false, NOT_ATTEMPTED)));
                    assertEquals(5, results.getExecutionCounts().values().stream().mapToLong(Long::longValue).sum());
                    assertEquals(2, after.getExecutionCounts().size());
                    assertEquals(2, metrics.getStats().getExecutionErrorCount());

                    when(store.find(instance, job.toKey())).thenReturn(null);
                    scheduler.remove(job.toKey());
                    assertTrue(metrics.getStats().getJobs().isEmpty());
                });
    }
}
