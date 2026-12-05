// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Dmytro Klymentiev
package com.voxmanager.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.voxmanager.R
import com.voxmanager.ai.LiveTranslator
import com.voxmanager.ai.Summarizer
import com.voxmanager.data.ConversationStore
import com.voxmanager.data.Entry
import com.voxmanager.data.Summary
import com.voxmanager.data.Utterance
import com.voxmanager.speech.ConversationRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * Conversation mode: transcribes the room continuously while this screen is open.
 * Works without a PC and never sends anything to one; the transcript and its summary
 * cards stay on the phone for three days. Listening stops when the screen is left
 * (v0: screen-on only).
 *
 * The transcript is a column of paragraph TextViews with summary cards between them,
 * in time order. The recognizer cuts an utterance at every short breath, often
 * mid-sentence, so utterances closer than [PARAGRAPH_GAP_MS] flow on in one paragraph
 * and a real pause starts the next one; a paragraph of [PARAGRAPH_MAX_CHARS] also ends,
 * so with translation on the screen reads English, Russian, English, Russian. No time
 * labels on screen (they read as noise); the times are in the stored file, where the
 * summary windows need them.
 */
class ConversationFragment : Fragment(), ConversationRecorder.Listener {

    companion object {
        /** Conversations are recognized in English for now. */
        private const val LANGUAGE = "en-US"
        private const val PARAGRAPH_GAP_MS = 1500L
        /** A paragraph this long takes no more utterances. Lecture-style speech has gaps
         *  under a second between sentences, so the pause rule alone grew one endless
         *  paragraph with its translation far below the English. The
         *  recognizer gives no punctuation, but one utterance is about one sentence
         *  (30-150 chars), so ~200 chars closes a block after 2-3 sentences. */
        private const val PARAGRAPH_MAX_CHARS = 200
        private const val MIN = 60_000L
        private val WINDOWS = listOf("since", "m5", "h1", "all")
    }

    private lateinit var store: ConversationStore
    private var recorder: ConversationRecorder? = null
    private var summarizer: Summarizer? = null
    private var nanoSupported = false
    private var translator: LiveTranslator? = null
    /** The top-row toggle: translation under every paragraph. Remembered. */
    private var translateAll = false
    private lateinit var translateButton: ImageView
    private lateinit var file: File
    private val entries = mutableListOf<Entry>()
    private var partial = ""

    private lateinit var status: TextView
    private lateinit var recDot: View
    private lateinit var recButton: ImageView
    private lateinit var moreButton: ImageView
    private lateinit var scroll: ScrollView
    private lateinit var transcript: LinearLayout
    private lateinit var summarizeButton: TextView

    private val inkColor = 0xFFECECF7.toInt()
    private val faintColor = 0xFF5E5E7C.toInt()
    private val mutedColor = 0xFF9A9AB5.toInt()
    private val recTextColor = 0xFFFFB3C0.toInt()

    /** A paragraph on screen: its view, its finished text and when its last word ended. */
    private class Para(val view: TextView, var text: String, var end: Long) {
        /** Translation shown for this paragraph alone (tapped), independent of the toggle. */
        var open = false
        /** Last translation and the text it was made from (the paragraph may have grown). */
        var tr: String? = null
        var trFor = ""
        var trPending = false
    }

    /** A summary card on screen and the work filling it. */
    private class Card(val view: View, var summary: Summary, var job: Job? = null) {
        /** Shown in the translation language (card's own toggle, not kept). */
        var translated = false
        /** Last translation and the summary text it was made from (a redo replaces it). */
        var tr: String? = null
        var trFor = ""
        var trPending = false
        /** The text on screen: the translation when it is on and current. */
        fun shownText() = if (translated && tr != null && trFor == summary.text) tr!! else summary.text
    }

    /** When this recording started (elapsed realtime), for the timer in the top row. */
    private var recStartedAt = 0L
    private var dotPulse: ObjectAnimator? = null
    private val timerTick = object : Runnable {
        override fun run() {
            if (recorder?.isRunning() != true || !isAdded) return
            val s = (SystemClock.elapsedRealtime() - recStartedAt) / 1000
            status.text = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
                          else "%02d:%02d".format(s / 60, s % 60)
            status.postDelayed(this, 1000)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_conversation, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        status = view.findViewById(R.id.convStatus)
        recDot = view.findViewById(R.id.recDot)
        recButton = view.findViewById(R.id.recButton)
        moreButton = view.findViewById(R.id.moreButton)
        translateButton = view.findViewById(R.id.translateButton)
        translateButton.setOnClickListener {
            translateAll = !translateAll
            prefs().edit().putBoolean(LiveTranslator.PREF_ON, translateAll).apply()
            tintTranslate()
            if (translateAll) ensureTranslator()
            redrawParas()
        }
        scroll = view.findViewById(R.id.transcriptScroll)
        transcript = view.findViewById(R.id.transcript)
        summarizeButton = view.findViewById(R.id.summarizeButton)

        store = ConversationStore(requireContext())
        recButton.setOnClickListener { if (recorder?.isRunning() == true) stopListening() else startListening() }
        moreButton.setOnClickListener { showMenu() }
        summarizeButton.setOnClickListener { addSummary() }

        // Summaries need Gemini Nano; phones without it (no AICore) simply don't get the button.
        val s = Summarizer()
        summarizer = s
        viewLifecycleOwner.lifecycleScope.launch {
            nanoSupported = s.isSupported()
            updateSummarizeButton()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        summarizer?.close()
        summarizer = null
        translator?.close()
        translator = null
    }

    private fun prefs() = requireContext().getSharedPreferences("voice_settings", android.content.Context.MODE_PRIVATE)

    // ---- translation ----

    private fun tintTranslate() {
        translateButton.setColorFilter(if (translateAll) 0xFFB49CFF.toInt() else 0xFF6E6E8A.toInt())
    }

    /** A translator for the language chosen in Settings, its model downloaded on first use. */
    private fun ensureTranslator() {
        val target = prefs().getString(LiveTranslator.PREF_TARGET, null) ?: LiveTranslator.DEFAULT_TARGET
        translator?.let { if (it.target == target) return else it.close() }
        val t = LiveTranslator(target)
        translator = t
        val bar = Snackbar.make(requireView(),
            getString(R.string.translate_downloading, java.util.Locale(target).getDisplayLanguage(java.util.Locale.ENGLISH)),
            Snackbar.LENGTH_INDEFINITE)
        // Only say "downloading" if it takes a moment; an installed model is ready at once.
        val showBar = Runnable { if (!t.ready) bar.show() }
        transcript.postDelayed(showBar, 600)
        t.prepare(
            onReady = {
                transcript.removeCallbacks(showBar); bar.dismiss()
                if (isAdded && translator === t) redrawParas()
            },
            onError = { e ->
                transcript.removeCallbacks(showBar); bar.dismiss()
                if (isAdded) Snackbar.make(requireView(), getString(R.string.translate_failed, e.message ?: ""), Snackbar.LENGTH_LONG).show()
            })
    }

    private fun redrawParas() = stickToBottom {
        for (i in 0 until transcript.childCount) when (val tag = transcript.getChildAt(i).tag) {
            is Para -> draw(tag)
            // A card waiting for the model download gets its translation now.
            is Card -> if (tag.translated && tag.job?.isActive != true) drawCard(tag, working = false, message = null)
        }
    }

    /** Translation of a summary card, line by line so the topic titles and bullets
     *  that [formatSummary] styles keep their shape. Redraws the card when done. */
    private fun requestCardTranslation(card: Card) {
        val t = translator ?: return
        val source = card.summary.text
        if (!t.ready || card.trPending || source.isEmpty() || card.trFor == source) return
        card.trPending = true
        val lines = source.lines()
        val out = arrayOfNulls<String>(lines.size)
        var left = lines.size
        val finish = {
            card.trPending = false
            card.tr = out.joinToString("\n")
            card.trFor = source
            if (isAdded && card.translated && card.job?.isActive != true)
                stickToBottom { drawCard(card, working = false, message = null) }
        }
        lines.forEachIndexed { i, line ->
            val bullet = line.startsWith("•")
            val body = if (bullet) line.removePrefix("•").trimStart() else line
            if (body.isBlank()) {
                out[i] = line
                if (--left == 0) finish()
            } else t.translate(body) { r ->
                out[i] = if (bullet) "• $r" else r
                if (--left == 0) finish()
            }
        }
    }

    /** Translation for [p] if it is missing or older than the paragraph; redraws when done. */
    private fun requestTranslation(p: Para) {
        val t = translator ?: return
        if (!t.ready || p.trPending || p.text.isEmpty() || p.trFor == p.text) return
        p.trPending = true
        val source = p.text
        t.translate(source) { result ->
            p.trPending = false
            p.tr = result
            p.trFor = source
            // The translation lands later and adds lines; without this the view fell
            // off the bottom and the next words were no longer followed.
            if (isAdded) stickToBottom { draw(p) }
        }
    }

    override fun onResume() {
        super.onResume()
        store.purgeOld()
        file = store.current()
        entries.clear()
        entries.addAll(store.load(file))
        // Translation toggle as left; a language changed in Settings swaps the translator.
        translateAll = prefs().getBoolean(LiveTranslator.PREF_ON, false)
        tintTranslate()
        if (translateAll) ensureTranslator()
        renderIdle()
        rebuild()
    }

    override fun onPause() {
        super.onPause()
        stopListening()   // screen-on only: never transcribe in the background
    }

    // ---- recording ----

    private fun startListening() {
        if (!ConversationRecorder.isSupported()) {
            status.text = getString(R.string.conv_needs_android13)
            return
        }
        val r = ConversationRecorder(requireContext(), LANGUAGE, this)
        recorder = r
        r.start()
        if (!r.isRunning()) return   // onFatalError already explained why
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Recording look: the top-right button turns into stop; a pulsing red dot and the
        // timer in the top row say it is on. Nothing animates near the text.
        recButton.setImageResource(R.drawable.ic_rec_stop)
        recButton.contentDescription = getString(R.string.conv_stop)
        recDot.visibility = View.VISIBLE
        status.setTextColor(recTextColor)
        dotPulse?.cancel()
        dotPulse = ObjectAnimator.ofFloat(recDot, View.ALPHA, 1f, 0.25f).apply {
            duration = 650
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
        recStartedAt = SystemClock.elapsedRealtime()
        status.removeCallbacks(timerTick)
        timerTick.run()
        removePrompt()
    }

    private fun stopListening() {
        recorder?.stop()
        recorder = null
        if (isAdded) renderIdle()
    }

    private fun renderIdle() {
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status.removeCallbacks(timerTick)
        dotPulse?.cancel()
        dotPulse = null
        recDot.visibility = View.GONE
        status.setTextColor(faintColor)
        recButton.setImageResource(R.drawable.ic_rec_start)
        recButton.contentDescription = getString(R.string.cd_conv_button)
        renderStatus()
        if (entries.isEmpty()) showPrompt()
    }

    private fun startNewConversation() {
        recorder?.stop()   // flushes the utterance in progress into the old file
        val wasRunning = recorder != null
        recorder = null
        file = store.newConversation()
        entries.clear()
        partial = ""
        rebuild()
        Toast.makeText(requireContext(), R.string.conv_new_started, Toast.LENGTH_SHORT).show()
        if (wasRunning) startListening() else renderIdle()
    }

    // ---- ConversationRecorder.Listener ----

    override fun onUtterance(text: String, startMillis: Long, endMillis: Long) {
        val u = Utterance(startMillis, text, endMillis)
        entries.add(u)
        store.append(file, u)
        partial = ""
        if (!isAdded) return
        stickToBottom { addUtterance(u) }
        updateSummarizeButton()
    }

    override fun onPartial(text: String) {
        partial = text
        if (isAdded) stickToBottom { drawPartial() }
    }

    override fun onRms(rmsdB: Float) {}   // no live wave while recording (by design)

    override fun onFatalError(code: Int) {
        recorder = null
        if (!isAdded) return
        renderIdle()
        status.text = getString(R.string.conv_error, code)
    }

    // ---- menu ----

    private fun showMenu() {
        val hasText = entries.any { it is Utterance }
        val menu = PopupMenu(requireContext(), moreButton)
        menu.menu.add(0, 1, 0, R.string.conv_new)
        menu.menu.add(0, 2, 1, R.string.conv_share_transcript).isEnabled = hasText
        menu.menu.add(0, 3, 2, R.string.settings)
        menu.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> startNewConversation()
                2 -> shareTranscript()
                3 -> startActivity(Intent(requireContext(), SettingsActivity::class.java))
            }
            true
        }
        menu.show()
    }

    /** Plain text through the Android share sheet (mail, messengers). Paragraphs
     *  follow the same pause rule as the screen; summaries are left out. */
    private fun shareTranscript() {
        val sb = StringBuilder()
        var prevEnd = 0L
        var paraLen = 0
        for (u in entries.filterIsInstance<Utterance>()) {
            if (sb.isNotEmpty()) {
                if (startsNewPara(paraLen, u.t - prevEnd)) { sb.append("\n\n"); paraLen = 0 } else sb.append(" ")
            }
            sb.append(u.text)
            paraLen += u.text.length
            prevEnd = u.end
        }
        share(getString(R.string.conv_share_subject), sb.toString())
    }

    private fun share(subject: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(send, null))
    }

    // ---- transcript rendering ----

    private fun renderStatus() {
        if (recorder?.isRunning() == true) return   // the timer owns it
        val n = entries.count { it is Utterance }
        status.text = if (n == 0) getString(R.string.conv_kept)
            else resources.getQuantityString(R.plurals.conv_phrases, n, n) + " · " + getString(R.string.conv_kept_short)
    }

    private fun updateSummarizeButton() {
        summarizeButton.visibility =
            if (nanoSupported && entries.any { it is Utterance }) View.VISIBLE else View.GONE
    }

    /** Lays out the whole transcript again (load, new conversation, undo). */
    private fun rebuild() {
        transcript.removeAllViews()
        for (e in entries) when (e) {
            is Utterance -> addUtterance(e)
            is Summary -> addCard(e, run = false)
        }
        drawPartial()
        if (entries.isEmpty() && recorder == null) showPrompt()
        renderStatus()
        updateSummarizeButton()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun lastPara(): Para? =
        transcript.getChildAt(transcript.childCount - 1)?.tag as? Para

    private fun newPara(): Para {
        val tv = TextView(requireContext()).apply {
            setTextColor(inkColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setLineSpacing(0f, 1.2f)
        }
        val p = Para(tv, "", 0L)
        tv.tag = p
        // Tap a paragraph: its translation alone opens or closes under it.
        tv.setOnClickListener {
            if (translateAll || p.text.isEmpty()) return@setOnClickListener
            p.open = !p.open
            if (p.open) ensureTranslator()
            draw(p)
        }
        val prev = lastPara()
        transcript.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        prev?.let { draw(it) }   // it is no longer last: drop its in-progress tail
        return p
    }

    private fun addUtterance(u: Utterance) {
        removePrompt()
        val last = lastPara()
        val p = if (last != null && (last.text.isEmpty() || !startsNewPara(last.text.length, u.t - last.end))) last else newPara()
        p.text = if (p.text.isEmpty()) u.text else p.text + " " + u.text
        p.end = u.end
        draw(p)
    }

    /** Screen and shared text cut paragraphs the same way: a real pause, or a full block. */
    private fun startsNewPara(paraLen: Int, gapMs: Long) =
        gapMs > PARAGRAPH_GAP_MS || paraLen >= PARAGRAPH_MAX_CHARS

    /** The utterance in progress, muted, on the end of the last paragraph. */
    private fun drawPartial() {
        val p = lastPara() ?: if (partial.isNotBlank()) newPara() else return
        draw(p)
    }

    private fun draw(p: Para) {
        val isLast = transcript.getChildAt(transcript.childCount - 1) === p.view
        val sb = SpannableStringBuilder(p.text)
        if (isLast && partial.isNotBlank()) {
            if (sb.isNotEmpty()) sb.append(" ")
            val start = sb.length
            sb.append(partial)
            sb.setSpan(ForegroundColorSpan(mutedColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        // Translation under the paragraph, smaller and lavender. Only finished words are
        // translated; while a paragraph grows the previous translation stays until the
        // new one is ready, so the line under it does not flicker.
        if ((translateAll || p.open) && p.text.isNotEmpty()) {
            requestTranslation(p)
            p.tr?.let { tr ->
                sb.append("\n")
                val start = sb.length
                sb.append(tr)
                sb.setSpan(ForegroundColorSpan(0xFFB7B0E8.toInt()), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(android.text.style.RelativeSizeSpan(0.85f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        p.view.text = sb
    }

    private fun showPrompt() {
        if (transcript.findViewWithTag<View>("prompt") != null) return
        val tv = TextView(requireContext()).apply {
            tag = "prompt"
            text = getString(R.string.conv_prompt)
            setTextColor(faintColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = android.view.Gravity.CENTER
        }
        transcript.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun removePrompt() {
        transcript.findViewWithTag<View>("prompt")?.let { transcript.removeView(it) }
    }

    /** Keeps the newest text in view, unless the user scrolled up to read. */
    private fun stickToBottom(change: () -> Unit) {
        val atBottom = !scroll.canScrollVertically(1)
        change()
        if (atBottom) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---- summary cards ----

    /** "Summarize": a card at the end of the transcript, by default covering everything
     *  since the previous summary; its window can be changed on the card. */
    private fun addSummary() {
        val now = System.currentTimeMillis()
        val from = windowStart("since", now)
        // Nothing said since the last summary: a card saying so on every press is noise.
        if (entries.none { it is Utterance && it.t >= from }) {
            Snackbar.make(requireView(), R.string.summary_nothing_new, Snackbar.LENGTH_SHORT).show()
            return
        }
        val s = Summary(t = now, window = "since", from = from, text = "")
        entries.add(s)
        addCard(s, run = true)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun windowStart(window: String, at: Long): Long = when (window) {
        "m5" -> at - 5 * MIN
        "h1" -> at - 60 * MIN
        "all" -> 0L
        else -> entries.filterIsInstance<Summary>().filter { it.t < at }.maxOfOrNull { it.t } ?: 0L
    }

    private fun windowLabel(window: String) = getString(when (window) {
        "m5" -> R.string.window_m5_long
        "h1" -> R.string.window_h1_long
        "all" -> R.string.window_all_long
        else -> R.string.window_since_long
    })

    private fun addCard(s: Summary, run: Boolean) {
        removePrompt()
        val v = layoutInflater.inflate(R.layout.item_summary_card, transcript, false)
        val card = Card(v, s)
        v.tag = card
        val prev = lastPara()
        transcript.addView(v)
        prev?.let { draw(it) }   // the next words go below the card, not on that paragraph
        v.findViewById<View>(R.id.cardShare).setOnClickListener {
            // Shares what is on screen: the translation when the card shows it.
            share(getString(R.string.summary_share_subject),
                getString(R.string.summary_title, windowLabel(card.summary.window)) + "\n\n" + card.shownText())
        }
        v.findViewById<View>(R.id.cardTranslate).setOnClickListener {
            card.translated = !card.translated
            if (card.translated) ensureTranslator()
            drawCard(card, working = false, message = null)
        }
        v.findViewById<View>(R.id.cardDelete).setOnClickListener { deleteCard(card) }
        val chips = listOf(R.id.chipSince, R.id.chipM5, R.id.chipH1, R.id.chipAll)
        chips.forEachIndexed { i, id ->
            // Tapping a chip (also the current one, as a retry) redoes the summary for that
            // window. The old text stays until the new one is ready, so Undo and a failed
            // run never leave an empty card.
            v.findViewById<View>(id).setOnClickListener {
                card.summary = card.summary.copy(window = WINDOWS[i], from = windowStart(WINDOWS[i], card.summary.t))
                runSummary(card)
            }
        }
        if (run) runSummary(card) else drawCard(card, working = false, message = null)
    }

    private fun drawCard(card: Card, working: Boolean, message: String?) {
        val v = card.view
        v.findViewById<TextView>(R.id.cardTitle).text = getString(R.string.summary_title, windowLabel(card.summary.window))
        v.findViewById<View>(R.id.cardProgress).visibility = if (working) View.VISIBLE else View.GONE
        if (working && message != null) v.findViewById<TextView>(R.id.cardProgressText).text = message
        val body = v.findViewById<TextView>(R.id.cardBody)
        // English stays on screen until its translation is ready (on-device, usually instant).
        if (card.translated && !working) requestCardTranslation(card)
        val bodyText = if (working) "" else message ?: card.shownText()
        body.text = if (message == null) formatSummary(bodyText) else bodyText
        body.visibility = if (bodyText.isEmpty()) View.GONE else View.VISIBLE
        body.setTextColor(if (message != null && !working) mutedColor else inkColor)
        val done = card.summary.text.isNotEmpty() && !working
        v.findViewById<View>(R.id.cardShare).visibility = if (done) View.VISIBLE else View.GONE
        v.findViewById<ImageView>(R.id.cardTranslate).apply {
            visibility = if (done) View.VISIBLE else View.GONE
            setColorFilter(if (card.translated) 0xFFB49CFF.toInt() else 0xFF6E6E8A.toInt())
        }
        val chips = listOf(R.id.chipSince, R.id.chipM5, R.id.chipH1, R.id.chipAll)
        chips.forEachIndexed { i, id ->
            val chip = v.findViewById<TextView>(id)
            val on = card.summary.window == WINDOWS[i]
            chip.setBackgroundResource(if (on) R.drawable.bg_chip_on else R.drawable.bg_chip)
            chip.setTextColor(if (on) 0xFFFFFFFF.toInt() else mutedColor)
            chip.isEnabled = !working
        }
    }

    /** Topic titles (lines that are not bullets) in bold accent, a little space above
     *  each title after the first. */
    private fun formatSummary(text: String): CharSequence {
        val sb = SpannableStringBuilder()
        text.lines().forEachIndexed { i, line ->
            val title = !line.startsWith("•")
            if (i > 0) sb.append(if (title) "\n\n" else "\n")
            val start = sb.length
            sb.append(line)
            if (title) {
                sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(0xFFC9BDFF.toInt()), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return sb
    }

    private fun runSummary(card: Card) {
        card.job?.cancel()
        val s = card.summary
        val lines = entries.filterIsInstance<Utterance>().filter { it.t >= s.from && it.t <= s.t }
        if (lines.isEmpty()) {
            card.summary = s.copy(text = getString(R.string.summary_empty))
            replaceEntry(card.summary)
            drawCard(card, working = false, message = null)
            return
        }
        val sum = summarizer ?: return
        drawCard(card, working = true, message = getString(R.string.summary_working))
        card.job = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val style = Summarizer.Style.of(
                    requireContext().getSharedPreferences("voice_settings", android.content.Context.MODE_PRIVATE)
                        .getString(Summarizer.PREF_STYLE, null))
                val text = sum.summarize(lines, style) { progress -> drawCard(card, working = true, message = progress) }
                card.summary = card.summary.copy(text = text)
                replaceEntry(card.summary)
                drawCard(card, working = false, message = null)
                // The card grew from a spinner to the full text: bring all of it into view.
                scroll.post { scroll.smoothScrollTo(0, maxOf(0, card.view.bottom - scroll.height + scroll.paddingBottom)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // ErrorCode 11 = Gemini Nano's own safety check rejected its answer. It is
                // not deterministic (the same text passed on the next try on the S25), so
                // say so in plain words instead of showing the raw error.
                val msg = e.message.orEmpty()
                drawCard(card, working = false, message =
                    if ("ErrorCode 11" in msg || "policy" in msg) getString(R.string.summary_blocked)
                    else getString(R.string.summary_failed, msg.ifEmpty { e.javaClass.simpleName }))
            }
        }
    }

    /** Saves a finished summary over its earlier version (same time [Summary.t]). */
    private fun replaceEntry(s: Summary) {
        val i = entries.indexOfFirst { it is Summary && it.t == s.t }
        if (i >= 0) entries[i] = s else entries.add(s)
        persist()
    }

    /** Rewrites the file; summaries that never got text are not kept. */
    private fun persist() {
        store.rewrite(file, entries.filter { it !is Summary || it.text.isNotEmpty() })
    }

    private fun deleteCard(card: Card) {
        card.job?.cancel()
        val i = entries.indexOfFirst { it is Summary && it.t == card.summary.t }
        val removed = if (i >= 0) entries.removeAt(i) else null
        persist()
        rebuild()   // paragraphs on both sides of the card may join again
        Snackbar.make(requireView(), R.string.summary_deleted, Snackbar.LENGTH_LONG)
            .setDuration(6000)   // the default "long" (~3 s) was gone before a thumb got there
            .setAction(R.string.summary_undo) {
                if (removed != null && isAdded) {
                    entries.add(removed)
                    entries.sortBy { it.t }
                    persist()
                    rebuild()
                }
            }
            .show()
    }
}
