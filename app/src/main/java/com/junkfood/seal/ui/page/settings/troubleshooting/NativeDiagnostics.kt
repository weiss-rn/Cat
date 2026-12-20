package com.junkfood.seal.ui.page.settings.troubleshooting

import com.junkfood.seal.App
import com.yausername.ffmpeg.NativeDiagnosticReport

internal fun NativeDiagnosticReport.toDiagnosticText(): String = buildString {
    append(App.getVersionReport())
    appendLine("Native runtime ready: $ready; probes passed: $success")
    initializationError?.let { appendLine("Initialization error: $it") }
    appendLine()
    appendLine("Exact yt-dlp environment:")
    environment.forEach { (key, value) -> appendLine("$key=$value") }
    results.forEach { result ->
        appendLine()
        appendLine("${result.binary} -version")
        appendLine(
            "Exit: ${result.exitCode}; timeout: ${result.timedOut}; duration: ${result.durationMs}ms"
        )
        result.error?.let { appendLine("Error: $it") }
        appendLine("stdout:")
        appendLine(result.stdout)
        appendLine("stderr:")
        appendLine(result.stderr)
    }
    if (warnings.isNotEmpty()) {
        appendLine("Warnings:")
        warnings.forEach { appendLine(it) }
    }
    appendLine()
    appendLine("Library search-path inventory (in precedence order):")
    librarySnapshot.forEach { file ->
        appendLine(
            "${file.path}; bytes=${file.size}; readable=${file.readable}" +
                (file.linkTarget?.let { "; symlink=$it" } ?: "")
        )
    }
}
