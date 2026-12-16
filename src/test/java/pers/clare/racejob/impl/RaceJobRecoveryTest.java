package pers.clare.racejob.impl;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import pers.clare.racejob.RaceJobEventBus;
import pers.clare.racejob.RaceJobProperties;
import pers.clare.racejob.RaceJobStore;
import pers.clare.racejob.constant.RaceEventType;
import pers.clare.racejob.constant.RaceJobState;
import pers.clare.racejob.exception.RaceJobException;
import pers.clare.racejob.vo.RaceJob;
import pers.clare.racejob.vo.RaceJobEntity;
import pers.clare.racejob.vo.RaceJobSnapshot;
import pers.clare.racejob.vo.RaceJobStatus;

import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
        var snapshot = new AtomicReference<RaceJobSnapshot>();
        properties.setReloadInterval(Duration.ofHours(1));
        load(job);
        when(store.compete(anyString(), eq(job.toKey()), anyLong(), anyLong()))
                .thenThrow(new RaceJobException(new SQLTimeoutException()))
                .thenReturn(1, 0);
        scheduler.registerHandler(job.getKey(), current -> {
            snapshot.set(current);
            ran.countDown();
        });
        try {
            scheduler.run();
            assertTrue(ran.await(5, TimeUnit.SECONDS));
            assertEquals(0L, snapshot.get().getScheduledTime() % 1000);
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
        }).when(store).updateActive(anyString(), any(RaceJobEntity.class), anyLong(), anyLong());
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
    void reusesKeysUntilTheJobIdentityChanges() {
        var job = JOB.toBuilder().build();
        var original = job.toKey();
        assertSame(original, job.toKey());
        job.setGroup("reports");
        var regrouped = job.toKey();
        assertEquals("reports", regrouped.getGroup());
        assertEquals("billing", original.getGroup());
        job.setName("daily");
        assertEquals("daily", job.toKey().getName());
        assertEquals("close", regrouped.getName());
        assertSame(job.toKey(), job.toKey());
        var entity = RaceJobSchedulerImpl.toEntity(job);
        assertSame(entity.toKey(), entity.toKey());
    }

    @Test
    void passesDetachedReadOnlyJobDataAndFinishesWithTheClaimedKey() {
        var data = new LinkedHashMap<String, Object>();
        data.put("currency", "TWD");
        data.put("flag", true);
        data.put("code", 'A');
        data.put("byte", (byte) 1);
        data.put("short", (short) 2);
        data.put("int", 3);
        data.put("long", 4L);
        data.put("float", 5.5f);
        data.put("double", 6.5);
        var job = JOB.toBuilder().data(data).build();
        var claimedKey = job.toKey();
        var received = new AtomicReference<RaceJobSnapshot>();
        load(job);
        when(store.find(anyString(), eq(claimedKey))).thenReturn(null, RaceJobSchedulerImpl.toEntity(job));
        when(store.competeRequested(anyString(), eq(claimedKey), anyLong(), anyLong(), anyLong())).thenReturn(1);
        scheduler.add(job);
        scheduler.registerHandler(job.getKey(), received::set);

        scheduler.execute(claimedKey);

        var snapshot = received.get();
        job.setName("renamed");
        data.clear();
        assertEquals(claimedKey, snapshot.toKey());
        assertSame(snapshot.toKey(), snapshot.toKey());
        assertEquals(Map.of("currency", "TWD", "flag", true, "code", "A", "byte", 1, "short", 2,
                "int", 3, "long", 4, "float", 5.5, "double", 6.5), snapshot.getData());
        assertThrows(UnsupportedOperationException.class, snapshot.getData()::clear);
        verify(store).competeRequested(anyString(), eq(claimedKey), eq(snapshot.getScheduledTime()), anyLong(), anyLong());
        verify(store).finish(anyString(), eq(claimedKey), eq(snapshot.getScheduledTime()), anyLong());
    }

    @Test
    void invalidStoredJsonReleasesClaimAndKeepsHandlerForCorrectedDefinition() {
        properties.setAbortOnError(true);
        var key = JOB.toKey();
        var malformed = new RaceJobEntity("billing", "close", "close", 1, "", "", "", "", true, "{");
        var corrected = JOB.toBuilder().version(2).data(Map.of("limit", 42)).build();
        load(JOB);
        when(store.find(anyString(), eq(key))).thenReturn(malformed, RaceJobSchedulerImpl.toEntity(corrected));
        when(store.competeRequested(anyString(), eq(key), anyLong(), anyLong(), anyLong())).thenReturn(1);
        var received = new AtomicReference<RaceJobSnapshot>();
        scheduler.registerHandler(JOB.getKey(), received::set);

        scheduler.enable(key);
        scheduler.execute(key);
        assertNull(received.get());
        verify(store).finish(anyString(), eq(key), anyLong(), anyLong());

        scheduler.enable(key);
        scheduler.execute(key);
        assertEquals(corrected.getData(), received.get().getData());
    }

    @Test
    void manuallyRunsWithAnExplicitHistoricalScheduledTime() {
        var jobKey = JOB.toKey();
        var received = new AtomicReference<RaceJobSnapshot>();
        load(JOB);
        when(store.find(anyString(), eq(jobKey))).thenReturn(null, RaceJobSchedulerImpl.toEntity(JOB));
        when(store.competeRequested(anyString(), eq(jobKey), anyLong(), anyLong(), anyLong())).thenReturn(1);
        scheduler.add(JOB);
        scheduler.registerHandler(JOB.getKey(), received::set);

        long scheduledTime = 100L;
        scheduler.execute(jobKey, scheduledTime);

        assertEquals(scheduledTime, received.get().getScheduledTime());
        var requestTime = ArgumentCaptor.forClass(Long.class);
        verify(store).competeRequested(anyString(), eq(jobKey), requestTime.capture(), anyLong(), anyLong());
        assertTrue(requestTime.getValue() > scheduledTime);
        verify(store).finish(anyString(), eq(jobKey), eq(requestTime.getValue()), anyLong());
    }

    @Test
    void preservesExplicitScheduledTimeAndDeduplicationOnTheEventBus() {
        RaceJobEventBus eventBus = mock(RaceJobEventBus.class);
        var clustered = new RaceJobSchedulerImpl(properties, store, eventBus);
        var jobKey = JOB.toKey();
        var received = new AtomicReference<RaceJobSnapshot>();
        load(JOB);
        when(store.find(anyString(), eq(jobKey))).thenReturn(RaceJobSchedulerImpl.toEntity(JOB));
        when(store.competeRequested(anyString(), eq(jobKey), anyLong(), anyLong(), anyLong())).thenReturn(1, 0);
        clustered.registerHandler(JOB.getKey(), received::set);
        clustered.afterPropertiesSet();
        @SuppressWarnings("unchecked")
        var listener = ArgumentCaptor.forClass(Consumer.class);
        verify(eventBus).listen(listener.capture());
        @SuppressWarnings("unchecked")
        Consumer<String> receive = listener.getValue();
        receive.accept(RaceEventType.CHANGE + "\nbilling\nclose");

        long scheduledTime = Long.MAX_VALUE;
        clustered.execute(jobKey, scheduledTime);
        var event = ArgumentCaptor.forClass(String.class);
        verify(eventBus).send(event.capture());
        receive.accept(event.getValue());
        receive.accept(event.getValue());

        assertEquals(scheduledTime, received.get().getScheduledTime());
        var requestTimes = ArgumentCaptor.forClass(Long.class);
        verify(store, times(2)).competeRequested(anyString(), eq(jobKey), requestTimes.capture(), anyLong(), anyLong());
        assertNotEquals(scheduledTime, requestTimes.getValue().longValue());
        assertEquals(requestTimes.getAllValues().get(0), requestTimes.getValue());
        verify(store).finish(anyString(), eq(jobKey), eq(requestTimes.getValue()), anyLong());
    }

    @Test
    void doesNotPublishCompletionAfterLosingOwnership() {
        RaceJobEventBus eventBus = mock(RaceJobEventBus.class);
        var clustered = new RaceJobSchedulerImpl(properties, store, eventBus);
        @SuppressWarnings("unchecked")
        var listener = org.mockito.ArgumentCaptor.forClass(Consumer.class);
        load(JOB);
        when(store.find(anyString(), eq(JOB.toKey()))).thenReturn(RaceJobSchedulerImpl.toEntity(JOB));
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
        when(store.findAll(anyString())).thenReturn(List.of(RaceJobSchedulerImpl.toEntity(job)));
        when(store.getStatus(anyString(), eq(job.toKey())))
                .thenReturn(new RaceJobStatus(RaceJobState.WAITING, 0L, 0L, true));
        when(store.finish(anyString(), eq(job.toKey()), anyLong(), anyLong())).thenReturn(1);
    }
}
