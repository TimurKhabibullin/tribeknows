package dev.tribeknows.engine

import dev.tribeknows.protocol.CoreEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** События для клиентов. Медленный подписчик теряет старые события, а не тормозит ядро. */
class EventBus {
    private val flow = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<CoreEvent> = flow

    fun emit(event: CoreEvent) {
        flow.tryEmit(event)
    }
}
