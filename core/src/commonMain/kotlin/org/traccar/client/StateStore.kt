package org.traccar.client

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.traccar.client.db.Database

class StateStore internal constructor(
    initialState: State,
    private val save: suspend (State) -> Unit,
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<State> = _state.asStateFlow()
    private val saving = Mutex()

    /**
     * The new state counts at once, also when it cannot be saved ([Storage]); the next update saves it whole. Saved one
     * at a time and as it is by then: of two updates at once, the older state would else be the one left on the phone.
     */
    suspend fun update(transform: (State) -> State) {
        _state.update(transform)
        withContext(NonCancellable) { saving.withLock { save(_state.value) } }
    }

    companion object {
        suspend fun create(driver: SqlDriver): StateStore = withContext(Dispatchers.IO) {
            val queries = Database(driver).stateQueries
            StateStore(readKept(queries.selectState().executeAsOneOrNull()) ?: State()) { state ->
                Storage.save { queries.saveState(keptJson.encodeToString(state)) }
            }
        }
    }
}
