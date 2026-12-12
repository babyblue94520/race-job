# Race Job

A lightweight and extensible Java scheduling library designed for distributed environments.  
By separating **job definition**, **job management**, and **job execution**, *race-job* ensures that in a multi-instance cluster **each job runs exactly once** using **RDB optimistic locking**.

If you implement `RaceJobEventBus`, the system automatically synchronizes job changes across nodes, enabling a fully **distributed scheduler**.

---

## 📌 Features

- **Cluster-safe job execution** — only one instance runs each job using RDB optimistic locking.
- **Clear separation of job management and execution**.
- **Extendable Event Service** for distributed message sync.
- **Cron scheduling, dependent jobs, dynamic job updates**.
- **Global Kill Switch** (`execution-enabled`) to pause execution engine on specific nodes.
- **No Quartz required** — simpler, safer, and easier to maintain.

---

## 📘 Architecture Overview

### Scheduled execution

The scheduler periodically loads job definitions from the shared database. Each execution node registers its handlers by job `key`. When a Cron trigger fires, eligible nodes compete for that scheduled run.

```mermaid
flowchart TD
    Trigger("Cron trigger fires") --> Claim{"Did this node claim the run<br/>with the database optimistic lock?"}
    Claim -->|Yes| Run["Run the handler"] --> Finish["Record end time and reset job state"]
    Claim -->|No| Skip["Skip this run on this node"]

    classDef trigger fill:#dbeafe,stroke:#2563eb,color:#172554
    classDef decision fill:#fef3c7,stroke:#b45309,color:#451a03
    classDef action fill:#dcfce7,stroke:#15803d,color:#052e16
    classDef skip fill:#f1f5f9,stroke:#64748b,color:#0f172a
    class Trigger trigger
    class Claim decision
    class Run,Finish action
    class Skip skip
```

## 🧩 Requirements

* Spring Boot 3.5.x
* Java 17+

## 🚀 Quick Start
1. Add Dependency

    Run `mvn install` in this repository to make the development snapshot available locally.

    ```xml
    
    <dependency>
        <groupId>io.github.babyblue94520</groupId>
        <artifactId>race-job</artifactId>
        <version>3.0.0-SNAPSHOT</version>
    </dependency>
    ```

2. Configuration (application.yml)

    ```yaml
    race-job:
      instance: raceJobScheduler
      reload-interval: 60000
      thread-count: 20 # default processors * 2
      lock-query-timeout-seconds: 3 # JDBC timeout for acquiring or reclaiming a lock (0 disables it)
      check-wait-time: 1000 # Wait time to check if a job is being processed
      update-active-interval: 60000 # The running job periodically updates its last active timestamp
      execution-enabled: true # If false, the scheduler engine will NOT start
      abort-on-error: true # If true, aborts the task on exception
    ```

    Applications that define their own JDBC job store can pass the setting to
    `new JdbcRaceJobStoreImpl(dataSource, properties.getLockQueryTimeoutSeconds())`.

3. Enable Race Job

    ```java
    
    @EnableRaceJob
    @Configuration
    public class RaceJobConfig {
    
    }
    ```

---

## 🛠 Job Management

### Create or Update a Job

*   **Create**: If the job (defined by group and name) does not exist, it is inserted into the database.
*   **Update**: If the job exists, it will only be updated if the provided `version` is **greater** than the current version in the database.
*   **Important**: The `enabled` state cannot be modified through the `add()` method. Use `enable()` or `disable()` instead.

```java
@Autowired
private RaceJobScheduler scheduler;

// Create a job
scheduler.add(RaceJob.builder()
        .group("group").name("name").key("key")
        .cron("* * * * * ?")
        .version(1)
        .build());

// Update a job (requires version increment)
scheduler.add(RaceJob.builder()
        .group("group").name("name").key("key")
        .version(2)
        .cron("0 0 * * * ?")
        .build());

// Control job status
scheduler.enable(new RaceJobKey("group", "name"));
scheduler.disable(new RaceJobKey("group", "name"));
```


🏃 Register Job Handler

Trigger handler by job key

```java
@Component
public class RaceJobHandlerRegister implements InitializingBean {

  @Autowired
  private RaceJobScheduler scheduler;
  
  @Override
  public void afterPropertiesSet() throws Exception {
      String key = "key";
      scheduler.registerHandler(key, (job) -> {
          // Do something
      });
  }
}
```
### 🔗 Creating Dependent Jobs

Jobs can be triggered after another job finishes.

```java
@EnableRaceJob
public class RaceJobConfig {

    @Autowired
    private RaceJobScheduler scheduler;

    @Override
    public void afterPropertiesSet() throws Exception {
        scheduler.add(RaceJob.builder()
                .group("after-group")
                .name("after-name")
                .dependsKey("key")
                .build());
    }
}
```

### 🌐 Enable Distributed Mode with Event Service

Implementing `RaceJobEventBus` allows job changes to be broadcast across all nodes, enabling full distributed synchronization.

### How each node handles events

```mermaid
flowchart LR
    Change("CHANGE") --> Reload["Reload the changed job"]
    Execute("EXECUTE") --> Manual["Try to claim the manually requested run"]
    Complete("COMPLETE") --> Dependents["Find and try to claim dependent jobs"]

    classDef event fill:#dbeafe,stroke:#2563eb,color:#172554
    classDef action fill:#dcfce7,stroke:#15803d,color:#052e16
    class Change,Execute,Complete event
    class Reload,Manual,Dependents action
```

A successful handler triggers `COMPLETE` when an event bus is configured. Manual and dependent runs use the same database claim mechanism as scheduled runs.

Example Implementation

**Example**

```java
import java.util.concurrent.CopyOnWriteArrayList;

@Log4j2
@Service
public class RaceJobEventBusImpl implements RaceJobEventBus {

    private static final List<Consumer<String>> listeners = new CopyOnWriteArrayList<>();
    private static final ExecutorService executor = Executors.newFixedThreadPool(1);

    @Override
    public void send(String body) {
        executor.submit(() -> {
            listeners.forEach(consumer -> consumer.accept(body));
        });
    }

    @Override
    public void listen(Consumer<String> listener) {
        listeners.add(listener);
    }
}
```

## 💾 Database Schema

### MySQL

```sql
CREATE TABLE IF NOT EXISTS `race_job`
(
    `instance`              varchar(100)    NOT NULL DEFAULT '',
    `group`                 varchar(100)    NOT NULL DEFAULT '',
    `name`                  varchar(100)    NOT NULL DEFAULT '',
    `key`                   varchar(100)    NOT NULL DEFAULT '',
    `version`               int             NOT NULL DEFAULT 1,
    `timezone`              varchar(10)     NOT NULL DEFAULT '',
    `description`           varchar(200)    NOT NULL DEFAULT '',
    `cron`                  varchar(200)    NOT NULL DEFAULT '',
    `depends_key`           varchar(100)    NOT NULL DEFAULT '',
    `prev_time`             bigint(13)      NOT NULL DEFAULT 0,
    `next_time`             bigint(13)      NOT NULL DEFAULT 0,
    `enabled`               tinyint(1)      NOT NULL DEFAULT 1,
    `state`                 int(1)          NOT NULL DEFAULT 0,
    `start_time`            bigint(13)      NOT NULL DEFAULT 0,
    `end_time`              bigint(13)      NOT NULL DEFAULT 0,
    `last_active_time`      bigint(13)      NOT NULL DEFAULT 0,
    `data`                  text            NULL,
    PRIMARY KEY (`instance`, `group`, `name`) USING BTREE
) ENGINE = InnoDB ROW_FORMAT = Dynamic;

```
