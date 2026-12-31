package com.fragranstea.screensolve.ui.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.fragranstea.screensolve.R
import com.fragranstea.screensolve.capture.FrameHolder
import com.fragranstea.screensolve.capture.ImagePipeline
import com.fragranstea.screensolve.capture.ProjectionSession
import com.fragranstea.screensolve.data.BubblePositionStore
import com.fragranstea.screensolve.data.HistoryStore
import com.fragranstea.screensolve.data.SecureKeyStore
import com.fragranstea.screensolve.data.SettingsStore
import com.fragranstea.screensolve.recognize.OcrRecognizer
import com.fragranstea.screensolve.recognize.SolveSession
import com.fragranstea.screensolve.recognize.SolveEngine
import com.fragranstea.screensolve.recognize.SolveError
import com.fragranstea.screensolve.recognize.SolveOutcome
import com.fragranstea.screensolve.ui.consent.ConsentActivity
import com.fragranstea.screensolve.ui.main.MainActivity
import com.fragranstea.screensolve.ui.region.PhotoCaptureActivity
import com.fragranstea.screensolve.ui.region.RegionSelectOverlay
import com.fragranstea.screensolve.util.DisplayUtils

/**
 * 持有悬浮球与截屏会话的前台服务。
 *
 * M1：悬浮球（显示/拖动/吸边/点击）、权限引导、位置记忆。
 * M2：**持续投屏会话** —— 首次点悬浮球时申请一次授权，之后会话常驻（[ProjectionSession]），
 *     每次点悬浮球直接取"当前这一帧"，不再反复弹系统授权框。
 *
 * 前台服务类型声明为 specialUse|mediaProjection：平时只用 specialUse；
 * 一旦要建立投屏会话，就按 Android 14+ 的要求**先**让前台服务带上 mediaProjection 类型，
 * **再**调用 getMediaProjection（顺序写反会直接抛 SecurityException）。
 */
class OverlayService :
    Service(),
    FloatingBubbleView.Listener,
    ProjectionSession.StopListener {

    private lateinit var windowManager: WindowManager
    private lateinit var positionStore: BubblePositionStore
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubble: FloatingBubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var projectionSession: ProjectionSession? = null
    @Volatile private var answerCard: AnswerCardOverlay? = null
    private var regionOverlay: RegionSelectOverlay? = null

    private lateinit var settingsStore: SettingsStore
    private lateinit var historyStore: HistoryStore

    private lateinit var solveEngine: SolveEngine

    /** 用户点悬浮球时若还没有会话，授权完成之后要把这次抓帧继续做完。 */
    private var capturePendingAfterConsent = false
    private var capturing = false

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        positionStore = BubblePositionStore(this)
        settingsStore = SettingsStore(this)
        solveEngine = SolveEngine(settingsStore, SecureKeyStore(this))
        historyStore = HistoryStore(this)
        startForegroundCompat()
        showBubble()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_RELEASE_SESSION -> releaseProjectionSession()
            ACTION_CONSENT_RESULT -> handleConsentResult(intent)
            ACTION_CONSENT_DENIED -> {
                capturePendingAfterConsent = false
                setBubbleVisible(true)
                toast(R.string.toast_capture_denied)
            }
            ACTION_RESTYLE -> rebuildBubble()
            ACTION_REGION_SELECTED -> handleRegionSelected()
            ACTION_PHOTO_READY -> {
                // 拍照中转 Activity 已经把照片放进 FrameHolder，这里直接进选区
                val photo = FrameHolder.frame
                if (photo == null) {
                    setBubbleVisible(true)
                    toast(R.string.photo_failed)
                } else {
                    launchRegionSelector(photo)
                }
            }
            ACTION_REGION_CANCELLED -> {
                FrameHolder.clear()
                setBubbleVisible(true)
            }
        }
        // 用 NOT_STICKY：进程被杀后不自动复活，避免用户以为已关闭却仍在运行
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        releaseProjectionSession()
        regionOverlay?.remove()
        regionOverlay = null
        FrameHolder.clear()
        answerCard?.remove()
        answerCard = null
        bubble?.let { view -> runCatching { windowManager.removeView(view) } }
        bubble = null
        bubbleParams = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转屏幕 / 分屏后，把悬浮球拉回可视范围并重新吸边
        val params = bubbleParams ?: return
        val view = bubble ?: return
        val bounds = DisplayUtils.screenBounds(this)
        params.x = params.x.coerceIn(0, (bounds.width() - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (bounds.height() - params.height).coerceAtLeast(0))
        snapToEdge(params, bounds)
        syncWindowPosition(params)
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    // ---------------- 截屏授权（无界面 Activity 中转回来） ----------------

    private fun handleConsentResult(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = intentExtra(intent, EXTRA_RESULT_DATA)

        if (resultCode != Activity.RESULT_OK || data == null) {
            capturePendingAfterConsent = false
            toast(R.string.toast_capture_denied)
            return
        }

        // 顺序很关键：Android 14+ 要求前台服务已经带上 mediaProjection 类型，才能调用 getMediaProjection
        promoteForegroundForProjection()

        val session = projectionSession ?: ProjectionSession(this).also {
            it.onStopped = this
            projectionSession = it
        }

        if (!session.start(resultCode, data)) {
            toast(R.string.toast_capture_failed)
            capturePendingAfterConsent = false
            return
        }

        isSessionActive = true
        toast(R.string.toast_session_ready)

        if (capturePendingAfterConsent) {
            capturePendingAfterConsent = false
            startCaptureFlow()
        }
    }

    override fun onProjectionStopped() {
        isSessionActive = false
        toast(R.string.toast_session_lost)
    }

    private fun releaseProjectionSession() {
        projectionSession?.let {
            it.onStopped = null
            it.release()
        }
        projectionSession = null
        isSessionActive = false
        capturePendingAfterConsent = false
    }

    // ---------------- 悬浮球 ----------------

    /**
     * 换了气泡样式/尺寸后重建窗口。
     *
     * 悬浮窗的宽高是在 LayoutParams 里定死的，改尺寸只能删了重加；
     * 位置沿用当前坐标（按新尺寸重新夹到屏幕内），用户不会觉得球"跳"了。
     */
    private fun rebuildBubble() {
        val visible = bubble?.visibility == View.VISIBLE
        val old = bubbleParams
        val keepX = old?.x
        val keepY = old?.y
        bubble?.let { runCatching { windowManager.removeView(it) } }
        bubble = null
        bubbleParams = null
        showBubble()
        setBubbleVisible(visible)
        val params = bubbleParams ?: return
        if (keepX != null && keepY != null) {
            val bounds = DisplayUtils.screenBounds(this)
            params.x = keepX.coerceIn(0, (bounds.width() - params.width).coerceAtLeast(0))
            params.y = keepY.coerceIn(0, (bounds.height() - params.height).coerceAtLeast(0))
            bubble?.let { view ->
                view.windowX = params.x
                view.windowY = params.y
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }
    }

    private fun showBubble() {
        if (bubble != null) return

        val bounds = DisplayUtils.screenBounds(this)
        val style = settingsStore.bubbleStyle
        val size = DisplayUtils.dp(this, style.sizeDp)
        val maxX = (bounds.width() - size).coerceAtLeast(0)
        val maxY = (bounds.height() - size).coerceAtLeast(0)

        val initialX = if (positionStore.hasPosition) positionStore.x else maxX - DisplayUtils.dp(this, EDGE_MARGIN_DP)
        val initialY = if (positionStore.hasPosition) positionStore.y else bounds.height() / 3

        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX.coerceIn(0, maxX)
            y = initialY.coerceIn(0, maxY)
        }

        val view = FloatingBubbleView(this, style).apply {
            listener = this@OverlayService
            windowX = params.x
            windowY = params.y
        }

        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            // 最常见的原因：用户没给 SYSTEM_ALERT_WINDOW，或授权后被系统撤销
            toast(R.string.toast_need_overlay_permission)
            stopSelf()
            return
        }

        bubble = view
        bubbleParams = params
    }

    override fun onBubbleDragged(x: Int, y: Int) {
        val params = bubbleParams ?: return
        val view = bubble ?: return
        val bounds = DisplayUtils.screenBounds(this)
        // 拖动中允许半个球出界（手感更自然），松手时再吸回来
        val half = params.width / 2
        params.x = x.coerceIn(-half, bounds.width() - half)
        params.y = y.coerceIn(0, (bounds.height() - params.height).coerceAtLeast(0))
        syncWindowPosition(params)
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    override fun onBubbleDragFinished(x: Int, y: Int) {
        val params = bubbleParams ?: return
        val view = bubble ?: return
        snapToEdge(params, DisplayUtils.screenBounds(this))
        syncWindowPosition(params)
        runCatching { windowManager.updateViewLayout(view, params) }
        positionStore.save(params.x, params.y)
    }

    override fun onBubbleTapped() {
        if (settingsStore.channel == SettingsStore.Channel.OCR && !OcrRecognizer.available) {
            toast(R.string.channel_ocr_blocked)
            return
        }
        // 拍照模式不需要录屏权限，直接调相机
        if (settingsStore.source == SettingsStore.Source.CAMERA) {
            launchPhotoCapture()
            return
        }

        if (projectionSession?.isActive == true) {
            startCaptureFlow()
        } else {
            // 悬浮球在 Service 里，而授权框只能由 Activity 发起 → 走无界面中转 Activity
            capturePendingAfterConsent = true
            startActivity(
                Intent(this, ConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    // ---------------- 抓帧 ----------------

    /**
     * 拍照模式入口：先把自己藏起来（相机预览里不该出现悬浮球），
     * 相机页拿到原图后会把选区界面拉起来，后续流程与截屏模式完全一致。
     */
    private fun launchPhotoCapture() {
        setBubbleVisible(false)
        try {
            startActivity(
                Intent(this, PhotoCaptureActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "拉起拍照流程失败", t)
            setBubbleVisible(true)
            toast(R.string.photo_no_camera)
        }
    }

    private fun startCaptureFlow() {
        if (capturing) return
        val session = projectionSession
        if (session == null || !session.isActive) {
            toast(R.string.toast_capture_failed)
            return
        }
        capturing = true
        val frameBefore = session.frameCount
        setBubbleVisible(false)

        Thread({
            val bitmap = try {
                session.awaitFrameAfter(frameBefore, FRAME_WAIT_TIMEOUT_MS)
                session.snapshot()
            } catch (e: Exception) {
                Log.e(TAG, "抓帧异常", e)
                null
            }
            onMain {
                capturing = false
                // 用户可能已停止服务或释放截屏，迟到的结果不能再打开全屏选区。
                if (projectionSession !== session || !session.isActive || bitmap == null) {
                    bitmap?.recycle()
                    setBubbleVisible(true)
                    if (projectionSession === session) toast(R.string.toast_capture_failed)
                } else {
                    launchRegionSelector(bitmap)
                }
            }
        }, "screensolve-capture").start()
    }

    /**
     * 弹出选区（悬浮窗）。
     *
     * 用悬浮窗而不是 Activity：不改变前台应用、没有转场动画。
     * 用户先前的反馈是"点悬浮球会闪一下跳到搜题助手"，根因就在那个 Activity。
     */
    private fun launchRegionSelector(frame: Bitmap) {
        regionOverlay?.remove()
        val overlay = RegionSelectOverlay(this, windowManager).apply {
            onConfirm = { cropped ->
                regionOverlay = null
                FrameHolder.frame = null
                handleCropped(cropped)
            }
            onCancel = {
                regionOverlay = null
                FrameHolder.clear()
                setBubbleVisible(true)
            }
        }
        regionOverlay = overlay
        FrameHolder.frame = frame
        overlay.show(frame)
    }

    /**
     * 用户在选区界面确认了区域：裁剪 → 压缩 → 调模型 → 填进答案卡片。
     *
     * 除了解析结果以外全部在工作线程执行：图片压缩和网络请求都慢，放主线程会卡 UI（ANR）。
     */
    private fun handleRegionSelected() {
        // 兼容旧入口（拍照中转 Activity 通过服务命令把裁剪结果带回来）
        val cropped = FrameHolder.cropped
        FrameHolder.frame = null
        FrameHolder.cropped = null
        if (cropped == null) {
            setBubbleVisible(true)
            toast(R.string.toast_capture_failed)
            return
        }
        handleCropped(cropped)
    }

    /** 拿到裁剪好的题目图，开始识题（截屏与拍照两条来源都汇到这里）。 */
    private fun handleCropped(cropped: Bitmap) {
        val channel = settingsStore.channel
        val useOcr = channel == SettingsStore.Channel.OCR
        if (useOcr && !OcrRecognizer.available) {
            cropped.recycle()
            setBubbleVisible(true)
            toast(R.string.channel_ocr_blocked)
            return
        }

        val card = showAnswerCard()
        card.showLoading(textOnly = useOcr)
        Thread({
            try {
                val ocrText = if (useOcr) OcrRecognizer.recognize(cropped) else null
                if (useOcr && ocrText.isNullOrBlank()) {
                    onCard(card) { card.showError(SolveError.OCR_EMPTY, null) }
                    return@Thread
                }

                // JPEG 也用于历史预览，只有视觉会话能拿到图片。
                val scaled = ImagePipeline.scaleToMaxLongSide(cropped)
                val jpeg = try {
                    ImagePipeline.toJpeg(scaled)
                } finally {
                    if (scaled !== cropped) scaled.recycle()
                }
                if (answerCard !== card) return@Thread
                val style = settingsStore.customPrompt
                val session = if (ocrText != null) SolveSession.text(style, ocrText) else SolveSession.vision(style, jpeg)
                when (val outcome = solveEngine.ask(session, onReasoning = reasoningFor(card))) {
                    is SolveOutcome.Success -> {
                        val entry = historyStore.save(jpeg, outcome.answer, channel, ocrText)
                        onCard(card) {
                            // 会话和记录 id 跟随这张卡片，旧请求不能改写新题。
                            card.onFollowUp = { question -> handleFollowUp(card, session, entry?.id, question) }
                            card.showAnswer(outcome.answer)
                            if (entry == null) toast(R.string.history_save_failed)
                        }
                    }
                    is SolveOutcome.Failure -> onCard(card) { card.showError(outcome.error, outcome.detail) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "识题流程异常：${e.javaClass.simpleName}")
                onCard(card) { card.showError(SolveError.UNKNOWN, null) }
            } finally {
                cropped.recycle()
            }
        }, "screensolve-solve").start()
    }

    private fun handleFollowUp(card: AnswerCardOverlay, session: SolveSession, historyId: Long?, question: String) {
        if (answerCard !== card) return
        val textOnly = !session.hasImage || settingsStore.channel == SettingsStore.Channel.OCR
        card.showLoading(textOnly, followUp = true)
        Thread({
            when (val outcome = solveEngine.ask(session, question, reasoningFor(card))) {
                is SolveOutcome.Success -> {
                    val saved = historyId?.let { historyStore.appendTurn(it, question, outcome.answer.toReplyText()) }
                    onCard(card) {
                        card.showAnswer(outcome.answer, reply = true)
                        if (saved == null) toast(R.string.history_save_failed)
                    }
                }
                is SolveOutcome.Failure -> onCard(card) { card.showFollowUpError(outcome.error, question) }
            }
        }, "screensolve-followup").start()
    }

    private fun onCard(card: AnswerCardOverlay, block: () -> Unit) {
        onMain { if (answerCard === card) block() }
    }

    private fun reasoningFor(card: AnswerCardOverlay): (String) -> Unit {
        var lastPost = 0L
        return { text ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastPost >= REASONING_THROTTLE_MS) {
                lastPost = now
                onCard(card) { card.showReasoning(text) }
            }
        }
    }

    private fun showAnswerCard(): AnswerCardOverlay {
        answerCard?.remove()

        // 答案卡片已改成"贴底、接近满宽"的阅读面板，会盖住悬浮球，
        // 所以显示卡片时先把悬浮球藏起来，关闭卡片时再恢复。
        setBubbleVisible(false)

        val card = AnswerCardOverlay(this, windowManager)
        card.onClosed = {
            if (answerCard === card) {
                answerCard = null
                setBubbleVisible(true)
            }
        }
        answerCard = card
        return card
    }

    private fun setBubbleVisible(visible: Boolean) {
        bubble?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /**
     * 吸边：留一点边距而不是完全贴死，因为现代机型屏幕左右边缘被系统返回手势占用，
     * 贴死会导致悬浮球很难拖出来。
     */
    private fun snapToEdge(params: WindowManager.LayoutParams, bounds: Rect) {
        val margin = DisplayUtils.dp(this, EDGE_MARGIN_DP)
        val maxX = (bounds.width() - params.width).coerceAtLeast(0)
        val maxY = (bounds.height() - params.height).coerceAtLeast(0)

        params.y = params.y.coerceIn(0, maxY)
        val centerX = params.x + params.width / 2f
        params.x = if (centerX < bounds.width() / 2f) {
            margin.coerceAtMost(maxX)
        } else {
            (maxX - margin).coerceAtLeast(margin.coerceAtMost(maxX))
        }
    }

    private fun syncWindowPosition(params: WindowManager.LayoutParams) {
        bubble?.let {
            it.windowX = params.x
            it.windowY = params.y
        }
    }

    // ---------------- 前台服务与通知 ----------------

    private fun startForegroundCompat() {
        createNotificationChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            foregroundMask(projecting = false),
        )
    }

    /** 建立投屏会话之前把 mediaProjection 类型补上（Android 14+ 的硬性顺序要求）。 */
    private fun promoteForegroundForProjection() {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            foregroundMask(projecting = true),
        )
    }

    private fun foregroundMask(projecting: Boolean): Int {
        var mask = 0
        if (projecting) {
            mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        return mask
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopService = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_overlay)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(openApp)
            .addAction(0, getString(R.string.notif_action_stop), stopService)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    // ---------------- 工具 ----------------

    private fun onMain(block: () -> Unit) {
        mainHandler.post(block)
    }

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    private fun intentExtra(intent: Intent, key: String): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Intent::class.java)
        } else {
            intent.getParcelableExtra(key)
        }

    companion object {
        const val ACTION_STOP = "com.fragranstea.screensolve.action.STOP_OVERLAY"
        const val ACTION_RELEASE_SESSION = "com.fragranstea.screensolve.action.RELEASE_SESSION"
        const val ACTION_CONSENT_RESULT = "com.fragranstea.screensolve.action.CONSENT_RESULT"
        const val ACTION_CONSENT_DENIED = "com.fragranstea.screensolve.action.CONSENT_DENIED"
        const val ACTION_REGION_SELECTED = "com.fragranstea.screensolve.action.REGION_SELECTED"
        const val ACTION_REGION_CANCELLED = "com.fragranstea.screensolve.action.REGION_CANCELLED"
        const val ACTION_PHOTO_READY = "com.fragranstea.screensolve.action.PHOTO_READY"
        const val ACTION_RESTYLE = "com.fragranstea.screensolve.action.RESTYLE"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val TAG = "OverlayService"
        private const val CHANNEL_ID = "overlay_service"
        private const val NOTIFICATION_ID = 1001

        private const val EDGE_MARGIN_DP = 4

        /** 等"隐藏悬浮球之后的新帧"的最长时间。隐藏本身是一次画面变化，所以新帧一定会来。 */
        private const val FRAME_WAIT_TIMEOUT_MS = 800L

        /** 思考过程刷新间隔：150ms 足够"有动静"，又不会把主线程刷爆。 */
        private const val REASONING_THROTTLE_MS = 150L

        /**
         * 供界面判断服务是否在运行。
         * 只用于本应用自己的服务，够用且没有 ActivityManager 那些兼容性问题。
         */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** 投屏会话是否已建立（会话常驻，界面只用来显示状态）。 */
        @Volatile
        var isSessionActive: Boolean = false
            private set

        /** 设置里改了气泡样式后调用：服务在跑就通知它重建。 */
        fun restyle(context: Context) {
            if (!isRunning) return
            runCatching {
                context.startService(
                    Intent(context, OverlayService::class.java).setAction(ACTION_RESTYLE),
                )
            }
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, OverlayService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }

        fun releaseSession(context: Context) {
            if (!isRunning || !isSessionActive) return
            context.startService(
                Intent(context, OverlayService::class.java).setAction(ACTION_RELEASE_SESSION),
            )
        }

        /** 授权成功：把 resultCode 与授权 Intent 转交给服务。 */
        fun deliverConsent(context: Context, resultCode: Int, data: Intent) {
            if (!isRunning) return
            val intent = Intent(context, OverlayService::class.java)
                .setAction(ACTION_CONSENT_RESULT)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
        }

        fun deliverConsentDenied(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, OverlayService::class.java)
                .setAction(ACTION_CONSENT_DENIED)
            ContextCompat.startForegroundService(context, intent)
        }

        /** 选区完成：裁剪结果放在 [FrameHolder.cropped]，这里只负责通知服务继续。 */
        /** 拍照中转 Activity 拿到照片后调用：让服务弹出选区。 */
        fun notifyPhotoReady(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_PHOTO_READY)
            ContextCompat.startForegroundService(context, intent)
        }

        fun notifyRegionSelected(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, OverlayService::class.java)
                .setAction(ACTION_REGION_SELECTED)
            ContextCompat.startForegroundService(context, intent)
        }

        fun notifyRegionCancelled(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, OverlayService::class.java)
                .setAction(ACTION_REGION_CANCELLED)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
