package org.eventt.ui.common

import org.eventt.core.model.AppLog
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/**
 * The only way to write the system clipboard. It can be unavailable (another app holds it -- often
 * Wine -- or there is no display); setContents then throws, and from a coroutine or a Compose click
 * handler that throw goes uncaught and kills the app. Logs instead; returns whether the copy landed.
 */
fun copyToClipboard(text: String): Boolean =
    runCatching {
        val sel = StringSelection(text)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(sel, sel)
    }.onFailure { AppLog.warn("Clipboard", "copy failed: ${it.message}") }.isSuccess
