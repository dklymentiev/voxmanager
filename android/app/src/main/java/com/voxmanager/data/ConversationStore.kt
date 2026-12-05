// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Dmytro Klymentiev
package com.voxmanager.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File

/** A line of a conversation file: an utterance or a summary card, ordered by [t]. */
sealed interface Entry { val t: Long }

/** One recognised utterance: when it started and when its last word was heard
 *  (epoch ms), and its text. */
data class Utterance(override val t: Long, val text: String, val e: Long) : Entry {
    /** End time; lines written before `e` existed fall back to the start. */
    val end: Long get() = if (e > 0) e else t
}

/**
 * A summary card, placed in the transcript at [t] (when it was asked for).
 * It covers utterances that started in [from]..[t]; [window] is how [from] was chosen
 * ("since", "m5", "h1", "all"). [kind] marks the line as a summary in the file.
 */
data class Summary(
    override val t: Long,
    val window: String,
    val from: Long,
    val text: String,
    val kind: String = KIND,
) : Entry {
    companion object { const val KIND = "summary" }
}

/**
 * Conversation transcripts, kept only on this phone: one JSON-lines file per
 * conversation in app-private storage. Nothing here is ever sent anywhere.
 * Files untouched for [KEEP_MS] are deleted ([purgeOld]), so a transcript lives
 * three days after its last line.
 */
class ConversationStore(context: Context) {

    companion object {
        const val KEEP_MS = 3L * 24 * 60 * 60 * 1000
    }

    private val dir = File(context.filesDir, "conversations").apply { mkdirs() }
    private val gson = Gson()

    /** The conversation in progress: the newest file, or a new one if there is none. */
    fun current(): File =
        dir.listFiles { f -> f.name.endsWith(".jsonl") }?.maxByOrNull { it.lastModified() }
            ?: newConversation()

    fun newConversation(): File = File(dir, "${System.currentTimeMillis()}.jsonl")

    fun append(file: File, entry: Entry) {
        file.appendText(gson.toJson(entry) + "\n")
    }

    /** Replaces the whole file: used when a summary card is deleted, restored or redone. */
    fun rewrite(file: File, entries: List<Entry>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(entries.sortedBy { it.t }.joinToString("") { gson.toJson(it) + "\n" })
        tmp.renameTo(file)
    }

    fun load(file: File): List<Entry> {
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { line ->
            runCatching {
                val obj = JsonParser.parseString(line).asJsonObject
                if (obj.get("kind")?.asString == Summary.KIND) gson.fromJson(obj, Summary::class.java)
                else gson.fromJson(obj, Utterance::class.java)
            }.getOrNull()
        }
    }

    fun purgeOld(now: Long = System.currentTimeMillis()) {
        dir.listFiles()?.forEach { if (now - it.lastModified() > KEEP_MS) it.delete() }
    }
}
