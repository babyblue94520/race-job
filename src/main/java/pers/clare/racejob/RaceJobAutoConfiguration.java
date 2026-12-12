package pers.clare.racejob;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import pers.clare.racejob.impl.JdbcRaceJobStoreImpl;
import pers.clare.racejob.impl.RaceJobSchedulerImpl;

import javax.sql.DataSource;

@AutoConfiguration
@ConditionalOnBean(RaceJobProperties.class)
public class RaceJobAutoConfiguration {

    @Bean("raceJobScheduler")
    @ConditionalOnMissingBean(RaceJobScheduler.class)
    RaceJobScheduler configureRaceJobScheduler(
            RaceJobProperties jobProperties
            , RaceJobStore jobStore
            , ObjectProvider<RaceJobEventBus> jobEventService
    ) {
        return raceJobScheduler(jobProperties, jobStore, jobEventService.getIfAvailable());
    }

    public RaceJobScheduler raceJobScheduler(RaceJobProperties jobProperties, RaceJobStore jobStore,
                                             RaceJobEventBus jobEventService) {
        return new RaceJobSchedulerImpl(jobProperties, jobStore, jobEventService);
    }

    @Bean("jobStore")
    @ConditionalOnMissingBean(RaceJobStore.class)
    RaceJobStore configureJobStore(DataSource dataSource, RaceJobProperties properties) {
        return new JdbcRaceJobStoreImpl(dataSource, properties.getLockQueryTimeoutSeconds());
    }

    public RaceJobStore jobStore(DataSource dataSource) {
        return new JdbcRaceJobStoreImpl(dataSource);
    }
}
