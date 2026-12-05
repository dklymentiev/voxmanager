// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Dmytro Klymentiev
package com.voxmanager.ai

import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

/**
 * English -> [target] translation of the Conversation transcript with ML Kit, on the
 * phone. The language model (~30 MB per language) is downloaded once, then works
 * offline; no text leaves the device. Callbacks arrive on the main thread.
 */
class LiveTranslator(val target: String) {

    companion object {
        /** SharedPreferences "voice_settings" key with the target language code. */
        const val PREF_TARGET = "translate_to"
        const val PREF_ON = "conv_translate"
        const val DEFAULT_TARGET = TranslateLanguage.RUSSIAN
    }

    private val translator: Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(target)
            .build())

    @Volatile var ready = false
        private set

    /** Downloads the language model if it is not on the phone yet. */
    fun prepare(onReady: () -> Unit, onError: (Exception) -> Unit) {
        translator.downloadModelIfNeeded()
            .addOnSuccessListener { ready = true; onReady() }
            .addOnFailureListener { onError(it) }
    }

    fun translate(text: String, onDone: (String) -> Unit) {
        translator.translate(text).addOnSuccessListener { onDone(it) }
    }

    fun close() = translator.close()
}
