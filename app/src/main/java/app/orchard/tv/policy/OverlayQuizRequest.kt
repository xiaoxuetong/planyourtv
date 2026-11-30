package app.orchard.tv.policy

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The desktop → guard-overlay bridge for the quiz entry.
 *
 * The child taps an entertainment icon on the lock desktop; the round used to replace the
 * whole desktop with the quiz faces. With the overlay it stays a floating layer: the desktop
 * remains composed underneath, the guard's overlay window shows the same faces on top, and
 * no activity/foreground switch happens (this firmware kills background apps on switches).
 *
 * The desktop sets [request]; [RestQuizOverlay] shows the quiz face while it is set and
 * clears it when the round ends. A RESTING state keeps its countdown face behind the round;
 * the overlay root already renders both from the live states.
 */
object OverlayQuizRequest {
    /**
     * The app that opened the round, so settlement can confirm the launch target. Null is
     * the dedicated quiz tile.
     */
    data class Request(val targetPackage: String?)

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    /** The start's refusal code, when the round could not begin; the overlay shows it. */
    private val _refused = MutableStateFlow<String?>(null)
    val refused: StateFlow<String?> = _refused.asStateFlow()

    fun open(targetPackage: String?) {
        _refused.value = null
        _request.value = Request(targetPackage)
    }

    /** The overlay's start failed with [code]; the window stays up to show the reason. */
    fun refuse(code: String) {
        _refused.value = code
    }

    fun close() {
        _request.value = null
        _refused.value = null
    }
}
