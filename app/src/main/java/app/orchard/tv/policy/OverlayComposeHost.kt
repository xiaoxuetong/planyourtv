package app.orchard.tv.policy

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import app.orchard.tv.system.DiagLog
import app.orchard.tv.ui.theme.canvasDensity

/**
 * Hosts Compose content in an accessibility-overlay window owned by a service, the way
 * [app.orchard.tv.dream.AerialDream] hosts it in the dream: the service becomes a minimal
 * LifecycleOwner/SavedStateRegistryOwner and the ComposeView finds them on the window's
 * root view. The fullscreen translucent veil and the centered content live inside the
 * composed content, not in the window flags.
 *
 * Modeled on the dream host; the overlay token keeps TYPE_ACCESSIBILITY_OVERLAY drawing
 * over third-party apps on firmware that ranks overlays strictly.
 */
internal class OverlayComposeHost(
    private val service: AccessibilityService,
) : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private var view: ComposeView? = null
    private var added = false

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    init {
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
    }

    /**
     * Adds (or recomposes) the fullscreen overlay window with [content]. Safe to call
     * again while shown: the content lambda is replaced in place, and the window's
     * focusability follows [focusable] (the quiz face needs window focus for Compose's
     * D-pad navigation; the rest face keeps the remote with the app underneath).
     */
    fun show(content: @Composable () -> Unit, focusable: Boolean) {
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val compose = view ?: ComposeView(service).also {
            view = it
        }
        // setContent only on the first add: the caller re-invokes show() on every
        // recomposition (each policy tick), and a second setContent would tear down
        // and rebuild the live composition every second — the loading-storm field
        // build hit. The content is the same root for the window's whole life.
        if (!added) {
            compose.setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(canvasDensity(service.resources.displayMetrics)),
                ) {
                    content()
                }
            }
            // Hardware-accelerated: a plain addView window on this firmware draws on a
            // software canvas, and Compose's GraphicsLayer recording segfaults there
            // (CanvasJNI::save, fault addr 0x0) the moment the quiz faces compose. The
            // DreamService window never hit it because dreams are hardware accelerated
            // by default.
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.CENTER }
            runCatching { wm.addView(compose, params) }
                .onFailure {
                    DiagLog.i("overlay-compose: addView failed (${it.javaClass.simpleName})")
                    return
                }
            compose.setViewTreeLifecycleOwner(this)
            compose.setViewTreeSavedStateRegistryOwner(this)
            added = true
            registry.currentState = Lifecycle.State.RESUMED
        }
        val desiredFlags = if (focusable) {
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        val lp = compose.layoutParams as? WindowManager.LayoutParams
        if (lp != null && lp.flags != desiredFlags) {
            lp.flags = desiredFlags
            runCatching { wm.updateViewLayout(compose, lp) }
        }
    }

    fun hide() {
        val compose = view ?: return
        view = null
        added = false
        // Immediate: the window may be mid-software-draw when hidden while a frame is
        // pending; removeView leaves that draw to run against a detached view tree.
        runCatching {
            (service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                ?.removeViewImmediate(compose)
        }
    }

    fun destroy() {
        hide()
        if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }
}
