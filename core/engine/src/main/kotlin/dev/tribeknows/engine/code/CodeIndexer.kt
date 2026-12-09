package dev.tribeknows.engine.code

import dev.tribeknows.engine.EmbeddingService
import dev.tribeknows.engine.EventBus
import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.index.IndexManager
import dev.tribeknows.engine.index.IndexedChunk
import dev.tribeknows.engine.ingest.Ingestion
import dev.tribeknows.engine.ingest.SourceStore
import dev.tribeknows.engine.registry.Registry
import dev.tribeknows.protocol.CodeIndexInfo
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.Job
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.JobType
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.SourceKind
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Индекс кода сервиса (FR-4.1–4.3): обход файлов, сверка со снимком `file_state`, разбор изменённых,
 * эмбеддинги и запись в индекс области сервиса. Полная сверка — при регистрации сервиса и старте ядра;
 * пакеты изменённых путей приходят от плагина.
 */
class CodeIndexer(
    private val registry: Registry,
    private val states: FileStateStore,
    private val indexes: IndexManager,
    private val embeddings: EmbeddingService,
    private val events: EventBus,
    private val jobs: SourceStore,
    private val queue: Ingestion,
) {
    private val log = LoggerFactory.getLogger(CodeIndexer::class.java)

    /** Ожидающая задача сервиса: новые изменения добавляются в неё, а не порождают новую. */
    private class Pending(val jobId: String, var paths: MutableSet<String>?)

    private val pending = ConcurrentHashMap<String, Pending>()

    init {
        queue.registerHandler(JobType.CODE_INDEX, ::process)
    }

    /**
     * Ставит сверку сервиса в очередь.
     * @param paths абсолютные пути изменённых файлов; `null` — полная сверка всего сервиса
     */
    fun sync(serviceId: String, paths: Collection<String>? = null): Job? {
        val service = registry.service(serviceId) ?: return null
        synchronized(pending) {
            val existing = pending[serviceId]
            if (existing != null && jobs.job(existing.jobId)?.state == JobState.QUEUED) {
                if (paths == null) existing.paths = null else existing.paths?.addAll(paths)
                return jobs.job(existing.jobId)
            }
            val now = System.currentTimeMillis()
            val title = if (paths == null) "Индекс кода: ${service.name}" else "Изменения в коде: ${service.name}"
            val job = Job(Db.newId(), JobType.CODE_INDEX, Scope.service(serviceId), title, JobState.QUEUED, 0, 0, 0, null, now, now)
            pending[serviceId] = Pending(job.id, paths?.toMutableSet())
            return queue.enqueue(job)
        }
    }

    /** Полная переиндексация кода сервиса с нуля. */
    fun reindex(serviceId: String): Job? {
        registry.service(serviceId) ?: return null
        indexes.existing(Scope.service(serviceId))?.let {
            it.deleteKind(SourceKind.CODE.name)
            it.deleteKind(SourceKind.NOTE.name)
        }
        states.deleteService(serviceId)
        return sync(serviceId)
    }

    /** Пакет изменённых путей от плагина: каждый путь относится к сервису, в чьей папке лежит. */
    fun filesChanged(paths: Collection<String>): List<Job> {
        val byService = HashMap<String, MutableList<String>>()
        for (raw in paths) {
            val p = runCatching { Path.of(raw).toAbsolutePath().normalize() }.getOrNull() ?: continue
            val service = registry.resolveService(p) ?: continue
            byService.getOrPut(service.id) { ArrayList() } += p.toString()
        }
        return byService.mapNotNull { (id, list) -> sync(id, list) }
    }

    fun info(serviceId: String): CodeIndexInfo = states.info(serviceId)

    // ---------- Обработка ----------

    private class Work(val file: CodeFile, val bytes: ByteArray, val hash: String)

    private class Prepared(val work: Work, val parsed: ParsedCode, val chunks: List<IndexedChunk>)

    private suspend fun process(initial: Job) {
        val serviceId = initial.scope?.id ?: return
        val request = synchronized(pending) { pending.remove(serviceId)?.takeIf { it.jobId == initial.id } }
        var job = emit(jobs.saveJob(initial.copy(state = JobState.RUNNING)))
        try {
            val service = registry.service(serviceId) ?: throw IllegalStateException("Сервис удалён")
            val root = Path.of(service.rootPath)
            if (!Files.isDirectory(root)) throw IllegalStateException("Папка сервиса не найдена: ${service.rootPath}")
            val scope = Scope.service(serviceId)
            if (embeddings.isCloud && registry.isLocalOnly(scope)) throw IllegalStateException("Для проекта включён режим «только локальные модели», а эмбеддинги считает облачный провайдер. Выберите встроенную модель или Ollama в настройках")
            val provider = embeddings.current()
            val index = indexes.index(scope)
            val indexModel = index.meta.embeddingModel
            if (indexModel != null && indexModel != provider.modelId) {
                throw IllegalStateException("Индекс построен моделью $indexModel, в настройках выбрана ${provider.modelId}. Запустите пересборку индекса")
            }

            val (changed, removed) = plan(service, root, request?.paths, provider.modelId)
            job = emit(jobs.saveJob(job.copy(total = changed.size + removed.size)))
            if (removed.isNotEmpty()) {
                index.replaceSources(emptyMap(), removed.map { sourceId(it.first, it.second) }, provider.modelId, provider.dimension)
                removed.forEach { states.delete(serviceId, it.first) }
                job = emit(jobs.saveJob(job.copy(done = job.done + removed.size)))
            }

            val chunker = CodeChunker(provider::countTokens, provider.maxTokens)
            val batch = ArrayList<Prepared>()
            var batchChunks = 0
            var lastEmit = 0L

            suspend fun flush() {
                if (batch.isEmpty()) return
                val all = batch.flatMap { it.chunks }
                val vectors = ArrayList<FloatArray>(all.size)
                for (part in all.chunked(provider.batchSize)) vectors += provider.embedDocuments(part.map { it.searchText })
                var i = 0
                val bySource = LinkedHashMap<String, List<IndexedChunk>>()
                for (p in batch) {
                    bySource[sourceId(p.work.file.relative, p.work.file.isNote)] = p.chunks.map { c -> c.copy(vector = vectors[i++]) }
                }
                index.replaceSources(bySource, emptyList(), provider.modelId, provider.dimension)
                val now = System.currentTimeMillis()
                for (p in batch) {
                    val f = p.work.file
                    states.save(
                        FileState(
                            serviceId, f.relative, p.work.hash, f.size, f.modified, f.lang, p.parsed.fileKind, f.isNote,
                            p.chunks.size, p.parsed.hasErrors, provider.modelId, now,
                        ),
                    )
                }
                job = jobs.job(job.id) ?: job
                job = emit(jobs.saveJob(job.copy(done = job.done + batch.size)))
                batch.clear()
                batchChunks = 0
            }

            for (work in changed) {
                queue.awaitResumed()
                if (jobs.job(job.id)?.state == JobState.CANCELLED) return
                val f = work.file
                try {
                    val text = String(work.bytes, Charsets.UTF_8)
                    val parsed = chunker.chunk(f, text)
                    val chunks = parsed.chunks.map { c ->
                        val prefix = chunker.prefix(f.relative, c.headingPath)
                        IndexedChunk(
                            chunkId = "${sourceId(f.relative, f.isNote)}#${c.ordinal}",
                            sourceId = sourceId(f.relative, f.isNote),
                            kind = if (f.isNote) SourceKind.NOTE.name else SourceKind.CODE.name,
                            title = f.relative,
                            path = f.path.toString(),
                            headingPath = c.headingPath,
                            page = null,
                            lineStart = c.lineStart,
                            lineEnd = c.lineEnd,
                            ordinal = c.ordinal,
                            text = c.text,
                            searchText = prefix + "\n" + describe(c) + (c.context?.let { "\n$it" } ?: "") + "\n" + c.text,
                            vector = EMPTY,
                            symbol = c.symbol,
                            symbolKind = c.kind.name,
                        )
                    }
                    batch += Prepared(work, parsed, chunks)
                    batchChunks += chunks.size
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Не удалось разобрать {}: {}", f.relative, e.message)
                    job = emit(jobs.saveJob((jobs.job(job.id) ?: job).let { it.copy(failed = it.failed + 1) }))
                }
                if (batchChunks >= BATCH_CHUNKS || batch.size >= BATCH_FILES) flush()
                val now = System.currentTimeMillis()
                if (now - lastEmit > 500) {
                    lastEmit = now
                    job = emit(jobs.saveJob((jobs.job(job.id) ?: job).copy(current = f.relative)))
                }
            }
            flush()
            job = jobs.job(job.id) ?: job
            if (job.state == JobState.RUNNING) {
                emit(jobs.saveJob(job.copy(state = if (job.failed > 0 && job.done == 0 && job.total > 0) JobState.FAILED else JobState.DONE, current = null)))
            }
            events.emit(CoreEvent.CodeIndexChanged(states.info(serviceId)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Индекс кода сервиса {} не обновлён: {}", serviceId, e.message)
            val current = jobs.job(job.id) ?: job
            emit(jobs.saveJob(current.copy(state = JobState.FAILED, current = (e.message ?: e.javaClass.simpleName).take(300))))
        }
    }

    /**
     * Что переиндексировать: новые и изменённые файлы (по размеру и времени, затем по хешу) и удалённые.
     * Удалённые — пары «путь, заметка ли».
     */
    private fun plan(service: Service, root: Path, paths: Set<String>?, model: String): Pair<List<Work>, List<Pair<String, Boolean>>> {
        val known = states.all(service.id).associateBy { it.path }
        val candidates: List<CodeFile>
        val removed = ArrayList<Pair<String, Boolean>>()
        if (paths == null) {
            candidates = CodeFiles.list(root, registry.nestedRoots(service))
            val present = candidates.mapTo(HashSet()) { it.relative }
            known.values.filter { it.path !in present }.forEach { removed += it.path to it.isNote }
        } else {
            val list = ArrayList<CodeFile>()
            for (raw in paths) {
                val p = Path.of(raw)
                val relative = runCatching { root.relativize(p).toString().replace('\\', '/') }.getOrNull() ?: continue
                val file = CodeFiles.check(root, p, registry.nestedRoots(service))
                if (file != null) list += file
                else known[relative]?.let { removed += it.path to it.isNote }
                // Удалённая папка: все файлы внутри неё
                if (file == null && !Files.exists(p)) {
                    known.values.filter { it.path.startsWith("$relative/") }.forEach { removed += it.path to it.isNote }
                }
            }
            candidates = list
        }
        val changed = ArrayList<Work>()
        for (f in candidates) {
            val state = known[f.relative]
            if (state != null && state.sizeBytes == f.size && state.modifiedAt == f.modified && state.embeddingModel == model) continue
            val bytes = runCatching { Files.readAllBytes(f.path) }.getOrNull() ?: continue
            if (CodeFiles.looksBinary(bytes)) {
                if (state != null) removed += state.path to state.isNote
                continue
            }
            val hash = sha256(bytes)
            if (state != null && state.sha256 == hash && state.embeddingModel == model) {
                // Содержимое то же (например, файл только «тронули»): обновляем снимок без переиндексации
                states.save(state.copy(sizeBytes = f.size, modifiedAt = f.modified))
                continue
            }
            changed += Work(f, bytes, hash)
        }
        return changed to removed.distinct()
    }

    private fun emit(job: Job): Job = queue.emit(job)

    companion object {
        private const val BATCH_CHUNKS = 256
        private const val BATCH_FILES = 100
        private val EMPTY = FloatArray(0)

        /**
         * Имя символа словами: `OwnerEntityMapper.map` → `Owner Entity Mapper map`. Модель эмбеддингов
         * плохо понимает слитные идентификаторы, и маленький класс без комментариев иначе не находится
         * по вопросу на естественном языке. Описание типа словами проверялось и ухудшило поиск (docs/adr/0008).
         */
        fun describe(c: CodeChunk): String = c.symbol?.split('.')?.joinToString(" ") { words(it) }.orEmpty()

        /** `OwnerEntityMapper` → `Owner Entity Mapper`, `findByCustomerId` → `find By Customer Id`. */
        fun words(identifier: String): String =
            identifier.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1 $2").replace('_', ' ')

        /** Идентификатор источника в индексе: путь файла от корня сервиса. */
        fun sourceId(relative: String, isNote: Boolean) = (if (isNote) "note:" else "code:") + relative

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
