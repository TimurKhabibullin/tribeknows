package dev.tribeknows.server

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Следит, нужен ли ещё процесс ядра: запросы клиентов и сигналы присутствия
 * сбрасывают отсчёт простоя, а идущие операции (потоковые ответы, позже — фоновые задачи)
 * не дают ему начаться.
 */
class ActivityTracker(
    private val clock: () -> Long = System::nanoTime,
    /** Внешний признак занятости — например, идущая загрузка документов. */
    var externalBusy: () -> Boolean = { false },
) {
    private val lastActivity = AtomicLong(clock())
    private val running = AtomicInteger(0)

    fun touch() = lastActivity.set(clock())

    val isBusy: Boolean get() = running.get() > 0 || externalBusy()

    fun idleFor(): Duration = if (isBusy) Duration.ZERO else (clock() - lastActivity.get()).nanoseconds

    suspend fun <T> track(block: suspend () -> T): T {
        running.incrementAndGet()
        try {
            return block()
        } finally {
            running.decrementAndGet()
            touch()
        }
    }
}
