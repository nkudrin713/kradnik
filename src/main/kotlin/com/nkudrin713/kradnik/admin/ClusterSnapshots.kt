package com.nkudrin713.kradnik.admin

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.queue.worker.ClusterRuntime
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.time.Instant

data class InstanceView(val id: String, val role: String, val version: String, val heartbeat: Instant, val listening: Boolean, val heapBytes: Long, val online: Boolean)

private data class Slot(val worker: WorkerView, val since: Long?)

@Component
class ClusterSnapshots(
    private val jobs: JobStore,
    private val runtime: AdminRuntime,
    private val statistics: AdminStatistics,
    private val cluster: ClusterRuntime,
    private val jdbc: JdbcTemplate,
    private val env: Environment,
) {
    private val mapper = jacksonObjectMapper()
    private val role = env.getProperty("kradnik.role", "ALL")
    private val version = env.getProperty("bot.version", "dev")

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 5000)
    fun publish() {
        if (!env.getProperty("download.worker.enabled", Boolean::class.java, true)) return
        val workers = runtime.snapshot().workers.map { Slot(it.copy(since = null), it.since?.toEpochMilli()) }
        val vm = Runtime.getRuntime()
        cluster.databaseActivity.record {
            jdbc.update(
                """INSERT INTO worker_instances(instance_id, role, version, listening, heap_bytes, snapshot) VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT(instance_id) DO UPDATE SET heartbeat = now(), listening = excluded.listening,
                   heap_bytes = excluded.heap_bytes, snapshot = excluded.snapshot""",
                jobs.instanceId,
                role,
                version,
                cluster.listening,
                vm.totalMemory() - vm.freeMemory(),
                mapper.writeValueAsString(workers),
            )
        }
        if (role == "WORKER") statistics.flush()
    }

    fun merge(snapshot: DashboardSnapshot): DashboardSnapshot {
        val workers = snapshot.runtime.workers.toMutableList()
        val instances = jdbc.query(
            """SELECT *, heartbeat > now() - interval '25 seconds' AS online
               FROM worker_instances WHERE heartbeat > now() - interval '10 minutes' ORDER BY instance_id""",
        ) { rs, _ ->
            val id = rs.getString("instance_id").take(8)
            val online = rs.getBoolean("online")
            if (online && rs.getString("role") == "WORKER") {
                mapper.readValue<List<Slot>>(rs.getString("snapshot")).forEach {
                    workers += it.worker.copy(id = "$id/${it.worker.id}", since = it.since?.let(Instant::ofEpochMilli))
                }
            }
            InstanceView(id, rs.getString("role"), rs.getString("version"), rs.getTimestamp("heartbeat").toInstant(), rs.getBoolean("listening"), rs.getLong("heap_bytes"), online)
        }
        return snapshot.copy(runtime = snapshot.runtime.copy(workers = workers), instances = instances)
    }
}

@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["kradnik.role"], havingValue = "WORKER")
class WorkerStatisticsConfiguration {
    @org.springframework.context.annotation.Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(AdminStatisticsStore::class)
    fun workerStatisticsStore(jdbc: JdbcTemplate) = AdminStatisticsStore(jdbc)
}
