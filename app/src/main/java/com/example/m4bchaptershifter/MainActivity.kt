package com.example.m4bchaptershifter

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

class MainActivity : AppCompatActivity() {
    private data class Chapter(val startMs: Long, val endMs: Long, val title: String)

    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private var selectedUri: Uri? = null
    private var inputFile: File? = null
    private var chapters: List<Chapter> = emptyList()
    private var durationMs = 0L
    private var outputFile: File? = null

    private lateinit var fileLabel: TextView
    private lateinit var chapterView: TextView
    private lateinit var statusView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var logView: TextView
    private lateinit var readButton: Button
    private lateinit var renumberButton: Button
    private lateinit var cutButton: Button
    private lateinit var exportButton: Button

    private val pickInput = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedUri = uri
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            chapters = emptyList()
            inputFile = null
            outputFile = null
            fileLabel.text = "Selected: ${displayName(uri)}"
            chapterView.text = "Tap Read Chapters to inspect the M4B file."
            setActions(false)
            exportButton.isEnabled = false
            log("Selected input: ${displayName(uri)}")
        }
    }

    private val createOutput = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/mp4")) { uri ->
        if (uri != null) {
            val file = outputFile
            if (file == null || !file.exists()) {
                setStatus("No completed output file was found.")
                return@registerForActivityResult
            }
            lockUi(true)
            executor.execute {
                try {
                    contentResolver.openOutputStream(uri, "w")!!.use { out ->
                        file.inputStream().use { input -> input.copyTo(out, 1024 * 1024) }
                    }
                    runOnUiThread { setStatus("Export complete. Original file was not changed."); log("Exported ${file.length()} bytes.") }
                } catch (e: Exception) {
                    runOnUiThread { setStatus("Export failed: ${e.message}"); log("EXPORT ERROR: ${e.stackTraceToString()}") }
                } finally {
                    runOnUiThread { lockUi(false) }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        log("App ready. Processing stays on this device.")
    }

    private fun buildUi() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
            setBackgroundColor(0xFFF5F7FA.toInt())
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(TextView(this).apply {
            text = "M4B Chapter Shifter"
            textSize = 25f
            setTextColor(0xFF17243A.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "Preview and renumber audiobook chapters, or remove the first chapter. The source file is never overwritten."
            textSize = 14f
            setTextColor(0xFF536174.toInt())
            setPadding(0, dp(6), 0, dp(14))
        })

        root.addView(button("Choose M4B file") { pickInput.launch(arrayOf("audio/*", "application/octet-stream")) })
        fileLabel = bodyText("No file selected")
        root.addView(fileLabel)
        readButton = button("Read Chapters") { inspectFile() }
        root.addView(readButton)

        root.addView(sectionTitle("Chapter preview"))
        chapterView = bodyText("No chapter data loaded.").apply {
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        root.addView(chapterView)

        root.addView(sectionTitle("Choose an operation"))
        renumberButton = button("Renumber only: Chapter 1 → Chapter 0") { process(false) }
        root.addView(renumberButton)
        cutButton = button("Remove first chapter audio + renumber") { process(true) }
        root.addView(cutButton)
        root.addView(TextView(this).apply {
            text = "Renumber only changes chapter titles and leaves audio unchanged. Remove first chapter trims through the first chapter's end and shifts the remaining timestamps. Stream-copy trimming is packet-boundary accurate; it does not re-encode audio."
            textSize = 12f
            setTextColor(0xFF687588.toInt())
            setPadding(0, dp(6), 0, dp(10))
        })

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
            max = 100
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(8)))
        statusView = bodyText("Ready")
        root.addView(statusView)
        exportButton = button("Export finished M4B") { exportFile() }
        root.addView(exportButton)
        exportButton.isEnabled = false

        root.addView(sectionTitle("Diagnostics"))
        val logButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        logButtons.addView(button("Copy log") { copyLog() }, LinearLayout.LayoutParams(0, dp(46), 1f))
        logButtons.addView(button("Clear log") { logView.text = "" }, LinearLayout.LayoutParams(0, dp(46), 1f))
        root.addView(logButtons)
        logView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(0xFF263344.toInt())
            setBackgroundColor(0xFFE8EDF3.toInt())
            setPadding(dp(10), dp(10), dp(10), dp(10))
            movementMethod = ScrollingMovementMethod()
            minHeight = dp(130)
        }
        root.addView(logView)
        setActions(false)
    }

    private fun inspectFile() {
        val uri = selectedUri ?: run { setStatus("Choose an M4B file first."); return }
        if (!busy.compareAndSet(false, true)) return
        lockUi(true)
        setStatus("Copying selected file into app storage…")
        executor.execute {
            try {
                val local = File(cacheDir, "source_${System.currentTimeMillis()}.m4b")
                contentResolver.openInputStream(uri)!!.use { source ->
                    FileOutputStream(local).use { target -> source.copyTo(target, 1024 * 1024) }
                }
                log("Working copy ready: ${local.length()} bytes.")
                val command = "-v error -show_chapters -show_format -of json ${quote(local.absolutePath)}"
                val session = FFprobeKit.execute(command)
                if (!ReturnCode.isSuccess(session.returnCode)) {
                    throw IllegalStateException("FFprobe failed (${session.returnCode}): ${session.output}")
                }
                val json = JSONObject(session.output ?: "{}")
                val array = json.optJSONArray("chapters") ?: JSONArray()
                val found = mutableListOf<Chapter>()
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val start = ((item.optString("start_time").toDoubleOrNull() ?: 0.0) * 1000).toLong()
                    val end = ((item.optString("end_time").toDoubleOrNull() ?: 0.0) * 1000).toLong()
                    val title = item.optJSONObject("tags")?.optString("title")
                        ?.takeIf { !it.isNullOrBlank() && it != "null" } ?: "Chapter ${i + 1}"
                    found.add(Chapter(start, end, title))
                }
                val duration = ((json.optJSONObject("format")?.optString("duration")?.toDoubleOrNull()
                    ?: found.maxOfOrNull { it.endMs / 1000.0 } ?: 0.0) * 1000).toLong()
                runOnUiThread {
                    inputFile = local
                    chapters = found
                    durationMs = duration
                    chapterView.text = if (found.isEmpty()) {
                        "No chapters were detected."
                    } else found.mapIndexed { i, c ->
                        "${i + 1}. ${c.title}\n   ${time(c.startMs)} – ${time(c.endMs)}"
                    }.joinToString("\n\n")
                    setStatus(if (found.isEmpty()) "No chapters found." else "Read ${found.size} chapters. Duration: ${time(duration)}")
                    setActions(found.isNotEmpty())
                    log("FFprobe found ${found.size} chapters; duration ${duration} ms.")
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("Could not read chapters: ${e.message}"); log("INSPECT ERROR: ${e.stackTraceToString()}") }
            } finally {
                busy.set(false)
                runOnUiThread { lockUi(false) }
            }
        }
    }

    private fun process(removeFirst: Boolean) {
        val source = inputFile ?: run { setStatus("Read chapters first."); return }
        if (chapters.isEmpty()) return
        if (removeFirst && chapters.size < 2) {
            setStatus("There must be at least two chapters to remove the first one.")
            return
        }
        if (!busy.compareAndSet(false, true)) return
        lockUi(true)
        exportButton.isEnabled = false
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        setStatus(if (removeFirst) "Removing first chapter and remuxing…" else "Renumbering chapter metadata…")
        executor.execute {
            try {
                val offset = if (removeFirst) chapters.first().endMs else 0L
                val remaining = if (removeFirst) chapters.drop(1) else chapters
                // The trimmed audio is already playing on the original media timeline.
                // Keep its packet timestamps as produced by the current stream-copy path and
                // move the remaining chapter boundaries forward by the removed chapter duration.
                // The first remaining chapter is anchored at 0; subsequent boundaries retain
                // their original absolute positions so they line up with the audio.
                val shifted = remaining.mapIndexed { index, chapter ->
                    val start = if (removeFirst && index == 0) 0L else chapter.startMs
                    val end = max(start + 1, chapter.endMs)
                    Chapter(start, end, renumberTitle(chapter.title, if (removeFirst) index + 1 else index))
                }
                val metadata = File(cacheDir, "chapters_${System.currentTimeMillis()}.ffmeta")
                metadata.writeText(buildMetadata(shifted), Charsets.UTF_8)
                val output = File(cacheDir, "M4B_Chapter_Shifter_${System.currentTimeMillis()}.m4b")
                // Keep the original AAC packets. Output-side -ss discards packets before the
                // requested cut point, then avoid_negative_ts rebases the first output packet.
                // Unlike input-side -ss with stream copy, this avoids retaining seek-preroll packets
                // with their original non-zero timeline.
                val seek = if (removeFirst) "-ss ${offset / 1000.0} " else ""
                val command = "-y -i ${quote(source.absolutePath)} -f ffmetadata -i ${quote(metadata.absolutePath)} " +
                    seek + "-map 0:a? -map 0:v? -map_metadata 0 -map_chapters 1 " +
                    "-c:a copy -c:v copy -avoid_negative_ts make_zero ${quote(output.absolutePath)}"
                log("FFmpeg command: $command")
                FFmpegKitConfig.enableLogCallback { entry ->
                    val message = entry.message?.trim().orEmpty()
                    if (message.isNotEmpty()) log(message)
                }
                FFmpegKitConfig.enableStatisticsCallback { stats ->
                    val total = if (removeFirst) max(1L, durationMs - offset) else max(1L, durationMs)
                    val percent = ((stats.time.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 99)
                    runOnUiThread {
                        progress.isIndeterminate = false
                        progress.progress = percent
                        statusView.text = "Processing… $percent%"
                    }
                }
                val session = FFmpegKit.execute(command)
                FFmpegKitConfig.enableStatisticsCallback(null)
                FFmpegKitConfig.enableLogCallback(null)
                if (!ReturnCode.isSuccess(session.returnCode) || !output.exists() || output.length() == 0L) {
                    throw IllegalStateException("FFmpeg failed (${session.returnCode}). ${session.failStackTrace ?: session.output.orEmpty()}")
                }
                runOnUiThread {
                    outputFile = output
                    progress.progress = 100
                    progress.isIndeterminate = false
                    exportButton.isEnabled = true
                    setStatus("Finished. Output size: ${human(output.length())}. Export when ready.")
                    log("SUCCESS: created ${output.name} (${output.length()} bytes).")
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus("Processing failed: ${e.message}"); log("PROCESS ERROR: ${e.stackTraceToString()}") }
            } finally {
                busy.set(false)
                runOnUiThread { lockUi(false) }
            }
        }
    }

    private fun exportFile() {
        val file = outputFile ?: return
        createOutput.launch("${file.nameWithoutExtension}_edited.m4b")
    }

    private fun buildMetadata(list: List<Chapter>) = buildString {
        appendLine(";FFMETADATA1")
        list.forEach { c ->
            appendLine("[CHAPTER]")
            appendLine("TIMEBASE=1/1000")
            appendLine("START=${c.startMs}")
            appendLine("END=${c.endMs}")
            appendLine("title=${escapeMetadata(c.title)}")
        }
    }

    private fun renumberTitle(old: String, number: Int): String {
        val match = Regex("^(\\s*(?:chapter\\s*)?)\\d+(.*)$", RegexOption.IGNORE_CASE).matchEntire(old)
        return if (match != null) "${match.groupValues[1]}$number${match.groupValues[2]}" else "Chapter $number"
    }

    private fun escapeMetadata(value: String) = value.replace("\\", "\\\\")
        .replace("=", "\\=").replace(";", "\\;").replace("#", "\\#")
        .replace("\n", "\\n").replace("\r", "")

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    private fun time(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600, (seconds % 3600) / 60, seconds % 60)
    }
    private fun human(bytes: Long) = String.format(Locale.US, "%.1f MiB", bytes / 1048576.0)
    private fun displayName(uri: Uri) = uri.lastPathSegment?.substringAfterLast('/') ?: "Selected M4B"

    private fun copyLog() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("M4B Chapter Shifter log", logView.text))
        setStatus("Diagnostic log copied.")
    }

    private fun log(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        runOnUiThread {
            logView.append("[$stamp] $message\n")
            val layout = logView.layout
            if (layout != null) logView.scrollTo(0, layout.getLineTop(logView.lineCount) - logView.height)
        }
    }

    private fun setStatus(message: String) {
        statusView.text = message
        log(message)
    }

    private fun setActions(enabled: Boolean) {
        renumberButton.isEnabled = enabled
        cutButton.isEnabled = enabled && chapters.size > 1
    }

    private fun lockUi(locked: Boolean) {
        readButton.isEnabled = !locked
        renumberButton.isEnabled = !locked && chapters.isNotEmpty()
        cutButton.isEnabled = !locked && chapters.size > 1
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun bodyText(value: String) = TextView(this).apply {
        text = value
        textSize = 14f
        setTextColor(0xFF273548.toInt())
        setPadding(0, dp(8), 0, dp(10))
    }
    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 17f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(0xFF17243A.toInt())
        setPadding(0, dp(18), 0, dp(8))
    }
    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setOnClickListener { action() }
        setTextColor(0xFFFFFFFF.toInt())
        backgroundTintList = ContextCompat.getColorStateList(this@MainActivity, android.R.color.holo_blue_dark)
        layoutParams = LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) }
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }
}
