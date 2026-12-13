package com.victorpolitakis.pesto.data

import com.victorpolitakis.pesto.backend.AuthCheck
import com.victorpolitakis.pesto.backend.BackendApi
import com.victorpolitakis.pesto.backend.BackendConfig
import com.victorpolitakis.pesto.backend.PairResult
import com.victorpolitakis.pesto.backend.ShowcaseEnroller
import com.victorpolitakis.pesto.util.PestoLog
import com.victorpolitakis.pesto.util.WallClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** The name the backend lists for this phone (`pesto-server devices`), e.g. «POCO X7 Pro». */
fun interface DeviceName {
    fun get(): String
}

/**
 * The connection with the backend (Δ24): the one-time code of
 * `pesto-server pair` becomes the token of this phone. C3 asks for it last
 * (Requirement.PAIRING), and Settings show it and let the phone unpair.
 * In showcase builds, enrols silently with the configured showcase secret.
 */
@Singleton
class PairingRepository @Inject constructor(
    private val api: BackendApi,
    private val tokens: DeviceTokenStore,
    private val deviceName: DeviceName,
    private val log: PestoLog,
    private val config: BackendConfig = BackendConfig(""),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) : ShowcaseEnroller {
    private val enrolMutex = Mutex()
    @Volatile private var lastBackgroundAttemptMs: Long? = null

    val isShowcase: Boolean get() = config.isShowcase

    val paired: Flow<Boolean> get() = tokens.paired

    suspend fun isPaired(): Boolean = tokens.isPaired()

    /** [code]: the 8 digits, spaces allowed. The token goes only to the store, never to the log. */
    suspend fun pair(code: String): PairResult {
        val result = api.pair(code.filter { it.isDigit() }, deviceName.get())
        if (result is PairResult.Paired) tokens.save(result.token)
        log.event("pairing result=${if (result is PairResult.Failed) "Failed ${result.reason}" else result}")
        return result
    }

    /** Forgets the token on this phone. The backend keeps the device until `pesto-server revoke`. */
    suspend fun unpair() = tokens.clear()

    suspend fun backendAnswers(): Boolean = api.health()

    override suspend fun ensureEnrolled(): Boolean {
        if (!isShowcase) return isPaired()
        return enrolMutex.withLock {
            val existing = if (tokens.isPaired()) tokens.current() else null
            if (existing != null) {
                when (api.checkAuth(existing)) {
                    AuthCheck.VALID -> return@withLock true
                    AuthCheck.UNREACHABLE -> return@withLock false
                    AuthCheck.UNAUTHORIZED -> tokens.clear()
                }
            }
            when (val result = api.enrolShowcase(config.showcaseSecret, deviceName.get(), tokens.installId())) {
                is PairResult.Paired -> {
                    tokens.save(result.token)
                    log.event("showcase enrol result=Paired")
                    true
                }
                PairResult.WrongCode -> {
                    log.event("showcase enrol result=Rejected")
                    false
                }
                is PairResult.Failed -> {
                    log.event("showcase enrol result=Failed ${result.reason}")
                    false
                }
            }
        }
    }

    suspend fun retryShowcaseEnrolmentIfNeeded(): Boolean {
        if (!isShowcase) return false
        if (isPaired()) return true
        val now = clock.now()
        val last = lastBackgroundAttemptMs
        if (last != null && now - last < BACKGROUND_RETRY_DEBOUNCE_MS) return false
        lastBackgroundAttemptMs = now
        return ensureEnrolled()
    }

    private companion object {
        const val BACKGROUND_RETRY_DEBOUNCE_MS = 5_000L
    }
}
