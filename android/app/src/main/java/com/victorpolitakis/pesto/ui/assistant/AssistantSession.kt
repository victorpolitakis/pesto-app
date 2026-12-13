package com.victorpolitakis.pesto.ui.assistant

import com.victorpolitakis.pesto.protocol.PreviousPlanState
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The open conversation, shared by every visit to the screen. A reply that is still on its way
 * when the user leaves shows up when they come back, and two visits never overwrite each other.
 */
@Singleton
class AssistantSession @Inject constructor() {
    val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val busy = MutableStateFlow(false)
    val loaded = MutableStateFlow(false)
    var lastPlanState: PreviousPlanState? = null
    var nextId = 1L
}
