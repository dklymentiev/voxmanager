// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Dmytro Klymentiev
package com.voxmanager.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * Continuous recognition for dictation and the Conversation mode (Android 13+).
 *
 * Why the app owns the mic: when the recognizer owns it, it stops after every phrase
 * and whatever is said while it restarts is lost (phrase starts vanished on a Galaxy
 * S25). Here PCM is piped into the recognizer (EXTRA_AUDIO_SOURCE), so one session
 * runs for as long as the stream does.
 *
 * Why segmented: with EXTRA_SEGMENTED_SESSION the recognizer delivers the FINAL text
 * of every phrase in [RecognitionListener.onSegmentResults]. That is the only text
 * that leaves this class as an utterance. Partials are shown, never sent: they get
 * revised after the fact ("воды" -> "в воду"), and sending them is what typed phrases
 * twice on the PC (2026-11-27). Measured on the S25 with Android System Intelligence,
 * ru-RU, 2026-11-29: one clean segment per phrase, no duplicates.
 *
 * Only Android System Intelligence is used ([SpeechManager.findOnDeviceRecognizer]).
 * Google's TTS recognizer took piped audio but delivered no finals at all (only
 * partials, one 5-minute session) and went deaf mid-session; there is no correct way
 * to build on that.
 *
 * All callbacks run on the main thread.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class ConversationRecorder(
    private val context: Context,
    private val languageCode: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onUtterance(text: String, startMillis: Long, endMillis: Long)
        fun onPartial(text: String)
        fun onRms(rmsdB: Float)
        fun onFatalError(code: Int)
    }

    companion object {
        private const val TAG = "ConversationRecorder"
        private const val RATE = 16000
        private const val CHUNK = 3200 // 100 ms of 16-bit mono
        private const val RESTART_DELAY_MS = 300L
        /** A session that errors this soon after starting heard nothing at all. */
        private const val QUICK_ERROR_MS = 2_000L
        /** That many quick errors in a row: the recognizer cannot take piped audio (or is
         *  broken); give up so the caller can use another path instead of looping. */
        private const val MAX_QUICK_ERRORS = 5

        fun isSupported() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        /**
         * Asks Android System Intelligence to download its on-device model for
         * [languageCode]. Without it the recognizer answers ERROR 13. The download does
         * happen, just not at once (ru-RU arrived on the S25 within two days).
         * Returns the recognizer instance, to be destroyed later by the caller.
         */
        fun requestLanguage(context: Context, languageCode: String): SpeechRecognizer? {
            val comp = SpeechManager.findOnDeviceRecognizer(context) ?: return null
            return try {
                SpeechRecognizer.createSpeechRecognizer(context, comp).also {
                    it.triggerModelDownload(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    })
                    Log.i(TAG, "requested on-device model for $languageCode")
                }
            } catch (e: Exception) {
                Log.w(TAG, "triggerModelDownload failed: ${e.message}")
                null
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var running = false

    @Volatile private var sink: OutputStream? = null
    private var readEnd: ParcelFileDescriptor? = null
    private var audio: AudioRecord? = null
    private var feeder: Thread? = null

    /** Phrase in progress: latest partial and when the phrase began (wall clock). */
    private var partial = ""
    private var phraseStartedAt = 0L
    private var sessionStartedAt = 0L   // monotonic, for the quick-error test
    private var quickErrors = 0

    fun isRunning() = running

    fun start() {
        if (running) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            listener.onFatalError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }
        val comp = SpeechManager.findOnDeviceRecognizer(context)
        if (comp == null) {
            listener.onFatalError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
            return
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(context, comp)
            .apply { setRecognitionListener(recognitionListener) }

        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        @Suppress("MissingPermission") // checked above
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 4))
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            recognizer?.destroy(); recognizer = null
            listener.onFatalError(SpeechRecognizer.ERROR_AUDIO)
            return
        }
        audio = rec
        running = true
        rec.startRecording()
        feeder = thread(name = "recorder-mic") { pump(rec) }
        startSession()
    }

    /** Stops listening. The phrase in progress has no final yet; its partial is kept
     *  rather than thrown away, because the user stopped on purpose mid-phrase. */
    fun stop() {
        if (!running) return
        running = false
        main.removeCallbacksAndMessages(null)
        keepPartial()
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        runCatching { audio?.stop() }
        feeder?.join(500)
        runCatching { audio?.release() }
        audio = null
        closePipe()
    }

    /** Mic -> whichever pipe is current. Runs until [running] is cleared. */
    private fun pump(rec: AudioRecord) {
        val buf = ByteArray(CHUNK)
        while (running) {
            val n = rec.read(buf, 0, buf.size)
            if (n <= 0) continue
            // A pipe closed between sessions throws; that chunk is the only loss.
            try { sink?.write(buf, 0, n) } catch (_: IOException) {}
        }
    }

    private fun startSession() {
        if (!running) return
        closePipe()
        sessionStartedAt = SystemClock.elapsedRealtime()
        val pipe = ParcelFileDescriptor.createPipe()
        readEnd = pipe[0]
        sink = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
            // The session lasts as long as the audio source; each phrase arrives as a segment.
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed: ${e.message}")
            restartLater()
        }
    }

    private fun closePipe() {
        val s = sink
        sink = null
        runCatching { s?.close() }
        runCatching { readEnd?.close() }
        readEnd = null
    }

    /** The session ended (by the recognizer or an error): open the next one. */
    private fun restartLater() {
        if (!running) return
        main.postDelayed({ startSession() }, RESTART_DELAY_MS)
    }

    /** A final text for the phrase in progress. */
    private fun finish(text: String) {
        val t = text.trim()
        val start = if (partial.isNotEmpty()) phraseStartedAt else System.currentTimeMillis()
        partial = ""
        listener.onPartial("")
        if (t.isEmpty()) return
        Log.d(TAG, "phrase \"$t\"")
        listener.onUtterance(t, start, System.currentTimeMillis())
    }

    /** No final will come for the phrase in progress (stop, error): keep its partial. */
    private fun keepPartial() {
        if (partial.isNotEmpty()) finish(partial)
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) = listener.onRms(rmsdB)
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val text = firstResult(partialResults)
            if (text.isEmpty()) return
            if (partial.isEmpty()) phraseStartedAt = System.currentTimeMillis()
            partial = text
            quickErrors = 0
            listener.onPartial(text)
        }

        override fun onSegmentResults(segmentResults: Bundle) = finish(firstResult(segmentResults))

        override fun onEndOfSegmentedSession() {
            keepPartial()
            restartLater()
        }

        // Not expected in a segmented session; if a recognizer ends it this way anyway,
        // the result is still the final text of the last phrase.
        override fun onResults(results: Bundle?) {
            finish(firstResult(results))
            restartLater()
        }

        override fun onError(error: Int) {
            Log.w(TAG, "recognizer error $error")
            keepPartial()
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                    stop()
                    listener.onFatalError(error)
                }
                else -> {
                    quickErrors = if (SystemClock.elapsedRealtime() - sessionStartedAt < QUICK_ERROR_MS) quickErrors + 1 else 0
                    if (quickErrors >= MAX_QUICK_ERRORS) {
                        stop()
                        listener.onFatalError(error)
                    } else restartLater() // silence, busy, a dropped session: just go on
                }
            }
        }
    }

    private fun firstResult(b: Bundle?): String =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
}
