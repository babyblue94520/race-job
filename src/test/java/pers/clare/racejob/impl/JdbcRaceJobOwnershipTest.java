package pers.clare.racejob.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import pers.clare.racejob.constant.RaceJobState;
import pers.clare.racejob.vo.RaceJobEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JdbcRaceJobOwnershipTest {
    private final RaceJobEntity job = new RaceJobEntity("billing", "close", "close", 1,
            "", "", "", "", true, "{}");
    private EmbeddedDatabase database;
    private JdbcRaceJobStoreImpl first;
    private JdbcRaceJobStoreImpl second;

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("schema/race-job/h2.sql").build();
        first = new JdbcRaceJobStoreImpl(database);
        second = new JdbcRaceJobStoreImpl(database);
        first.insert("scheduler", job, 0L);
    }

    @AfterEach
    void tearDown() {
        database.shutdown();
    }

    @Test
    void manualRequestsCannotOverlapLiveClaimsAndDuplicatesStayRejectedAfterCompletion() {
        var key = job.toKey();
        first.disable("scheduler", key);
        assertEquals(1, first.competeRequested("scheduler", key, 90L, 120L, 80L));
        assertEquals(RaceJobState.EXECUTING, second.getStatus("scheduler", key).getState());
        assertEquals(120L, second.getStatus("scheduler", key).getLastActiveTime());
        assertEquals(0, second.competeRequested("scheduler", key, 95L, 125L, 85L));
        assertEquals(1, first.finish("scheduler", key, 90L, 126L));
        assertEquals(0, second.competeRequested("scheduler", key, 90L, 130L, 90L));
        assertEquals(1, second.competeRequested("scheduler", key, 95L, 130L, 90L));
    }

    @Test
    void freshHeartbeatPreventsReclaimAndSupersededOwnerCannotWrite() {
        var key = job.toKey();
        assertEquals(1, first.compete("scheduler", key, 100L, 90L));
        first.updateActive("scheduler", job, 90L, 195L);
        assertEquals(0, second.reclaim("scheduler", key, 300L, 200L, 180L));
        assertEquals(1, second.reclaim("scheduler", key, 300L, 240L, 210L));
        first.updateActive("scheduler", job, 90L, 250L);
        assertEquals(240L, second.getStatus("scheduler", key).getLastActiveTime());
        assertEquals(0, first.finish("scheduler", key, 90L, 255L));
        assertEquals(RaceJobState.EXECUTING, second.getStatus("scheduler", key).getState());
        assertEquals(1, second.finish("scheduler", key, 240L, 260L));
    }

    @Test
    void aJobWithoutCronCanRecoverThroughALaterRequest() {
        var key = job.toKey();
        assertEquals(1, first.competeRequested("scheduler", key, 100L, 105L, 90L));
        assertEquals(1, second.competeRequested("scheduler", key, 120L, 150L, 110L));
        assertEquals(0, first.finish("scheduler", key, 100L, 160L));
        assertEquals(1, second.finish("scheduler", key, 120L, 160L));
    }
}
