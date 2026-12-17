package pl.jojczak.penmouses.mousemode.mouse

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Point
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import com.samsung.android.sdk.penremote.ButtonEvent
import pl.jojczak.penmouses.core.common.notifications.NotificationsManager
import pl.jojczak.penmouses.core.common.spen.AppToServiceEvent.ModeStatus
import pl.jojczak.penmouses.core.common.spen.SPenManager
import pl.jojczak.penmouses.core.common.spen.listener.ButtonAction
import pl.jojczak.penmouses.core.common.spen.listener.ConnectionResultCallback
import pl.jojczak.penmouses.core.common.utils.PrefKeys
import pl.jojczak.penmouses.core.common.utils.PreferencesManager
import pl.jojczak.penmouses.core.common.utils.getDisplaySize
import pl.jojczak.penmouses.mousemode.base.PenConst
import pl.jojczak.penmouses.mousemode.base.PenRunnable
import pl.jojczak.penmouses.mousemode.basecursor.CursorMode
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MouseMode(
    dispatchGesture: (GestureDescription, AccessibilityService.GestureResultCallback?, Handler?) -> Unit,
    notificationsManager: NotificationsManager,
    preferences: PreferencesManager,
    sPenManager: SPenManager,
    stopService: () -> Unit,
    context: Context,
) : CursorMode<MouseAnimator>(
    notificationsManager = notificationsManager,
    dispatchGesture = dispatchGesture,
    preferences = preferences,
    sPenManager = sPenManager,
    stopService = stopService,
    context = context,
    modeStatus = ModeStatus.Mouse,
    animatorFactory = { view -> MouseAnimator(view) }
) {
    private var prefSensitivity = cursorPreferences.getSensitivity()
    private var prefHideDelay = cursorPreferences.getHideDelay()
    private var prefIsSleepEnabled = cursorPreferences.isSleepEnabled()

    private var path = Path()
    private var pathStartTime: Long = 0
    private var cursorStartPos = Point()

    private var isHidden = false
    private var isSleeping = false

    // Плавное сглаживание (60/120 FPS)
    private var isPositionInitialized = false
    private var targetX = 0f
    private var targetY = 0f
    private var currentX = 0f
    private var currentY = 0f
    private var isSmoothingRunning = false
    private var lastFrameTimeNanos = 0L

    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    private val smoothFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isSmoothingRunning) return

            val dt = if (lastFrameTimeNanos == 0L) {
                DEFAULT_FRAME_DT_SEC
            } else {
                ((frameTimeNanos - lastFrameTimeNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            }
            lastFrameTimeNanos = frameTimeNanos

            val alpha = 1f - exp(-SMOOTHING_SPEED * dt)
            currentX += (targetX - currentX) * alpha
            currentY += (targetY - currentY) * alpha

            val dx = abs(targetX - currentX)
            val dy = abs(targetY - currentY)

            val finished = dx < SNAP_THRESHOLD_PX && dy < SNAP_THRESHOLD_PX
            if (finished) {
                currentX = targetX
                currentY = targetY
            }

            updateCursorLayoutParams {
                x = currentX.roundToInt()
                y = currentY.roundToInt()
            }

            if (finished) {
                isSmoothingRunning = false
                lastFrameTimeNanos = 0L
            } else {
                choreographer.postFrameCallback(this)
            }
        }
    }

    private fun startSmoothing() {
        mainHandler.post {
            if (!isSmoothingRunning) {
                isSmoothingRunning = true
                lastFrameTimeNanos = 0L
                choreographer.postFrameCallback(smoothFrameCallback)
            }
        }
    }

    private fun stopSmoothing() {
        mainHandler.post {
            isSmoothingRunning = false
            lastFrameTimeNanos = 0L
            choreographer.removeFrameCallback(smoothFrameCallback)
        }
    }

    override fun start() {
        super.start()

        isPositionInitialized = false
        cursorAnimator.targetOpacity = cursorPreferences.getOpacity(modeStatus = ModeStatus.Mouse)

        sPenManager.connect(object : ConnectionResultCallback() {
            override fun onSuccess() {
                pingCursor()
                mainHandler.postDelayed({
                    sPenManager.registerButtonEventListener(
                        ::onButtonEvent,
                        ::showErrorAndStopService
                    )
                    sPenManager.registerAirMotionEventListener(
                        ::onAirMotionEvent,
                        ::showErrorAndStopService
                    )
                }, PenConst.DELAY_TO_EVENT_REGISTER_MS)
            }
        })
    }

    override fun stop() {
        stopSmoothing()
        super.stop()
        sPenManager.disconnect()
    }

    private fun onButtonEvent(@ButtonAction type: Int, timeStamp: Long) {
        if (type == ButtonEvent.ACTION_DOWN) {
            showCursor()
            val cursorPosition = getCursorPos()
            pathStartTime = timeStamp
            cursorStartPos = Point(cursorPosition)
            cursorAnimator.clickCursor()

            path = Path()
            path.moveTo(cursorPosition.x.toFloat(), cursorPosition.y.toFloat())

            mainHandler.post(updateStrokePathJob)
        } else if (type == ButtonEvent.ACTION_UP) {
            hideCursor()
            cursorAnimator.releaseCursor()

            mainHandler.removeCallbacks(updateStrokePathJob)

            performGesture(duration = timeStamp - pathStartTime)
        }
    }

    private fun onAirMotionEvent(deltaX: Float, deltaY: Float, timeStamp: Long) {
        Log.d(tagName, "Motion event: X: $deltaX, Y: $deltaY")
        pingCursor()

        val (screenWidth, screenHeight) = getDisplaySize(getDisplay())

        if (!isPositionInitialized) {
            val pos = getCursorPos()
            currentX = pos.x.toFloat()
            currentY = pos.y.toFloat()
            targetX = currentX
            targetY = currentY
            isPositionInitialized = true
        }

        targetX = (targetX + deltaX * prefSensitivity * S_PEN_SENSITIVITY_MULTIPLIER)
            .coerceIn(0f, screenWidth.toFloat())
        targetY = (targetY + -deltaY * prefSensitivity * S_PEN_SENSITIVITY_MULTIPLIER)
            .coerceIn(0f, screenHeight.toFloat())

        startSmoothing()
    }

    private val updateStrokePathJob = object : PenRunnable(canStartJobs) {
        override fun callback() {
            if (!sPenManager.isSPenButtonDown) return

            val duration = SystemClock.elapsedRealtime() - pathStartTime
            if (duration >= PenConst.MAX_CLICK_TIME_MS) {
                sPenManager.isSPenButtonDown = false
                cursorAnimator.releaseCursor()
                performGesture(PenConst.MAX_CLICK_TIME_MS)
                return
            }

            val cursorPosition = getCursorPos()
            path.lineTo(cursorPosition.x.toFloat(), cursorPosition.y.toFloat())
            mainHandler.postDelayed(this, PenConst.CLICK_PEN_UPDATE_INTERVAL_MS)
        }
    }

    private fun performGesture(duration: Long) {
        val cursorPosition = getCursorPos()
        val dx = (cursorPosition.x - cursorStartPos.x).toFloat()
        val dy = (cursorPosition.y - cursorStartPos.y).toFloat()
        val distance = sqrt(dx.pow(2) + dy.pow(2))

        val (mDuration, mPath) = if (distance < CURSOR_MOVE_THRESHOLD_PX) {
            val staticPath = Path()
            staticPath.moveTo(cursorPosition.x.toFloat(), cursorPosition.y.toFloat())

            duration to staticPath
        } else {
            (duration / 2) to path
        }

        val stroke = GestureDescription.StrokeDescription(mPath, 0, mDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun pingCursor() {
        showCursor()
        hideCursor()
    }

    private fun showCursor() {
        mainHandler.removeCallbacks(fadeOutCursorJob)
        mainHandler.removeCallbacks(sleepJob)
        if (isHidden || isSleeping) {
            isHidden = false
            notificationsManager.showIdleNotification(context)
            cursorAnimator.fadeInCursor()
        }
        if (isSleeping) {
            isSleeping = false
            sPenManager.registerAirMotionEventListener(
                ::onAirMotionEvent,
                ::showErrorAndStopService
            )
            return
        }
    }

    private fun hideCursor() {
        if (prefHideDelay == PrefKeys.MOUSE_CURSOR_HIDE_DELAY.range.endInclusive.toLong()) {
            if (prefIsSleepEnabled) {
                mainHandler.postDelayed(sleepJob, prefHideDelay + SLEEP_DELAY_MS_HIDING_DISABLED)
            }
        } else {
            mainHandler.postDelayed(fadeOutCursorJob, prefHideDelay)
            if (prefIsSleepEnabled) {
                mainHandler.postDelayed(sleepJob, prefHideDelay + SLEEP_DELAY_MS)
            }
        }
    }

    private val fadeOutCursorJob = PenRunnable.create(canStartJobs) {
        isHidden = true
        cursorAnimator.fadeOutCursor()
        notificationsManager.showMouseHiddenNotification(context)
    }

    private val sleepJob = PenRunnable.create(canStartJobs) {
        isSleeping = true
        stopSmoothing()
        cursorAnimator.fadeOutCursor()
        sPenManager.unregisterAirMotionEventListener()
        notificationsManager.showMouseSleepNotification(context)
    }

    override fun preferencesUpdated() {
        super.preferencesUpdated()
        prefHideDelay = cursorPreferences.getHideDelay()
        prefSensitivity = cursorPreferences.getSensitivity()
        prefIsSleepEnabled = cursorPreferences.isSleepEnabled()
        cursorAnimator.targetOpacity = cursorPreferences.getOpacity(modeStatus = ModeStatus.Mouse)
        pingCursor()
    }

    companion object {
        private const val S_PEN_SENSITIVITY_MULTIPLIER = 20
        private const val CURSOR_MOVE_THRESHOLD_PX = 50
        private const val SLEEP_DELAY_MS = 60000L // 60s
        private const val SLEEP_DELAY_MS_HIDING_DISABLED = 300000L // 5min

        // Скорость догоняния цели: меньше = плавнее (мягче), больше = резче (меньше задержка)
        private const val SMOOTHING_SPEED = 22f
        private const val SNAP_THRESHOLD_PX = 0.5f
        private const val DEFAULT_FRAME_DT_SEC = 1f / 120f
    }
}
