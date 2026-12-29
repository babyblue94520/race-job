# Race Job (輕量級分散式任務調度框架)

Race Job 是為多實例 Spring Boot 服務設計的 Java 排程函式庫。任務定義和執行狀態儲存在共用資料庫。各節點註冊自己能執行的 handler，並透過帶條件的資料庫更新取得執行權。

---

## 📌 核心功能

- **執行期間可更新任務定義。** 多個任務可以共用同一個 handler，各自設定 cron、時區和參數。更新時會檢查版本，避免舊設定覆蓋新版。
- **透過資料庫取得與回收執行權。** 預設 JDBC 實作將單一任務的排程、執行狀態和心跳存於同一列。執行權過期後，下一個符合條件的請求可接手，原節點的狀態回寫則會被拒絕。
- **在任務定義中設定依賴。** 透過 `dependsKey` 指定上游任務。上游 handler 成功且完成狀態寫回後，才觸發下游任務。
- **管理與執行節點分開部署。** 啟動管理節點時可設定 `race-job.execution-enabled: false`，由執行節點負責跑任務。也可接上 `RaceJobEventBus`，跨節點廣播任務變更、手動執行請求和完成事件。
- **內建執行統計。** 可查詢各任務的 handler 次數和耗時，以及排程流程錯誤。handler 成功但完成狀態寫回失敗時，兩種結果都會反映在統計中。[取得任務運作統計](#取得任務運作統計)

### Race Job 與 Quartz

兩者都能在叢集部署中透過共用資料庫協調排程。Race Job 將 cron 和依賴設定放在任務定義中。Quartz 將任務與觸發器分開，適合同一任務需要多個觸發器、依行事曆排除特定日期，或自訂錯過排程後的處理方式。[Quartz 叢集](https://www.quartz-scheduler.org/documentation/quartz-2.4.x/configuration/ConfigJDBCJobStoreClustering.html) · [Quartz 觸發器與行事曆](https://www.quartz-scheduler.org/documentation/quartz-2.3.0/tutorials/tutorial-lesson-04.html) · [Quartz 錯過觸發時的處理策略](https://www.quartz-scheduler.org/documentation/quartz-2.3.0/tutorials/tutorial-lesson-06.html)

---

## 📘 架構概覽

### 排程觸發後如何執行

排程器會定期從共用資料庫載入任務設定。各執行節點依任務的 `key` 註冊 handler。到了 Cron 排程時間，符合執行條件的節點會競爭這一輪的執行權。

```mermaid
flowchart TD
    Trigger("到達 Cron 排程時間") --> Claim{"本節點是否透過資料庫<br/>樂觀鎖取得執行權？"}
    Claim -->|是| Run["執行 handler"] --> Finish["記錄結束時間並重設任務狀態"]
    Claim -->|否| Skip["本節點略過這一輪"]

    classDef trigger fill:#dbeafe,stroke:#2563eb,color:#172554
    classDef decision fill:#fef3c7,stroke:#b45309,color:#451a03
    classDef action fill:#dcfce7,stroke:#15803d,color:#052e16
    classDef skip fill:#f1f5f9,stroke:#64748b,color:#0f172a
    class Trigger trigger
    class Claim decision
    class Run,Finish action
    class Skip skip
```

資料庫的執行權保護的是排程器狀態。若故障後可能再次嘗試執行，且 handler 的業務操作只能發生一次，請使用冪等鍵。

---

## 🧩 系統需求

請依應用程式的 Spring Boot 版本選擇 Race Job。

| Spring Boot | Race Job 所需的最低 Java 版本 | Race Job 版本                     |
| --- | --- |---------------------------------|
| 2.7.x | 11 | Maven Central 的 `2.1.0-RELEASE` |
| 3.5.x | 17 | Maven Central 的 `3.1.0-RELEASE` |
| 4.2.x | 17 | Maven Central 的 `4.1.0-RELEASE` |

## 🚀 快速上手

### 1. 添加依賴

下方範例使用支援 Spring Boot 4.2 的發行版。Spring Boot 2.7 或 3.5 請使用上表對應的版本。

```xml
<dependency>
    <groupId>io.github.babyblue94520</groupId>
    <artifactId>race-job</artifactId>
    <version>4.1.0-RELEASE</version>
</dependency>
```

### 2. 環境配置 (application.yml)

```yaml
race-job:
  instance: raceJobScheduler     # 實例名稱
  reload-interval: 60000         # 資料庫同步週期
  thread-count: 20               # 任務執行緒池大小
  lock-query-timeout-seconds: 3   # 搶鎖及回收逾期鎖的 JDBC SQL 逾時，0 表示停用
  check-wait-time: 1000          # 任務搶佔後的等待確認時間
  update-active-interval: 60000  # 執行中任務的活性檢索頻率
  execution-enabled: true        # 僅管理任務的節點設為 false
  abort-on-error: true           # 發生異常時是否自動移除 Handler
  shutdown-timeout: 20000        # 關閉時等待執行中 handler 自然結束的上限，逾時才中斷
```

自行建立 JDBC job store 時，可用 `new JdbcRaceJobStoreImpl(dataSource, properties.getLockQueryTimeoutSeconds())` 套用設定。

### 3. 啟用 Race Job

```java
@EnableRaceJob
@Configuration
public class RaceJobConfig {
}
```

---

## 🛠 任務管理

### 建立與更新任務

*   **建立 (Create)**：若任務不存在則建立；若已存在且版本號相同，則不執行任何動作。
*   **更新 (Update)**：必須增加 `version` (版本號) 才會觸發資料庫更新。
*   **注意**：`enabled` 狀態無法透過 `add()` 方法修改，請使用 `enable()` / `disable()` 方法。停用的任務不會由 cron 或上游完成觸發，但仍可用 `execute()` 手動執行。

```java
@Autowired
private RaceJobScheduler scheduler;

// 建立任務
scheduler.add(RaceJob.builder()
        .group("group1").name("job1").key("job-key-1")
        .cron("0/5 * * * * ?")
        .version(1)
        .build());

// 更新任務 (需增加 version)
scheduler.add(RaceJob.builder()
        .group("group1").name("job1").key("job-key-1")
        .version(2)
        .cron("0/10 * * * * ?")
        .build());

// 控制開關
scheduler.enable(new RaceJobKey("group1", "job1"));
scheduler.disable(new RaceJobKey("group1", "job1"));
```

### 註冊處理器 (Handler)

```java
scheduler.registerHandler("job-key-1", (job) -> {
    System.out.println("正在執行任務: " + job.getName());
});
```

處理器會收到唯讀的 `RaceJobSnapshot`。`getScheduledTime()` 回傳 Unix epoch 毫秒。預設情況下，cron 任務取排定執行時間，手動任務取請求時間，相依任務取上游任務的開始時間。

`job.data` 的鍵只支援 `String`，值只支援非空值（非 `null`）的 `String` 或 Java 基本型別的包裝類別（`Boolean`、`Byte`、`Short`、`Integer`、`Long`、`Float`、`Double`、`Character`）。例如 `.data(Map.of("currency", "TWD", "limit", 100))`。從 JSON 讀回後，字元會轉成字串，數值的包裝型別也可能改變。可透過 `Number` 取值，例如 `((Number) job.getData().get("limit")).intValue()`。

呼叫 `scheduler.execute(jobKey, scheduledTime)` 會立即觸發任務，並將指定的 Unix epoch 毫秒傳給處理器。手動觸發仍以請求時間去重。分散式模式下，執行節點需支援此重載使用的事件類型，才能處理這些請求。

### 任務依賴 (Workflow)

將 `dependsKey` 設為上游任務的 handler key。此例中的 `job-key-1` 是上一段範例註冊的 handler，`report` 則用於下游任務。

```java
scheduler.registerHandler("report", job -> {
    // 產生報表。
});

scheduler.add(RaceJob.builder()
        .group("billing")
        .name("daily-report")
        .key("report")
        .dependsKey("job-key-1")
        .build());
```

上游每次完成都會觸發下游，除非下游在該次完成之後已經開始執行過。上游完成時若下游仍在執行，該次觸發會略過，因為排程器不會讓同一個任務重疊執行。`dependsKey` 設為任務自己的 handler key 時，不會觸發自己。

---

## 🌐 分散式模式 (Event Service)

執行節點透過共用資料庫協調排程，並定期重新載入任務定義。需要跨節點廣播任務變更、手動執行請求和完成事件時，可用應用程式的訊息系統實作 `RaceJobEventBus`。

### 各節點收到事件後的動作

```mermaid
flowchart LR
    Change("CHANGE") --> Reload["重新載入異動的任務"]
    Execute("EXECUTE") --> Manual["競爭手動指定任務的執行權"]
    Complete("COMPLETE") --> Dependents["找出依賴任務並競爭執行權"]

    classDef event fill:#dbeafe,stroke:#2563eb,color:#172554
    classDef action fill:#dcfce7,stroke:#15803d,color:#052e16
    class Change,Execute,Complete event
    class Reload,Manual,Dependents action
```

有設定事件匯流排時，handler 成功且排程器完成狀態寫回後，才會發送 `COMPLETE`。手動觸發與依賴任務也透過資料庫取得執行權。由事件觸發的 handler 使用 `race-job.thread-count` 執行緒池，所有執行緒都忙碌時，手動請求會排隊等候。

**從 4.1.0 或更早版本升級**：`COMPLETE` 的訊息格式已改變，新舊版本無法讀取對方的格式。請先停止共用同一個事件匯流排的所有節點，包含設定 `race-job.execution-enabled: false` 的管理節點，再啟動新版本。退回舊版時也一樣。若訊息系統會保留未送達的訊息，請在節點停止期間清除舊訊息。新舊版本混用時，事件監聽器會拋出例外，下游任務也會漏觸發。沒有設定事件匯流排的節點不受影響。

---

## 取得任務運作統計

注入 `RaceJobScheduler` 後，透過 `getMetricsProvider().getStats()` 讀取本節點的統計快照。例如，可從定期監控任務呼叫 `report(scheduler)`，並將 `billing` 和 `settlement` 換成實際的任務群組與名稱。自訂 scheduler 可覆寫 `getMetricsProvider()` 提供統計，預設回傳 `null`。

```java
import pers.clare.racejob.RaceJobScheduler;
import pers.clare.racejob.metrics.JobExecutionStats;
import pers.clare.racejob.metrics.RaceJobMetricsProvider;
import pers.clare.racejob.metrics.RaceJobStats;
import pers.clare.racejob.vo.RaceJobKey;

public class RaceJobMonitor {
    public void report(RaceJobScheduler scheduler) {
        RaceJobMetricsProvider provider = scheduler.getMetricsProvider();
        if (provider == null) {
            return;
        }

        RaceJobStats stats = provider.getStats();
        System.out.printf("scheduler running=%b, execution errors=%d%n",
                stats.isSchedulerRunning(), stats.getExecutionErrorCount());

        JobExecutionStats job = stats.getJobs().get(new RaceJobKey("billing", "settlement"));
        if (job != null) {
            System.out.printf("running=%d, succeeded=%d, failed=%d%n",
                    job.getRunningCount(), job.getSuccessCount(), job.getFailureCount());
        }
    }
}
```

| 資料 | 說明 |
| --- | --- |
| `schedulerRunning` | 本機排程 executor 是否正在運作 |
| `reloadErrorCount`、`heartbeatErrorCount`、`executionErrorCount` | 本機重新載入、心跳更新及執行流程錯誤的累計次數 |
| `jobs` | 依任務的 `group` 和 `name` 提供目前本機追蹤的任務統計 |
| 每個任務的 `runningCount`、`successCount`、`failureCount` | 正在執行的 handler 數，以及 handler 成功、失敗的累計次數 |
| 每個任務的 `totalDurationNanos`、`lastCompletedTime`、`lastSuccessTime` | handler 的累計耗時（奈秒）、最近完成及最近成功時間（Unix epoch 毫秒，尚未發生時為 0） |
| 每個任務的 `executionCounts` | 每次呼叫 handler 累計一筆，依 handler 結果和完成狀態寫入結果分組。寫入結果有 `RECORDED`（已寫回）、`WRITE_ERROR`（寫回出錯）、`CLAIM_LOST`（認領已失效）及 `NOT_ATTEMPTED`（未嘗試寫回）。 |

只有取得執行權並實際呼叫 handler 的節點會累計該次執行。若 handler 成功但資料庫寫回失敗，handler 成功次數和執行流程錯誤次數都會增加。任務從本機排程器移除後，其統計也會移除。統計保存在記憶體中，重啟後重新累計。

匯出到 Micrometer 或 Prometheus 時，請從每個節點定期讀取最新快照。`runningCount` 可當作即時值（gauge），成功與失敗次數則是可能歸零的累計值。若取樣期間有任務完成且計數器未歸零，可用 `totalDurationNanos` 的增量除以 `successCount` 和 `failureCount` 的增量總和，得到以奈秒計的平均 handler 耗時。

---

## 優雅關閉

應用程式關閉時，排程器會先停止取得新任務，並等待執行中的 handler 結束且寫回完成狀態。之後 Spring 才會關閉資料來源、訊息連線等 Bean，因此 handler 在返回前都能正常使用它們。

超過 `race-job.shutdown-timeout` 仍在執行的 handler 會被中斷，並再有 5 秒可以結束。請將上限設為需要保護的最長執行時間。Spring Boot 會等這段時間結束才停止 Web 伺服器，因此平台的強制終止時限（例如 Kubernetes 的 `terminationGracePeriodSeconds`）要大於 `race-job.shutdown-timeout`、上述 5 秒與 `spring.lifecycle.timeout-per-shutdown-phase` 的總和。程序若被強制終止就無法寫回完成狀態，其他節點要等心跳過期後才能接手。

請勿在 handler 內關閉應用程式 context 或呼叫 `System.exit()`，否則關閉流程會一直等待該 handler 本身，直到逾時。

---

## 💾 資料庫結構 (MySQL)

由 4.1.0 或更早版本建立的資料表，`timezone` 欄位只有 10 個字元，無法存入 `Asia/Taipei` 等名稱。使用較長的時區名稱前請先加寬欄位，函式庫不會修改既有資料表。

```sql
ALTER TABLE `race_job` MODIFY `timezone` varchar(64) NOT NULL DEFAULT '';
```

```sql
CREATE TABLE IF NOT EXISTS `race_job`
(
    `instance`              varchar(100)    NOT NULL DEFAULT '',
    `group`                 varchar(100)    NOT NULL DEFAULT '',
    `name`                  varchar(100)    NOT NULL DEFAULT '',
    `key`                   varchar(100)    NOT NULL DEFAULT '',
    `version`               int             NOT NULL DEFAULT 1,
    `timezone`              varchar(64)     NOT NULL DEFAULT '',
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
