package com.fragranstea.screensolve.ui.history

import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.fragranstea.screensolve.R
import com.fragranstea.screensolve.data.HistoryEntry
import com.fragranstea.screensolve.data.HistoryStore
import com.fragranstea.screensolve.data.HistoryTurn
import com.fragranstea.screensolve.data.SecureKeyStore
import com.fragranstea.screensolve.data.SettingsStore
import com.fragranstea.screensolve.recognize.SolveError
import com.fragranstea.screensolve.recognize.SolveEngine
import com.fragranstea.screensolve.recognize.SolveOutcome
import com.fragranstea.screensolve.recognize.SolveSession
import com.fragranstea.screensolve.ui.messageRes
import com.fragranstea.screensolve.util.DisplayUtils
import com.fragranstea.screensolve.util.ImagePreview
import com.fragranstea.screensolve.util.MathContent
import io.noties.markwon.Markwon
import java.io.IOException

/**
 * 一条历史记录的**会话视图**：题目图 + 首轮问答 + 后续追问，并且能接着问。
 *
 * 为什么要有这个页面（而不是弹窗）：用户翻历史的目的基本就三件事 ——
 * 看当时框的是哪道题、再读一遍答案、接着问一句。弹窗三样都别扭
 * （看图会把弹窗顶掉，还没地方输入）。
 *
 * 追问恢复首轮输入与已成功的对话，预览图和模型输入分开处理。
 */
class ConversationActivity : AppCompatActivity() {

    private lateinit var store: HistoryStore
    private lateinit var settings: SettingsStore
    private lateinit var engine: SolveEngine

    private val markwon: Markwon by lazy { Markwon.create(this) }
    private val density by lazy { DisplayUtils.density(this) }

    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var sendButton: Button
    private lateinit var modeHint: TextView
    private var thinkingView: TextView? = null

    private var entry: HistoryEntry? = null

    /** 懒创建：只有真的追问了才需要它（要读 Key、建消息数组） */
    @Volatile private var session: SolveSession? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val id = intent.getLongExtra(EXTRA_ENTRY_ID, 0L)
        store = HistoryStore(this)
        settings = SettingsStore(this)
        engine = SolveEngine(settings, SecureKeyStore(this))

        entry = store.entry(id)
        if (entry == null) {
            Toast.makeText(this, R.string.history_missing, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(buildLayout())
        renderConversation()
        savedInstanceState?.getString(DRAFT)?.let { input.setText(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DRAFT, input.text.toString())
    }

    override fun onResume() {
        super.onResume()
        val entry = entry ?: return
        val hasImage = session?.hasImage ?: ((store.imageFile(entry)?.length() ?: 0L) > 0L)
        modeHint.setText(
            when {
                hasImage && entry.maySendImage(settings.channel) -> R.string.conversation_with_image
                entry.channel == null -> R.string.conversation_legacy
                else -> R.string.conversation_text_only
            },
        )
    }

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageBg())
            fitsSystemWindows = true
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(surface())
        }
        bar.addView(
            Button(this).apply {
                text = getString(R.string.conversation_back)
                setOnClickListener { finish() }
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        bar.addView(
            TextView(this).apply {
                text = getString(R.string.conversation_title)
                textSize = 16f
                setPadding(dp(12), 0, 0, 0)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        bar.addView(
            Button(this).apply {
                text = getString(R.string.conversation_copy_all)
                setOnClickListener { copyAll() }
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        scroll = ScrollView(this).apply {
            addView(content, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        modeHint = TextView(this).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@ConversationActivity, R.color.text_muted))
            setBackgroundColor(surface())
            setPadding(dp(14), dp(8), dp(14), 0)
        }
        root.addView(modeHint, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(surface())
        }
        input = EditText(this).apply {
            hint = getString(R.string.answer_follow_up_hint)
            textSize = 14f
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            // 输入行背景是我们自己画的，所以文字/提示色也必须显式指定，
            // 否则夜间模式下会出现"白底白字"，看起来像输入框坏了
            setTextColor(colorTextPrimary())
            setHintTextColor(ContextCompat.getColor(this@ConversationActivity, R.color.text_hint))
        }
        sendButton = Button(this).apply {
            text = getString(R.string.answer_follow_up_send)
            setOnClickListener { submit() }
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        inputRow.addView(
            sendButton,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) },
        )
        root.addView(inputRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        return root
    }

    private fun renderConversation() {
        val entry = entry ?: return
        content.removeAllViews()

        // 题目图：点一下全屏看
        store.imageFile(entry)?.let { file ->
            val bitmap = BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = 2 },
            )
            if (bitmap != null) {
                val image = ImageView(this).apply {
                    setImageBitmap(bitmap)
                    contentDescription = getString(R.string.history_view_image)
                    // 固定高度上限：题目图只是"当时框了哪道题"的凭证，
                    // 让它按原图比例铺满整屏会把下面的答案挤到很远的地方
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(0xFFEEEEEE.toInt())
                    setOnClickListener { showFullImage() }
                }
                content.addView(
                    image,
                    LinearLayout.LayoutParams(MATCH_PARENT, dp(180)).apply {
                        bottomMargin = dp(12)
                    },
                )
            }
        }

        addSection(R.string.answer_label_question, entry.question.ifBlank { entry.ocrText.orEmpty() })
        addSection(R.string.answer_label_answer, entry.answer, bold = true)
        entry.steps.forEachIndexed { index, step ->
            addSection(
                if (index == 0) R.string.answer_label_steps else 0,
                getString(R.string.answer_step_item, index + 1, step),
            )
        }
        if (entry.conclusion.isNotBlank()) {
            addSection(0, entry.conclusion, muted = true)
        }

        if (entry.turns.isNotEmpty()) {
            content.addView(
                divider(),
                LinearLayout.LayoutParams(MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(14); bottomMargin = dp(6)
                },
            )
        }
        entry.turns.forEach { addTurn(it) }
    }

    private fun addTurn(turn: HistoryTurn) {
        addBubble(turn.question, fromUser = true)
        addBubble(turn.answer, fromUser = false)
    }

    /**
     * 一轮追问的两条气泡。
     *
     * 按聊天习惯排：**我问的靠右**（浅蓝），**模型答的靠左**（白底）。
     * 这样翻历史时"谁说的"一眼就分得清，不用读小标题。
     */
    private fun addBubble(text: String, fromUser: Boolean) {
        if (text.isBlank()) return
        val maxBubbleWidth = (DisplayUtils.screenBounds(this).width() * 0.78f).toInt()

        // 气泡内部也换成容器：长公式单独成块可横向滑动
        val bodyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(
                    ContextCompat.getColor(
                        this@ConversationActivity,
                        if (fromUser) R.color.bubble_user else R.color.bubble_ai,
                    ),
                )
                if (!fromUser) {
                    setStroke(dp(1), ContextCompat.getColor(this@ConversationActivity, R.color.surface_border))
                }
            }
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        MathContent.populate(
            container = bodyBox,
            context = this,
            markwon = markwon,
            raw = text,
            textSizePx = 15f * density,
            color = colorTextPrimary(),
            maxWidthPx = maxBubbleWidth - dp(26) - dp(24),
            lineSpacingDp = 5f,
            fillWidth = false,
            style = { tv ->
                tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                tv.setTextColor(colorTextPrimary())
            },
        )
        bubble.addView(bodyBox, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (fromUser) Gravity.END else Gravity.START
            setPadding(0, dp(6), 0, 0)
        }
        row.addView(bubble, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        content.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun copyText(text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("screensolve", text))
        Toast.makeText(this, R.string.answer_copied, Toast.LENGTH_SHORT).show()
    }

    /**
     * 加一段"小标题 + 正文"。
     * @param labelRes 0 表示不加标题
     */
    private fun addSection(labelRes: Int, text: String, bold: Boolean = false, muted: Boolean = false) {
        if (text.isBlank()) return
        if (labelRes != 0) {
            content.addView(
                TextView(this).apply {
                    setText(labelRes)
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@ConversationActivity, R.color.text_hint))
                    setPadding(0, dp(10), 0, dp(2))
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
        }

        // 用容器而不是单个 TextView：超宽公式要单独成块并支持横向滑动
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val textSizeSp = if (bold) 22f else 15f
        val color = if (muted) {
            ContextCompat.getColor(this, R.color.text_muted)
        } else {
            colorTextPrimary()
        }
        val maxWidth = (DisplayUtils.screenBounds(this).width() - dp(40) - dp(28))
        MathContent.populate(
            container = box,
            context = this,
            markwon = markwon,
            raw = text,
            textSizePx = textSizeSp * density,
            color = color,
            maxWidthPx = maxWidth,
            lineSpacingDp = 5f,
            fillWidth = true,
            style = { tv ->
                tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                tv.setTextColor(color)
                tv.typeface = if (bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            },
        )
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(ContextCompat.getColor(this@ConversationActivity, R.color.surface_border))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1))
    }

    // ---------------- 追问 ----------------

    private fun submit() {
        if (busy) return
        val question = input.text?.toString()?.trim().orEmpty()
        if (question.isEmpty()) return
        val entry = entry ?: return

        input.setText("")
        setBusy(true)
        val pendingIndex = content.childCount
        addBubble(question, fromUser = true)
        addThinking()
        scrollDown()

        Thread({
            var lastPost = 0L
            val outcome = try {
                val active = session ?: SolveSession.restore(entry, settings.customPrompt, settings.channel) {
                    try {
                        store.imageFile(entry)?.readBytes()
                    } catch (_: IOException) {
                        null // 记录被淘汰或预览文件丢失时仍可用题干继续追问
                    }
                }.also { session = it }
                engine.ask(active, question) { text ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPost >= 150L) {
                        lastPost = now
                        val tail = text.takeLast(60)
                        runOnUiThread { thinkingView?.text = getString(R.string.answer_thinking, tail) }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "追问异常：${e.javaClass.simpleName}")
                SolveOutcome.Failure(SolveError.UNKNOWN)
            }

            // 页面即使已经关闭，成功的回答也应该保存到原记录。
            val reply = (outcome as? SolveOutcome.Success)?.answer?.toReplyText()
            val updated = reply?.let { store.appendTurn(entry.id, question, it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setBusy(false)
                thinkingView?.let { content.removeView(it) }
                thinkingView = null
                when (outcome) {
                    is SolveOutcome.Success -> {
                        val answer = checkNotNull(reply)
                        this@ConversationActivity.entry = updated ?: entry.copy(
                            turns = entry.turns + HistoryTurn(question, answer, System.currentTimeMillis()),
                        )
                        if (updated == null) Toast.makeText(this, R.string.history_save_failed, Toast.LENGTH_LONG).show()
                        addBubble(answer, fromUser = false)
                        scrollDown()
                    }
                    is SolveOutcome.Failure -> {
                        content.removeViewAt(pendingIndex)
                        input.setText(question)
                        input.setSelection(question.length)
                        Toast.makeText(this, outcome.error.messageRes(), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, "screensolve-history-followup").start()
    }

    private fun addThinking() {
        thinkingView = TextView(this).apply {
            text = getString(R.string.answer_follow_up_loading)
            textSize = 14f
            setTextColor(0xFF1F6FEB.toInt())
            setPadding(0, dp(8), 0, dp(8))
        }
        content.addView(thinkingView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun setBusy(value: Boolean) {
        busy = value
        sendButton.isEnabled = !value
        input.isEnabled = !value
    }

    private fun scrollDown() {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyAll() {
        val entry = entry ?: return
        val text = buildString {
            appendLine(entry.toContextText())
            entry.turns.forEach { turn ->
                appendLine()
                appendLine("Q：${turn.question}")
                appendLine("A：${turn.answer}")
            }
        }
        copyText(text)
    }

    private fun showFullImage() {
        val file = entry?.let { store.imageFile(it) } ?: return
        ImagePreview.show(this, file)
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private fun pageBg(): Int = ContextCompat.getColor(this, R.color.page_bg)

    private fun surface(): Int = ContextCompat.getColor(this, R.color.surface)

    private fun colorTextPrimary(): Int = ContextCompat.getColor(this, R.color.text_primary)

    companion object {
        /** 打开会话视图时传历史记录 id */
        const val EXTRA_ENTRY_ID = "entry_id"

        private const val DRAFT = "draft"

        private const val TAG = "Conversation"
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
