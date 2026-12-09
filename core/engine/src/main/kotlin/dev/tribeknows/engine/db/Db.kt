package dev.tribeknows.engine.db

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID

/**
 * Реестр в SQLite (`registry.db`). Одно соединение на процесс, доступ сериализован:
 * нагрузка — единицы запросов в секунду, а так не бывает гонок за блокировку файла.
 */
class Db(path: Path) : AutoCloseable {
    private val connection: Connection

    init {
        Files.createDirectories(path.toAbsolutePath().parent)
        connection = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
        connection.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA foreign_keys=ON")
            st.execute("PRAGMA busy_timeout=5000")
        }
        migrate()
    }

    @Synchronized
    fun <T> tx(block: Db.() -> T): T {
        val auto = connection.autoCommit
        if (!auto) return block() // уже внутри транзакции
        connection.autoCommit = false
        try {
            val result = block()
            connection.commit()
            return result
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    @Synchronized
    fun update(sql: String, vararg args: Any?): Int = prepare(sql, args).use { it.executeUpdate() }

    @Synchronized
    fun <T> query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
        prepare(sql, args).use { st ->
            st.executeQuery().use { rs ->
                val out = ArrayList<T>()
                while (rs.next()) out += map(rs)
                out
            }
        }

    fun <T> queryOne(sql: String, vararg args: Any?, map: (ResultSet) -> T): T? = query(sql, *args, map = map).firstOrNull()

    private fun prepare(sql: String, args: Array<out Any?>): PreparedStatement {
        val st = connection.prepareStatement(sql)
        args.forEachIndexed { i, v ->
            when (v) {
                null -> st.setObject(i + 1, null)
                is Boolean -> st.setInt(i + 1, if (v) 1 else 0)
                is Enum<*> -> st.setString(i + 1, v.name)
                else -> st.setObject(i + 1, v)
            }
        }
        return st
    }

    private fun migrate() {
        val version = queryOne("PRAGMA user_version") { it.getInt(1) } ?: 0
        val pending = MIGRATIONS.drop(version)
        if (pending.isEmpty()) return
        tx {
            for (script in pending) {
                connection.createStatement().use { st ->
                    script.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { st.execute(it) }
                }
            }
            connection.createStatement().use { it.execute("PRAGMA user_version = ${MIGRATIONS.size}") }
        }
    }

    @Synchronized
    override fun close() = connection.close()

    companion object {
        fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(16)

        /** Миграции применяются по порядку; номер последней хранится в `PRAGMA user_version`. */
        private val MIGRATIONS = listOf(
            """
            CREATE TABLE project (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL
            );
            CREATE TABLE service (
                id TEXT PRIMARY KEY,
                project_id TEXT NOT NULL REFERENCES project(id) ON DELETE CASCADE,
                name TEXT NOT NULL,
                root_path TEXT NOT NULL UNIQUE,
                kind TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                UNIQUE (project_id, name)
            );
            CREATE TABLE job (
                id TEXT PRIMARY KEY,
                type TEXT NOT NULL,
                scope_kind TEXT,
                scope_id TEXT,
                title TEXT NOT NULL,
                state TEXT NOT NULL,
                total INTEGER NOT NULL DEFAULT 0,
                done INTEGER NOT NULL DEFAULT 0,
                failed INTEGER NOT NULL DEFAULT 0,
                current TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE source (
                id TEXT PRIMARY KEY,
                scope_kind TEXT NOT NULL,
                scope_id TEXT NOT NULL,
                file_name TEXT NOT NULL,
                format TEXT NOT NULL,
                original_path TEXT NOT NULL,
                stored_path TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                status TEXT NOT NULL,
                error TEXT,
                chunk_count INTEGER NOT NULL DEFAULT 0,
                job_id TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE INDEX source_scope ON source(scope_kind, scope_id);
            CREATE INDEX source_status ON source(status);
            CREATE TABLE chat (
                id TEXT PRIMARY KEY,
                project_id TEXT,
                title TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE message (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                chat_id TEXT NOT NULL REFERENCES chat(id) ON DELETE CASCADE,
                role TEXT NOT NULL,
                text TEXT NOT NULL,
                citations TEXT,
                created_at INTEGER NOT NULL
            );
            CREATE INDEX message_chat ON message(chat_id);
            CREATE TABLE usage (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id TEXT,
                role TEXT NOT NULL,
                model TEXT NOT NULL,
                input_tokens INTEGER NOT NULL,
                output_tokens INTEGER NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            // Этап 2: снимок файлов кода сервиса (FR-4.3)
            """
            CREATE TABLE file_state (
                service_id TEXT NOT NULL REFERENCES service(id) ON DELETE CASCADE,
                path TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                modified_at INTEGER NOT NULL,
                lang TEXT NOT NULL,
                kind TEXT NOT NULL,
                is_note INTEGER NOT NULL DEFAULT 0,
                chunk_count INTEGER NOT NULL DEFAULT 0,
                parse_errors INTEGER NOT NULL DEFAULT 0,
                embedding_model TEXT,
                indexed_at INTEGER NOT NULL,
                PRIMARY KEY (service_id, path)
            );
            ALTER TABLE service ADD COLUMN keep_notes_in_git INTEGER NOT NULL DEFAULT 0;
            ALTER TABLE project ADD COLUMN local_only INTEGER NOT NULL DEFAULT 0
            """.trimIndent(),
            // Этап 4: связи между сервисами (FR-5.1, FR-5.2)
            """
            CREATE TABLE service_link (
                id TEXT PRIMARY KEY,
                project_id TEXT NOT NULL REFERENCES project(id) ON DELETE CASCADE,
                from_service TEXT NOT NULL REFERENCES service(id) ON DELETE CASCADE,
                to_service TEXT NOT NULL REFERENCES service(id) ON DELETE CASCADE,
                kind TEXT NOT NULL,
                detail TEXT NOT NULL,
                status TEXT NOT NULL,
                manual INTEGER NOT NULL DEFAULT 0,
                evidence TEXT,
                updated_at INTEGER NOT NULL,
                UNIQUE (from_service, to_service, kind, detail)
            );
            CREATE INDEX service_link_project ON service_link(project_id)
            """.trimIndent(),
        )
    }
}

fun ResultSet.str(column: String): String = getString(column)
fun ResultSet.strOrNull(column: String): String? = getString(column)
fun ResultSet.long(column: String): Long = getLong(column)
fun ResultSet.int(column: String): Int = getInt(column)
fun ResultSet.intOrNull(column: String): Int? = getInt(column).takeUnless { wasNull() }
