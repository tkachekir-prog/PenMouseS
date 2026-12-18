package pl.jojczak.penmouses.mousemode.mouse

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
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
import kotlin.math.roundToInt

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

    // Состояние живого жеста (continueStroke)
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var isGestureActive = false
    private var isStrokeInFlight = false
    private var pendingRelease = false
    private var lastStrokeX = 0f
    private var lastStrokeY = 0f
    private var gestureStartTime = 0L

    // Тройное нажатие для центровки курсора
    private var clickCount = 0
    private var lastClickDownTime = 0L
    private var ignoreCurrentRelease = false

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

    private val liveGestureCallback = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            isStrokeInFlight = false

            if (!isGestureActive) {
                resetGestureState()
                return
            }

            val elapsed = SystemClock.elapsedRealtime() - gestureStartTime
            val timedOut = elapsed >= PenConst.MAX_CLICK_TIME_MS

            if (pendingRelease || timedOut || !sPenManager.isSPenButtonDown) {
                if (timedOut) {
                    sPenManager.isSPenButtonDown = false
                    cursorAnimator.releaseCursor()
                }
                dispatchContinuationStroke(willContinue = false)
                resetGestureState()
            } else {
                dispatchContinuationStroke(willContinue = true)
            }
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            Log.d(tagName, "Live gesture cancelled")
            resetGestureState()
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
        clickCount = 0
        lastClickDownTime = 0L
        ignoreCurrentRelease = false
        resetGestureState()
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
        resetGestureState()
        stopSmoothing()
        super.stop()
        sPenManager.disconnect()
    }

    private fun onButtonEvent(@ButtonAction type: Int, timeStamp: Long) {
        if (type == ButtonEvent.ACTION_DOWN) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastClickDownTime <= TRIPLE_CLICK_WINDOW_MS) {
                clickCount++
            } else {
                clickCount = 1
            }
            lastClickDownTime = now

            if (clickCount >= 3) {
                clickCount = 0
                ignoreCurrentRelease = true
                resetGestureState()
                centerCursor()
                return
            }

            ignoreCurrentRelease = false
            showCursor()
            cursorAnimator.clickCursor()
            startLiveGesture()
        } else if (type == ButtonEvent.ACTION_UP) {
            if (ignoreCurrentRelease) {
                ignoreCurrentRelease = false
                return
            }
            hideCursor()
            cursorAnimator.releaseCursor()
            finishLiveGesture()
        }
    }

    private fun centerCursor() {
        val (screenWidth, screenHeight) = getDisplaySize(getDisplay())
        val centerX = screenWidth / 2f
        val centerY = screenHeight / 2f

        stopSmoothing()
        currentX = centerX
        currentY = centerY
        targetX = centerX
        targetY = centerY
        isPositionInitialized = true

        updateCursorLayoutParams {
            x = centerX.roundToInt()
            y = centerY.roundToInt()
        }

        pingCursor()
    }

    private fun getPreciseCursorPos(): Pair<Float, Float> {
        return if (isPositionInitialized) {
            currentX to currentY
        } else {
            val pos = getCursorPos()
            pos.x.toFloat() to pos.y.toFloat()
        }
    }

    private fun startLiveGesture() {
        val (startX, startY) = getPreciseCursorPos()
        lastStrokeX = startX
        lastStrokeY = startY
        gestureStartTime = SystemClock.elapsedRealtime()
        isGestureActive = true
        pendingRelease = false
        isStrokeInFlight = true

        val startPath = Path().apply {
            moveTo(lastStrokeX, lastStrokeY)
        }

        val stroke = GestureDescription.StrokeDescription(
            startPath,
            0L,
            STROKE_SEGMENT_MS,
            true
        )
        activeStroke = stroke

        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        dispatchGesture(gesture, liveGestureCallback, mainHandler)
    }

    private fun dispatchContinuationStroke(willContinue: Boolean) {
        val previousStroke = activeStroke ?: run {
            resetGestureState()
            return
        }

        val (nextX, nextY) = getPreciseCursorPos()

        val segmentPath = Path().apply {
            moveTo(lastStrokeX, lastStrokeY)
            if (nextX != lastStrokeX || nextY != lastStrokeY) {
                lineTo(nextX, nextY)
            }
        }

        lastStrokeX = nextX
        lastStrokeY = nextY

        val nextStroke = previousStroke.continueStroke(
            segmentPath,
            0L,
            STROKE_SEGMENT_MS,
            willContinue
        )
        activeStroke = nextStroke
        isStrokeInFlight = willContinue

        val gesture = GestureDescription.Builder()
            .addStroke(nextStroke)
            .build()

        dispatchGesture(gesture, if (willContinue) liveGestureCallback else null, mainHandler)
    }

    private fun finishLiveGesture() {
        if (!isGestureActive) return

        if (isStrokeInFlight) {
            pendingRelease = true
        } else {
            dispatchContinuationStroke(willContinue = false)
            resetGestureState()
        }
    }

    private fun resetGestureState() {
        activeStroke = null
        isGestureActive = false
        isStrokeInFlight = false
        pendingRelease = false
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
        resetGestureState()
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
        private const val SLEEP_DELAY_MS = 60000L // 60s
        private const val SLEEP_DELAY_MS_HIDING_DISABLED = 300000L // 5min

        // Длина одного сегмента живого жеста (мс): 16 ≈ 60 Гц
        private const val STROKE_SEGMENT_MS = 16L

        // Максимальный интервал между соседними нажатиями для тройного клика (мс)
        private const val TRIPLE_CLICK_WINDOW_MS = 450L

        // Скорость догоняния цели: меньше = плавнее (мягче), больше = резче (меньше задержка)
        private const val SMOOTHING_SPEED = 22f
        private const val SNAP_THRESHOLD_PX = 0.5f
        private const val DEFAULT_FRAME_DT_SEC = 1f / 120f
    }
}
