package dev.tribeknows.engine.ingest

import dev.tribeknows.engine.EmbeddingService
import dev.tribeknows.engine.EventBus
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.index.IndexManager
import dev.tribeknows.engine.index.IndexedChunk
import dev.tribeknows.engine.registry.Registry
import dev.tribeknows.engine.registry.RegistryException
import dev.tribeknows.protocol.AddSourcesResponse
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.Job
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.JobType
import dev.tribeknows.protocol.RejectedFile
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.ScopeKind
import dev.tribeknows.protocol.Source
import dev.tribeknows.protocol.SourceFormat
import dev.tribeknows.protocol.SourceKind
import dev.tribeknows.protocol.SourceStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Загрузка документов (FR-2.1–2.6): копия файла, разбор, нарезка, эмбеддинги, запись в индекс.
 * Задачи выполняются по одной в фоне; сбой одного файла не останавливает остальные.
 */
class Ingestion(
    private val paths: TribePaths,
    private val store: SourceStore,
    private val registry: Registry,
    private val indexes: IndexManager,
    private val embeddings: EmbeddingService,
    private val events: EventBus,
    scope: CoroutineScope,
) {
    private val log = LoggerFactory.getLogger(Ingestion::class.java)
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val running = AtomicInteger(0)
    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused

    /**
     * Обработчики задач других типов (индекс кода, анализ сервиса). Все задачи идут через одну очередь:
     * эмбеддинги нагружают процессор, и параллельная загрузка документов и кода только мешала бы друг другу.
     */
    private val handlers = java.util.concurrent.ConcurrentHashMap<JobType, suspend (Job) -> Unit>()

    fun registerHandler(type: JobType, handler: suspend (Job) -> Unit) {
        handlers[type] = handler
    }

    /** Ставит в очередь задачу, созданную другим сервисом. */
    fun enqueue(job: Job): Job {
        store.insertJob(job)
        emit(job)
        queue.trySend(job.id)
        return job
    }

    /** Ждёт снятия паузы. */
    suspend fun awaitResumed() {
        if (_paused.value) _paused.first { !it }
    }

    /** Ядро не завершается по простою, пока есть незавершённые задачи. */
    val isBusy: Boolean get() = running.get() > 0 || store.activeJobs().isNotEmpty()

    init {
        scope.launch(Dispatchers.IO) {
            for (jobId in queue) {
                running.incrementAndGet()
                try {
                    process(jobId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.error("Задача {} завершилась ошибкой", jobId, e)
                    store.job(jobId)?.let { emit(store.saveJob(it.copy(state = JobState.FAILED, current = null))) }
                } finally {
                    running.decrementAndGet()
                }
            }
        }
    }

    // ---------- Добавление ----------

    /** Ставит файлы в очередь. Папки раскрываются в поддерживаемые файлы внутри. */
    fun add(scope: Scope, inputPaths: List<String>): AddSourcesResponse {
        requireScope(scope)
        val rejected = ArrayList<RejectedFile>()
        val duplicates = ArrayList<String>()
        val files = LinkedHashSet<Path>()
        for (raw in inputPaths) {
            val p = runCatching { Path.of(raw).toAbsolutePath().normalize() }.getOrNull()
            when {
                p == null || !Files.exists(p) -> rejected += RejectedFile(raw, "Файл не найден")
                p.isDirectory() -> Files.walk(p).use { s ->
                    s.filter { it.isRegularFile() && DocumentParser.formatOf(it) != SourceFormat.UNKNOWN && !it.fileName.toString().startsWith(".") }
                        .sorted().forEach { files.add(it) }
                }
                DocumentParser.formatOf(p) == SourceFormat.UNKNOWN ->
                    rejected += RejectedFile(raw, "Формат не поддерживается. Поддерживаются: ${DocumentParser.SUPPORTED_EXTENSIONS.sorted().joinToString()}")
                Files.size(p) > MAX_FILE_BYTES -> rejected += RejectedFile(raw, "Файл больше ${MAX_FILE_BYTES / 1_000_000} МБ")
                else -> files.add(p)
            }
        }
        if (files.isEmpty()) return AddSourcesResponse(null, emptyList(), duplicates, rejected)

        val now = System.currentTimeMillis()
        val job = Job(Db.newId(), JobType.INGEST, scope, title(scope, files.size), JobState.QUEUED, 0, 0, 0, null, now, now)
        val queued = ArrayList<Source>()
        for (file in files) {
            val hash = sha256(file)
            val sameContent = store.byHash(scope, hash)
            if (sameContent != null && sameContent.status != SourceStatus.FAILED) {
                duplicates += file.toString()
                continue
            }
            // Изменённый файл по тому же пути заменяет старую версию (FR-2.4)
            val previous = sameContent ?: store.byOriginalPath(scope, file.toString())
            val id = previous?.id ?: Db.newId()
            val stored = storeCopy(scope, id, file)
            val source = Source(
                id = id,
                scope = scope,
                fileName = file.fileName.toString(),
                format = DocumentParser.formatOf(file),
                originalPath = file.toString(),
                storedPath = stored.toString(),
                sha256 = hash,
                sizeBytes = Files.size(file),
                status = SourceStatus.QUEUED,
                jobId = job.id,
                createdAt = previous?.createdAt ?: now,
                updatedAt = now,
            )
            if (previous != null) store.save(source) else store.insert(source)
            queued += source
            events.emit(CoreEvent.SourceChanged(source))
        }
        if (queued.isEmpty()) return AddSourcesResponse(null, emptyList(), duplicates, rejected)
        val saved = job.copy(total = queued.size)
        store.insertJob(saved)
        emit(saved)
        queue.trySend(saved.id)
        return AddSourcesResponse(saved, queued, duplicates, rejected)
    }

    fun delete(sourceId: String): Source? {
        val s = store.source(sourceId) ?: return null
        indexes.existing(s.scope)?.deleteSource(s.id)
        runCatching { Files.deleteIfExists(Path.of(s.storedPath)) }
        store.delete(s.id)
        events.emit(CoreEvent.SourceDeleted(s.id, s.scope))
        return s
    }

    fun reindex(sourceId: String): Job? {
        val s = store.source(sourceId) ?: return null
        return requeue(listOf(s), JobType.REINDEX, s.scope, "Переиндексация: ${s.fileName}")
    }

    /** Перенос документа в другую область (FR-2.2). */
    fun move(sourceId: String, target: Scope): Source? {
        requireScope(target)
        val s = store.source(sourceId) ?: return null
        if (s.scope == target) return s
        indexes.existing(s.scope)?.deleteSource(s.id)
        val newPath = storeCopy(target, s.id, Path.of(s.storedPath))
        runCatching { Files.deleteIfExists(Path.of(s.storedPath)) }
        events.emit(CoreEvent.SourceDeleted(s.id, s.scope))
        val moved = store.save(s.copy(scope = target, storedPath = newPath.toString(), status = SourceStatus.QUEUED, error = null, chunkCount = 0))
        requeue(listOf(moved), JobType.REINDEX, target, "Перенос: ${s.fileName}")
        return store.source(s.id)
    }

    /** Пересборка индексов областей новой моделью эмбеддингов (FR-4.4). */
    fun rebuild(scopes: Collection<Scope>): List<Job> = scopes.mapNotNull { scope ->
        indexes.existing(scope)?.clear()
        val all = store.sources(scope)
        if (all.isEmpty()) null else requeue(all, JobType.REINDEX, scope, "Пересборка индекса: ${scopeName(scope)}")
    }

    /** Удаление всех данных области вместе с проектом или сервисом (FR-1.5). */
    fun dropScope(scope: Scope) {
        store.sources(scope).forEach { events.emit(CoreEvent.SourceDeleted(it.id, scope)) }
        store.deleteScope(scope)
        indexes.dropScope(scope)
    }

    // ---------- Очередь ----------

    fun pause() {
        _paused.value = true
        events.emit(CoreEvent.QueueChanged(true))
    }

    fun resume() {
        _paused.value = false
        events.emit(CoreEvent.QueueChanged(false))
    }

    fun cancel(jobId: String): Job? {
        val job = store.job(jobId) ?: return null
        if (job.state != JobState.QUEUED && job.state != JobState.RUNNING) return job
        val cancelled = store.saveJob(job.copy(state = JobState.CANCELLED, current = null))
        for (s in store.queuedOf(jobId)) {
            events.emit(CoreEvent.SourceChanged(store.save(s.copy(status = SourceStatus.FAILED, error = "Загрузка отменена"))))
        }
        emit(cancelled)
        return cancelled
    }

    /** После перезапуска ядра продолжает незавершённые загрузки. */
    fun resumeUnfinished() {
        val unfinished = store.sources(status = SourceStatus.INDEXING) + store.sources(status = SourceStatus.QUEUED)
        store.activeJobs().forEach { store.saveJob(it.copy(state = JobState.CANCELLED, current = null)) }
        unfinished.groupBy { it.scope }.forEach { (scope, list) ->
            requeue(list, JobType.INGEST, scope, "Продолжение загрузки: ${scopeName(scope)}")
        }
    }

    // ---------- Обработка ----------

    private fun requeue(list: List<Source>, type: JobType, scope: Scope, title: String): Job {
        val now = System.currentTimeMillis()
        val job = Job(Db.newId(), type, scope, title, JobState.QUEUED, list.size, 0, 0, null, now, now)
        store.insertJob(job)
        for (s in list) events.emit(CoreEvent.SourceChanged(store.save(s.copy(status = SourceStatus.QUEUED, error = null, jobId = job.id))))
        emit(job)
        queue.trySend(job.id)
        return job
    }

    private suspend fun process(jobId: String) {
        var job = store.job(jobId) ?: return
        if (job.state != JobState.QUEUED) return
        handlers[job.type]?.let { handler ->
            handler(job)
            return
        }
        job = emit(store.saveJob(job.copy(state = JobState.RUNNING)))
        for (source in store.queuedOf(jobId)) {
            if (_paused.value) _paused.first { !it }
            job = store.job(jobId) ?: return
            if (job.state == JobState.CANCELLED) return
            job = emit(store.saveJob(job.copy(current = source.fileName)))
            val ok = indexSource(source)
            job = store.job(jobId) ?: return
            job = emit(store.saveJob(if (ok) job.copy(done = job.done + 1) else job.copy(failed = job.failed + 1)))
        }
        job = store.job(jobId) ?: return
        if (job.state == JobState.RUNNING) {
            emit(store.saveJob(job.copy(state = if (job.failed > 0 && job.done == 0) JobState.FAILED else JobState.DONE, current = null)))
        }
    }

    private fun indexSource(source: Source): Boolean {
        var s = store.save(source.copy(status = SourceStatus.INDEXING, error = null))
        events.emit(CoreEvent.SourceChanged(s))
        return try {
            if (embeddings.isCloud && registry.isLocalOnly(s.scope)) throw IllegalStateException("Для проекта включён режим «только локальные модели», а эмбеддинги считает облачный провайдер. Выберите встроенную модель или Ollama в настройках")
            val doc = DocumentParser.parse(Path.of(s.storedPath), s.format)
            val provider = embeddings.current()
            val index = indexes.index(s.scope)
            val indexModel = index.meta.embeddingModel
            if (indexModel != null && indexModel != provider.modelId) {
                throw IllegalStateException("Индекс построен моделью $indexModel, в настройках выбрана ${provider.modelId}. Запустите пересборку индекса")
            }
            val title = doc.title?.takeIf { it.isNotBlank() } ?: s.fileName.substringBeforeLast('.')
            val chunks = Chunker(provider::countTokens, provider.maxTokens).chunk(doc, title)
            val indexed = ArrayList<IndexedChunk>(chunks.size)
            for (batch in chunks.chunked(provider.batchSize)) {
                val texts = batch.map { Chunker.prefix(title, it.headingPath) + "\n" + it.text }
                val vectors = provider.embedDocuments(texts)
                batch.forEachIndexed { i, c ->
                    indexed += IndexedChunk(
                        chunkId = "${s.id}:${c.ordinal}",
                        sourceId = s.id,
                        kind = SourceKind.DOCUMENT.name,
                        title = s.fileName,
                        path = s.storedPath,
                        headingPath = c.headingPath,
                        page = c.page,
                        lineStart = c.lineStart,
                        lineEnd = c.lineEnd,
                        ordinal = c.ordinal,
                        text = c.text,
                        searchText = texts[i],
                        vector = vectors[i],
                    )
                }
            }
            index.replaceSource(s.id, indexed, provider.modelId, provider.dimension)
            s = store.save(s.copy(status = SourceStatus.READY, chunkCount = indexed.size, error = null))
            events.emit(CoreEvent.SourceChanged(s))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Не удалось загрузить {}: {}", s.fileName, e.message)
            s = store.save(s.copy(status = SourceStatus.FAILED, error = (e.message ?: e.javaClass.simpleName).take(500)))
            events.emit(CoreEvent.SourceChanged(s))
            false
        }
    }

    // ---------- Вспомогательное ----------

    private fun storeCopy(scope: Scope, id: String, file: Path): Path {
        val dir = paths.sourcesDir(scope)
        Files.createDirectories(dir)
        // Имя копии сохраняет исходное: его видно, когда ссылка открывает файл
        val target = dir.resolve(id).resolve(file.fileName.toString())
        Files.createDirectories(target.parent)
        if (file.toAbsolutePath() != target.toAbsolutePath()) Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING)
        return target
    }

    private fun requireScope(scope: Scope) {
        val exists = when (scope.kind) {
            ScopeKind.PROJECT -> registry.project(scope.id) != null
            ScopeKind.SERVICE -> registry.service(scope.id) != null
        }
        if (!exists) throw RegistryException("Область не найдена: $scope")
    }

    fun scopeName(scope: Scope): String = when (scope.kind) {
        ScopeKind.PROJECT -> registry.project(scope.id)?.name ?: scope.id
        ScopeKind.SERVICE -> registry.service(scope.id)?.name ?: scope.id
    }

    private fun title(scope: Scope, count: Int) = "Загрузка в «${scopeName(scope)}»: $count ${plural(count)}"

    private fun plural(n: Int) = when {
        n % 10 == 1 && n % 100 != 11 -> "файл"
        n % 10 in 2..4 && n % 100 !in 12..14 -> "файла"
        else -> "файлов"
    }

    fun emit(job: Job): Job {
        events.emit(CoreEvent.JobChanged(job))
        return job
    }

    companion object {
        const val MAX_FILE_BYTES = 200L * 1024 * 1024

        fun sha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
