package com.victorpolitakis.pesto.data

import android.content.Context
import com.victorpolitakis.pesto.protocol.NavigationTarget
import com.victorpolitakis.pesto.util.PestoLog
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One Assistant bubble as it stays on the phone. The cited dictations are kept only by id:
 * their text is not copied, so a dictation the user deletes leaves nothing behind in the chat.
 */
@Serializable
data class StoredChatMessage(
    val id: Long,
    val isUser: Boolean,
    val text: String = "",
    val navigate: NavigationTarget? = null,
    val blockedByGuard: Boolean = false,
    val citations: List<Long> = emptyList(),
)

@Serializable
private data class AssistantChatFile(val messages: List<StoredChatMessage> = emptyList())

/**
 * The one Assistant conversation, in a JSON file of the app's private storage (`filesDir`).
 * Never on the main thread; the calls take turns in the order they were made, and a write
 * goes through a temporary file and a rename. Nothing here throws: a corrupt or unreadable
 * file is an empty conversation. The manifest keeps it out of backups (`allowBackup="false"`),
 * like every other private text of the app.
 */
@Singleton
class AssistantChatStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val log: PestoLog,
) {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    /** The saved conversation, oldest first. Empty for a missing, corrupt or unreadable file. */
    suspend fun load(): List<StoredChatMessage> = turn {
        try {
            val file = file()
            if (!file.exists()) return@turn emptyList()
            json.decodeFromString(AssistantChatFile.serializer(), file.readText())
                .messages
                .takeLast(MAX_MESSAGES)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.event("assistant chat unreadable: ${e.javaClass.simpleName}")
            emptyList()
        }
    }

    /** The last [MAX_MESSAGES] messages, as they are. */
    suspend fun save(messages: List<StoredChatMessage>) = turn {
        val text = json.encodeToString(
            AssistantChatFile.serializer(),
            AssistantChatFile(messages.takeLast(MAX_MESSAGES)),
        )
        val file = file()
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            temp.writeText(text)
            if (!temp.renameTo(file)) {
                // Some file systems refuse to rename over an existing file.
                file.delete()
                if (!temp.renameTo(file)) throw IOException("rename failed")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.event("assistant chat not saved: ${e.javaClass.simpleName}")
            temp.delete()
        }
    }

    /** «Clear chat»: the conversation is gone from the phone too. */
    suspend fun clear() = turn {
        try {
            val file = file()
            File(file.parentFile, "${file.name}.tmp").delete()
            if (file.exists() && !file.delete()) {
                log.event("assistant chat not deleted")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.event("assistant chat not deleted: ${e.javaClass.simpleName}")
        }
    }

    /**
     * One read or write at a time, in the order of the calls: the lock is taken on the caller's
     * dispatcher (so the order is the order of the launches), the file work on [Dispatchers.IO].
     */
    private suspend fun <T> turn(block: suspend () -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) { block() }
    }

    private fun file() = File(context.filesDir, FILE_NAME)

    companion object {
        /** The same limit as the History screen: one conversation, not a log. */
        const val MAX_MESSAGES = 100
        const val FILE_NAME = "assistant_chat.json"
    }
}