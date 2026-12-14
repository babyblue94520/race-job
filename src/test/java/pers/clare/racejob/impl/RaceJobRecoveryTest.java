package pers.clare.racejob.impl;

import org.junit.jupiter.api.Test;
import pers.clare.racejob.RaceJobEventBus;
import pers.clare.racejob.RaceJobProperties;
import pers.clare.racejob.RaceJobStore;
import pers.clare.racejob.constant.RaceJobState;
import pers.clare.racejob.exception.RaceJobException;
import pers.clare.racejob.vo.RaceJob;
import pers.clare.racejob.vo.RaceJobStatus;

import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RaceJobRecoveryTest {
    private static final RaceJob JOB = RaceJob.builder().group("billing").name("close").key("close").build();
    private final RaceJobProperties properties = new RaceJobProperties();
    private final RaceJobStore store = mock(RaceJobStore.class);
    private final RaceJobSchedulerImpl scheduler = new RaceJobSchedulerImpl(properties, store);

    @Test
    void retriesAtNextCronAfterSqlTimeoutWithoutWaitingForReload() throws Exception {
        var job = JOB.toBuilder().cron("* * * * * ?").build();
        var ran = new CountDownLatch(1);
        properties.setReloadInterval(Duration.ofHours(1));
        load(job);
        when(store.compete(anyString(), eq(job.toKey()), anyLong(), anyLong()))
                .thenThrow(new RaceJobException(new SQLTimeoutException()))
                .thenReturn(1, 0);
        scheduler.registerHandler(job.getKey(), ignored -> ran.countDown());
        try {
            scheduler.run();
            assertTrue(ran.await(5, TimeUnit.SECONDS));
            assertEquals(1, scheduler.getMetricsProvider().getStats().getExecutionErrorCount());
        } finally {
            scheduler.destroy();
        }
    }

    @Test
    void skipsLocalOverlapAndContinuesHeartbeatAfterAnExceptionWithOneWorker() throws Exception {
        var job = JOB.toBuilder().cron("* * * * * ?").build();
        var firstHeartbeat = new CountDownLatch(1);
        var nextHeartbeat = new CountDownLatch(1);
        var enteredHandler = new CountDownLatch(1);
        var finishHandler = new CountDownLatch(1);
        properties.setThreadCount(1);
        properties.setUpdateActiveInterval(Duration.ofMillis(50));
        load(job);
        when(store.compete(anyString(), eq(job.toKey()), anyLong(), anyLong())).thenReturn(1, 0);
        doAnswer(call -> {
            firstHeartbeat.countDown();
            throw new RaceJobException("heartbeat failure");
        }).doAnswer(call -> {
            nextHeartbeat.countDown();
            return null;
        }).when(store).updateActive(anyString(), any(RaceJob.class), anyLong(), anyLong());
        scheduler.registerHandler(job.getKey(), ignored -> {
            enteredHandler.countDown();
            finishHandler.await();
        });
        try {
            scheduler.run();
            assertTrue(enteredHandler.await(4, TimeUnit.SECONDS));
            scheduler.execute(job.toKey());
            verify(store, never()).competeRequested(anyString(), eq(job.toKey()), anyLong(), anyLong(), anyLong());
            assertTrue(firstHeartbeat.await(3, TimeUnit.SECONDS));
            assertTrue(nextHeartbeat.await(3, TimeUnit.SECONDS));
            assertEquals(1, scheduler.getMetricsProvider().getStats().getHeartbeatErrorCount());
        } finally {
            finishHandler.countDown();
            scheduler.destroy();
        }
    }

    @Test
    void validatesRequiredValuesAtBuildTime() {
        var missingGroup = JOB.toBuilder().group(null);
        var missingVersion = JOB.toBuilder().version(null);
        var missingData = JOB.toBuilder().data(null);
        assertThrows(NullPointerException.class, missingGroup::build);
        assertThrows(NullPointerException.class, missingVersion::build);
        assertThrows(NullPointerException.class, missingData::build);
        assertEquals(1, JOB.toBuilder().build().getVersion());
        assertNull(JOB.toBuilder().timezone(null).build().getTimezone());
    }

    @Test
    void finishesWithTheClaimedKeyWhenTheHandlerRenamesTheJob() {
        var job = JOB.toBuilder().build();
        var claimedKey = job.toKey();
        load(job);
        when(store.find(anyString(), eq(claimedKey))).thenReturn(null, job);
        when(store.competeRequested(anyString(), eq(claimedKey), anyLong(), anyLong(), anyLong())).thenReturn(1);
        scheduler.add(job);
        scheduler.registerHandler(job.getKey(), current -> current.setName("renamed"));

        scheduler.execute(claimedKey);

        verify(store).finish(anyString(), eq(claimedKey), anyLong(), anyLong());
    }

    @Test
    void doesNotPublishCompletionAfterLosingOwnership() {
        RaceJobEventBus eventBus = mock(RaceJobEventBus.class);
        var clustered = new RaceJobSchedulerImpl(properties, store, eventBus);
        @SuppressWarnings("unchecked")
        var listener = org.mockito.ArgumentCaptor.forClass(Consumer.class);
        load(JOB);
        when(store.find(anyString(), eq(JOB.toKey()))).thenReturn(JOB);
        when(store.competeRequested(anyString(), eq(JOB.toKey()), anyLong(), anyLong(), anyLong())).thenReturn(1);
        when(store.finish(anyString(), eq(JOB.toKey()), anyLong(), anyLong())).thenReturn(0);
        clustered.registerHandler(JOB.getKey(), ignored -> {});
        clustered.afterPropertiesSet();
        verify(eventBus).listen(listener.capture());
        @SuppressWarnings("unchecked")
        Consumer<String> receive = listener.getValue();
        receive.accept(pers.clare.racejob.constant.RaceEventType.CHANGE + "\nbilling\nclose");
        receive.accept(pers.clare.racejob.constant.RaceEventType.EXECUTE + "\nbilling\nclose\n100");

        verify(eventBus, never()).send(anyString());
        assertEquals(1, clustered.getMetricsProvider().getStats().getExecutionErrorCount());
        assertEquals(1, clustered.getMetricsProvider().getStats().getJobs().get(JOB.toKey()).getSuccessCount());
    }

    private void load(RaceJob job) {
        when(store.findAll(anyString())).thenReturn(List.of(job));
        when(store.getStatus(anyString(), eq(job.toKey())))
                .thenReturn(new RaceJobStatus(RaceJobState.WAITING, 0L, 0L, true));
        when(store.finish(anyString(), eq(job.toKey()), anyLong(), anyLong())).thenReturn(1);
    }
}
