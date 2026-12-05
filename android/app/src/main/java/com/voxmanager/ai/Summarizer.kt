// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Dmytro Klymentiev
package com.voxmanager.ai

import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.voxmanager.data.Utterance

/**
 * Conversation summaries with Gemini Nano, on the phone (ML Kit GenAI Prompt API).
 * Nothing leaves the device. Measured on a Galaxy S25 (nano-v4-fast; asking for the
 * FULL model still returns the fast one there, and thinking mode fails with an
 * inference error): ~16k token context, ~5 s per summary. Inference is allowed only
 * while the app is in the foreground, which the Conversation screen guarantees.
 *
 * What made summaries better in a side-by-side test on the phone: the rules
 * as a system instruction instead of inside the prompt, and the transcript sent with
 * its pauses marked, so separate topics come out as separate sections.
 */
class Summarizer {

    /** How the summary talks about people. Chosen in Settings while we learn which
     *  reads best in real conversations. */
    enum class Style(val key: String) {
        /** Only the content: facts, numbers, decisions. No one is named. */
        ESSENTIALS("essentials"),
        /** Third person: who proposed, who objected, what the presenter argues. */
        NARRATIVE("narrative"),
        /** Content first; a person is named only when the name was said aloud. */
        NAMES("names");

        companion object {
            fun of(key: String?) = entries.firstOrNull { it.key == key } ?: NAMES
        }
    }

    companion object {
        private const val TAG = "Summarizer"
        /** SharedPreferences "voice_settings" key holding the chosen [Style.key]. */
        const val PREF_STYLE = "summary_style"
        /** One call takes up to ~9-10k tokens of transcript (about 3.8 chars a token
         *  measured), leaving room for the instructions and the answer. */
        private const val MAX_CHARS = 36_000
        /** Pauses longer than this are marked in the transcript; a new topic or a new
         *  conversation usually starts after one. */
        private const val LONG_PAUSE_MS = 60_000L
        /** Pauses longer than this start a new line, as on screen. */
        private const val SHORT_PAUSE_MS = 1_500L

        private const val BASE = """You summarize live conversation transcripts for a person who was in the room but missed parts of what was said.
The transcript comes from automatic speech recognition: words can be misheard, punctuation and speaker names are missing, and sentences are cut at pauses. Read past recognition errors and use the most likely intended words; leave out fragments that make no sense.
Lines marked [pause ...] separate stretches of talk; treat stretches after a long pause as possibly a different topic or a different conversation.
Write in English. Be concrete: keep numbers, times, places, decisions and who will do what.
The summary must be much shorter than the transcript: only the points that matter, never one bullet per sentence, and never more bullets than the limit given with the transcript. Skip small talk, filler and fragments; if almost nothing is clear, write one line saying so.
Do not invent anything the text does not support, and do not comment on the transcript itself (no "it is not stated").
Format: bullet points starting with "- ". Only if there are clearly separate topics, put a short title line above each topic's bullets. Start directly with the first bullet or title: no introduction, no closing remarks."""

        private val STYLE_RULES = mapOf(
            Style.ESSENTIALS to """State the content itself. Do not attribute anything to anyone: never write "the speaker", "someone said", "they discussed" or names.""",
            Style.NARRATIVE to """Write in the third person about the participants, without names: "one participant suggested ...", "another objected ...", "the presenter argues ...". The transcript does not say who is speaking, so only describe who said what when the text makes it clear; otherwise state the content.""",
            Style.NAMES to """State the content itself. Name a person only when their name is spoken in the transcript and it is clear the statement is theirs (for example "Mike will drive"); otherwise write "someone" or state the content without a person. Never guess names. Never write "the speaker discussed".""",
        )

        private const val USER = "Summarize this conversation transcript in at most %d bullet points.\n\nTRANSCRIPT:\n"
        private const val MERGE_USER = "Below are summaries of consecutive parts of one conversation. Merge them into one summary of at most %d bullet points with the same format.\n\nPART SUMMARIES:\n"

        /** Transcript characters per extra bullet: about a minute and a half of talk
         *  (measured ~600 recognised chars a minute on a talk played to the phone). Keeps
         *  the summary in proportion to what was said instead of a fixed count per
         *  topic, which padded short windows. Starts at 2: with 1 + chars/800 a dense
         *  1-minute plan lost the bus-schedule point entirely in the side-by-side test. */
        private const val CHARS_PER_BULLET = 1_000
        private const val MAX_BULLETS = 8

        /** Bullet budget for a transcript of [chars] characters: 2 for a short stretch,
         *  growing with the amount of talk, never above [MAX_BULLETS]. */
        fun bulletBudget(chars: Int): Int = (2 + chars / CHARS_PER_BULLET).coerceAtMost(MAX_BULLETS)
    }

    private val model = Generation.getClient()

    /** False when this phone cannot run Gemini Nano at all (no AICore, e.g. Galaxy S21). */
    suspend fun isSupported(): Boolean =
        runCatching { model.checkStatus() != FeatureStatus.UNAVAILABLE }
            .onFailure { Log.w(TAG, "checkStatus failed: ${it.message}") }
            .getOrDefault(false)

    /**
     * Summarizes [utterances] (in order) in [style]. [onProgress] gets short status
     * text while the model is downloaded on first use or a long window is split.
     * Throws on failure.
     */
    suspend fun summarize(utterances: List<Utterance>, style: Style, onProgress: (String) -> Unit): String {
        ensureModel(onProgress)
        val system = BASE + "\n" + STYLE_RULES.getValue(style)
        val text = withPauses(utterances)
        val chunks = chunk(text)
        if (chunks.size == 1) return clean(generate(system, USER.format(bulletBudget(text.length)) + chunks[0]))
        // Too long for one call: summarize each part, then merge the parts.
        val parts = chunks.mapIndexed { i, c ->
            onProgress("Part ${i + 1} of ${chunks.size}")
            generate(system, USER.format(bulletBudget(c.length)) + c)
        }
        return clean(generate(system, MERGE_USER.format(MAX_BULLETS) + parts.joinToString("\n\n")))
    }

    fun close() = model.close()

    private suspend fun ensureModel(onProgress: (String) -> Unit) {
        val status = model.checkStatus()
        if (status == FeatureStatus.AVAILABLE) return
        if (status == FeatureStatus.UNAVAILABLE) error("Gemini Nano is not available on this phone")
        onProgress("Downloading the summary model")
        model.download().collect { s ->
            when (s) {
                is DownloadStatus.DownloadProgress ->
                    onProgress("Downloading the summary model, ${s.totalBytesDownloaded / 1_000_000} MB")
                is DownloadStatus.DownloadFailed -> throw s.e
                else -> {}
            }
        }
    }

    private suspend fun generate(system: String, prompt: String): String {
        val req = GenerateContentRequest.Builder(SystemInstruction(system), TextPart(prompt))
        req.temperature = 0.2f
        req.maxOutputTokens = 500
        return model.generateContent(req.build()).candidates.firstOrNull()?.text?.trim().orEmpty()
    }

    /** The transcript as the model reads it: a new line at a short pause, a marker
     *  line at a long one. */
    private fun withPauses(us: List<Utterance>): String {
        val sb = StringBuilder()
        var prevEnd = 0L
        for (u in us) {
            val gap = u.t - prevEnd
            if (sb.isNotEmpty()) when {
                gap > LONG_PAUSE_MS -> sb.append("\n[pause, about ${(gap + 30_000) / 60_000} min]\n")
                gap > SHORT_PAUSE_MS -> sb.append("\n")
                else -> sb.append(" ")
            }
            sb.append(u.text)
            prevEnd = u.end
        }
        return sb.toString()
    }

    private fun chunk(text: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (l in text.lines()) {
            if (sb.isNotEmpty() && sb.length + l.length + 1 > MAX_CHARS) { out.add(sb.toString()); sb.clear() }
            sb.append(l).append('\n')
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    /** Clean text for the card: topic titles as plain lines, bullets as "•", no
     *  markdown bold. */
    private fun clean(text: String): String =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n") { line ->
            val body = line.replace("**", "").trim()
            when {
                body.startsWith("- ") || body.startsWith("* ") || body.startsWith("• ") -> "• " + body.drop(2)
                else -> body.trimEnd(':')
            }
        }
}
