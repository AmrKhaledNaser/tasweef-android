package app.web.tasweef.twa

import java.io.File

/**
 * Where a download has got to, one step at a time, each with its own 0 to 100.
 *  - reading: yt-dlp gives no figure, so the bar moves with each thing it asks the site for (an estimate, shown
 *    without a number);
 *  - downloading: yt-dlp's own figure, for the picture and the sound apart when they come as two files;
 *  - joining and converting: ffmpeg's file as it grows, against the size it will have.
 */
internal class DownloadSteps(private val audio: Boolean, private val converts: Boolean, private val dir: File, private val convertedSize: (File) -> Long) {
    enum class Step { READ, FILE, PICTURE, SOUND, JOIN, CONVERT, SAVE }

    /** [percent] below zero: not known. [exact] false: an estimate, not to be written as a number. */
    data class Now(val step: Step, val percent: Float, val exact: Boolean = true)

    @Volatile private var step = Step.READ
    private var asked = 0
    private var single = false
    private var target = 0L
    private var inputs = emptySet<String>()

    /** Steps in all, and which one this is (from 1). */
    fun place(s: Step): Pair<Int, Int> {
        val all = when {
            audio -> listOf(Step.READ, Step.FILE, Step.CONVERT, Step.SAVE).filter { converts || it != Step.CONVERT }
            single -> listOf(Step.READ, Step.FILE, Step.SAVE)
            else -> listOf(Step.READ, Step.PICTURE, Step.SOUND, Step.JOIN, Step.SAVE)
        }
        return (all.indexOf(s) + 1).coerceAtLeast(1) to all.size
    }

    /** A line yt-dlp wrote: what it changes, or null. */
    @Synchronized fun line(text: String): Now? {
        val l = text.trim()
        PERCENT.find(l)?.let { return Now(if (step == Step.READ) Step.FILE else step, it.groupValues[1].toFloatOrNull() ?: 0f) }
        return when {
            l.startsWith("[download] Destination:") -> {
                step = when {
                    audio || !PIECE.containsMatchIn(l) -> { single = !audio; Step.FILE }
                    step == Step.PICTURE || step == Step.SOUND -> Step.SOUND
                    else -> Step.PICTURE
                }
                Now(step, 0f)
            }
            l.startsWith("[Merger]") -> grow(Step.JOIN) { files -> files.sumOf { it.length() } }
            l.startsWith("[ExtractAudio] Destination:") -> grow(Step.CONVERT) { files -> files.maxByOrNull { it.length() }?.let(convertedSize) ?: 0L }
            step == Step.READ && l.startsWith("[") && !l.startsWith("[download]") && !l.startsWith("[debug]") -> {
                asked++
                var left = 1f
                repeat(asked) { left *= .78f }
                Now(Step.READ, 100f * (1f - left), exact = false)
            }
            else -> null
        }
    }

    private fun grow(s: Step, size: (List<File>) -> Long): Now {
        // (ffmpeg may already have opened its own, still empty, file)
        val from = dir.listFiles().orEmpty().filter { it.isFile && it.length() > 0 && !it.name.contains(".temp.") }
        inputs = from.map { it.name }.toSet()
        target = size(from)
        step = s
        return Now(s, 0f, exact = target > 0)
    }

    /** While ffmpeg works it says nothing: called every moment to see how much it has written. */
    @Synchronized fun look(): Now? {
        if (step != Step.JOIN && step != Step.CONVERT) return null
        if (target <= 0) return Now(step, -1f)
        val made = dir.listFiles().orEmpty().filter { it.isFile && it.name !in inputs && !it.name.endsWith(".orig") }.maxOfOrNull { it.length() } ?: 0L
        return Now(step, (made * 100f / target).coerceIn(0f, 99f))
    }

    companion object {
        private val PERCENT = Regex("""^\[download]\s+([\d.]+)%""")
        /** "name.f137.mp4": one of the two files of a video */
        private val PIECE = Regex("""\.f[^./\s]+\.\w+$""")

        /** The size of an audio file of [ms] milliseconds in the chosen format. */
        fun audioSize(format: String, kbps: Int, ms: Long, source: File): Long = when {
            ms <= 0 -> 0L
            format == "wav" -> ms * (if (source.extension == "m4a") 44100L else 48000L) * 4 / 1000
            // already in that sound format: copied as it is
            (format == "opus" && source.extension == "webm") || (format == "m4a" && source.extension == "mp4") -> source.length()
            else -> ms * kbps / 8
        }
    }
}
