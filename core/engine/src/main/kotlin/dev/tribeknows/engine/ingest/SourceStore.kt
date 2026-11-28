package dev.tribeknows.engine.ingest

import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.db.int
import dev.tribeknows.engine.db.long
import dev.tribeknows.engine.db.str
import dev.tribeknows.engine.db.strOrNull
import dev.tribeknows.protocol.Job
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.JobType
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.ScopeKind
import dev.tribeknows.protocol.Source
import dev.tribeknows.protocol.SourceFormat
import dev.tribeknows.protocol.SourceStatus
import java.sql.ResultSet

/** Таблицы `source` и `job`. */
class SourceStore(private val db: Db) {

    fun source(id: String): Source? = db.queryOne("SELECT * FROM source WHERE id = ?", id, map = ::source)

    fun sources(scope: Scope? = null, status: SourceStatus? = null): List<Source> {
        val where = buildList {
            if (scope != null) add("scope_kind = ? AND scope_id = ?")
            if (status != null) add("status = ?")
        }
        val args = buildList<Any?> {
            if (scope != null) { add(scope.kind); add(scope.id) }
            if (status != null) add(status)
        }
        val sql = "SELECT * FROM source" + (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) +
            " ORDER BY created_at DESC"
        return db.query(sql, *args.toTypedArray(), map = ::source)
    }

    fun sourcesOf(scopes: Collection<Scope>): List<Source> = scopes.flatMap { sources(it) }

    fun byHash(scope: Scope, sha256: String): Source? = db.queryOne(
        "SELECT * FROM source WHERE scope_kind = ? AND scope_id = ? AND sha256 = ?", scope.kind, scope.id, sha256, map = ::source,
    )

    fun byOriginalPath(scope: Scope, path: String): Source? = db.queryOne(
        "SELECT * FROM source WHERE scope_kind = ? AND scope_id = ? AND original_path = ?", scope.kind, scope.id, path, map = ::source,
    )

    fun queuedOf(jobId: String): List<Source> = db.query(
        "SELECT * FROM source WHERE job_id = ? AND status = ? ORDER BY created_at, id", jobId, SourceStatus.QUEUED, map = ::source,
    )

    fun insert(s: Source) {
        db.update(
            """INSERT INTO source(id, scope_kind, scope_id, file_name, format, original_path, stored_path, sha256, size_bytes,
               status, error, chunk_count, job_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            s.id, s.scope.kind, s.scope.id, s.fileName, s.format, s.originalPath, s.storedPath, s.sha256, s.sizeBytes,
            s.status, s.error, s.chunkCount, s.jobId, s.createdAt, s.updatedAt,
        )
    }

    fun save(s: Source): Source {
        val updated = s.copy(updatedAt = System.currentTimeMillis())
        db.update(
            """UPDATE source SET scope_kind = ?, scope_id = ?, file_name = ?, format = ?, original_path = ?, stored_path = ?,
               sha256 = ?, size_bytes = ?, status = ?, error = ?, chunk_count = ?, job_id = ?, updated_at = ? WHERE id = ?""",
            updated.scope.kind, updated.scope.id, updated.fileName, updated.format, updated.originalPath, updated.storedPath,
            updated.sha256, updated.sizeBytes, updated.status, updated.error, updated.chunkCount, updated.jobId, updated.updatedAt, updated.id,
        )
        return updated
    }

    fun delete(id: String) = db.update("DELETE FROM source WHERE id = ?", id)

    fun deleteScope(scope: Scope) = db.update("DELETE FROM source WHERE scope_kind = ? AND scope_id = ?", scope.kind, scope.id)

    // ---------- Задачи ----------

    fun job(id: String): Job? = db.queryOne("SELECT * FROM job WHERE id = ?", id, map = ::job)

    /** Активные задачи и последние завершённые. */
    fun recentJobs(limit: Int = 30): List<Job> = db.query(
        "SELECT * FROM job ORDER BY CASE WHEN state IN ('QUEUED','RUNNING') THEN 0 ELSE 1 END, created_at DESC LIMIT ?", limit, map = ::job,
    )

    fun activeJobs(): List<Job> = db.query(
        "SELECT * FROM job WHERE state IN ('QUEUED','RUNNING') ORDER BY created_at", map = ::job,
    )

    fun insertJob(j: Job) {
        db.update(
            """INSERT INTO job(id, type, scope_kind, scope_id, title, state, total, done, failed, current, created_at, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            j.id, j.type, j.scope?.kind, j.scope?.id, j.title, j.state, j.total, j.done, j.failed, j.current, j.createdAt, j.updatedAt,
        )
    }

    fun saveJob(j: Job): Job {
        val updated = j.copy(updatedAt = System.currentTimeMillis())
        db.update(
            "UPDATE job SET state = ?, total = ?, done = ?, failed = ?, current = ?, updated_at = ? WHERE id = ?",
            updated.state, updated.total, updated.done, updated.failed, updated.current, updated.updatedAt, updated.id,
        )
        return updated
    }

    private fun source(rs: ResultSet) = Source(
        id = rs.str("id"),
        scope = Scope(ScopeKind.valueOf(rs.str("scope_kind")), rs.str("scope_id")),
        fileName = rs.str("file_name"),
        format = SourceFormat.valueOf(rs.str("format")),
        originalPath = rs.str("original_path"),
        storedPath = rs.str("stored_path"),
        sha256 = rs.str("sha256"),
        sizeBytes = rs.long("size_bytes"),
        status = SourceStatus.valueOf(rs.str("status")),
        error = rs.strOrNull("error"),
        chunkCount = rs.int("chunk_count"),
        jobId = rs.strOrNull("job_id"),
        createdAt = rs.long("created_at"),
        updatedAt = rs.long("updated_at"),
    )

    private fun job(rs: ResultSet) = Job(
        id = rs.str("id"),
        type = JobType.valueOf(rs.str("type")),
        scope = rs.strOrNull("scope_kind")?.let { Scope(ScopeKind.valueOf(it), rs.str("scope_id")) },
        title = rs.str("title"),
        state = JobState.valueOf(rs.str("state")),
        total = rs.int("total"),
        done = rs.int("done"),
        failed = rs.int("failed"),
        current = rs.strOrNull("current"),
        createdAt = rs.long("created_at"),
        updatedAt = rs.long("updated_at"),
    )
}
