package dev.tear.host.record

import dev.tear.host.HostCtx
import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonParser
import dev.tear.host.json.JsonValue
import dev.tear.host.json.JsonWriter
import dev.tear.host.json.asArray
import dev.tear.host.json.asObject
import dev.tear.host.json.asString
import dev.tear.host.json.jsonInt
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The `frame-series` a host records into its recording directory (`tear test --record`), the
 * shape `tear view` reads.
 *
 * The host's recording directory ([HostCtx.recordDir], `<record dir>/<host>`) holds one series
 * per node:
 *
 * - [DEFAULT_NODE], the lane a single-host recording gives its one host, keeps `frames/0000.png`,
 *   `frames/0001.png`, ... and `frames.jsonl`, one line per image (`{"seq","tNs","file","w","h"}`)
 *   stamped with the trial clock's time when the frame was taken;
 * - any other node gets its own `frames-<node>/0000.png`, ... and `frames-<node>.jsonl`, with
 *   `<node>` encoded as a file name (`fileSlug`): letters, digits and `-` kept, every
 *   other character written `_` then its UTF-8 bytes in lowercase hex, so `app` stays
 *   `app`, `app.one` becomes `app_2eone` and `app_one` becomes `app_5fone`. The encoding
 *   is injective, so two nodes never share a series.
 *
 * Either way `artifacts.json` declares the series
 * (`{"node","kind":"frame-series","mime","path","meta":{"width","height","frames"}}`), and a
 * writer replaces only its own node's entry, so two hooks sharing a recording directory keep both
 * series. tear finds frames only through that declaration: a directory of images alone shows
 * nothing.
 *
 * Every call does nothing when [HostCtx.recordDir] is null (tear isn't recording), so a host can
 * capture unconditionally on every step. Capturing is safe from any thread: the index and the
 * declaration are written under one lock.
 *
 * The directory is a path on tear's machine. A host that runs on another filesystem (a phone
 * dialing in over `--listen`, where only the protocol socket is forwarded) can't create it, so
 * it records nothing: [unavailable] says why, rather than the loss passing silently.
 */
public class FrameSeriesWriter(
    private val ctx: HostCtx,
    private val node: String = DEFAULT_NODE,
) {
    private val slug: String = fileSlug(node)

    /** This node's images directory, inside the host's recording directory. */
    private val imagesDirName: String = if (node == DEFAULT_NODE) FRAMES_DIR else NODE_PREFIX + slug

    /** This node's index, inside the host's recording directory. */
    private val indexFileName: String =
        if (node == DEFAULT_NODE) INDEX_FILE else NODE_PREFIX + slug + ".jsonl"

    /** The host's recording directory, or null when tear is not recording. */
    public val dir: File? = ctx.recordDir?.takeIf { it.isNotBlank() }?.let(::File)

    /** Whether a capture would write anything. */
    public val enabled: Boolean
        get() = dir != null

    /**
     * Why a requested recording wrote nothing, when this process couldn't create its record
     * directory ([dir]): the path is on tear's machine, which a host on another filesystem can't
     * reach. Null when recording is off, or when the last capture found or made its directory.
     */
    public var unavailable: String? = null
        private set

    /** The largest frame written so far, in pixels, and how many frames the series holds. */
    private var width: Int = 0
    private var height: Int = 0
    private var frames: Int = 0

    /**
     * Records the image for [step] by calling [write] with its file (the node's images
     * directory: `frames/NNNN.png` for [DEFAULT_NODE], `frames-<node>/NNNN.png` otherwise), then
     * appends its index line at the trial clock's now and declares the series. Returns the file
     * written, or null when recording is off, the record directory couldn't be created (see
     * [unavailable]), or [write] reported that it wrote nothing.
     */
    public fun capture(
        step: Int,
        frameWidth: Int,
        frameHeight: Int,
        write: (File) -> Boolean,
    ): File? {
        require(step >= 0) { "a step number cannot be negative: " + step }
        require(frameWidth >= 1 && frameHeight >= 1) {
            "a frame is at least one pixel, got " + frameWidth + "x" + frameHeight
        }
        val root = dir ?: return null
        val lock = lockFor(root)
        val images = File(root, imagesDirName)
        if (!images.isDirectory && !images.mkdirs() && !images.isDirectory) {
            synchronized(lock) {
                unavailable = "can't create the record directory " + images.path
            }
            return null
        }
        val name = String.format(Locale.ROOT, "%04d", step) + ".png"
        val file = File(images, name)
        if (!write(file)) {
            file.delete()
            return null
        }
        synchronized(lock) {
            unavailable = null
            width = maxOf(width, frameWidth)
            height = maxOf(height, frameHeight)
            frames += 1
            appendIndex(root, step, name, frameWidth, frameHeight)
            declare(root)
        }
        return file
    }

    /** Appends the line that ties [name] to [step] and the clock's current time. */
    private fun appendIndex(root: File, step: Int, name: String, frameWidth: Int, frameHeight: Int) {
        val line = JsonWriter.write(
            jsonObj(
                "seq" to jsonInt(step),
                "tNs" to jsonStr(ctx.clock.nowNs.toString()),
                "file" to jsonStr(imagesDirName + "/" + name),
                "w" to jsonInt(frameWidth),
                "h" to jsonInt(frameHeight),
            ),
        ) + "\n"
        FileOutputStream(File(root, indexFileName), true).use { out ->
            out.write(line.toByteArray(Charsets.UTF_8))
        }
    }

    /** Adds the series' entry to `artifacts.json`, keeping every other entry. */
    private fun declare(root: File) {
        val file = File(root, ARTIFACTS_FILE)
        val entries = readEntries(file)
        entries.removeAll { entry -> entry.asObject?.get("path")?.asString == indexFileName }
        entries.add(
            jsonObj(
                "node" to jsonStr(node),
                "kind" to jsonStr(FRAME_SERIES),
                "mime" to jsonStr(FRAME_SERIES_MIME),
                "path" to jsonStr(indexFileName),
                "meta" to jsonObj(
                    "width" to jsonInt(width),
                    "height" to jsonInt(height),
                    "frames" to jsonInt(frames),
                ),
            ),
        )
        writeAtomically(file, JsonWriter.write(JsonArray(entries)) + "\n")
    }

    /** An `artifacts.json` from an earlier series, or an empty list when it's missing or broken. */
    private fun readEntries(file: File): MutableList<JsonValue> {
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return mutableListOf()
        }
        val parsed = try {
            JsonParser.parse(text)
        } catch (_: IllegalArgumentException) {
            return mutableListOf()
        }
        return parsed.asArray?.items?.toMutableList() ?: mutableListOf()
    }

    /** Writes [text] to [file] through a sibling, so a reader never sees half a declaration. */
    private fun writeAtomically(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out -> out.write(text.toByteArray(Charsets.UTF_8)) }
        if (tmp.renameTo(file)) return
        file.delete()
        if (tmp.renameTo(file)) return
        tmp.delete()
        throw IOException("could not write " + file)
    }

    public companion object {
        /** The lane a single-host recording gives its one host (`crates/tear-cli` SINGLE_HOST). */
        public const val DEFAULT_NODE: String = "host"

        /** The directory of a series' images, inside the host's recording directory. */
        public const val FRAMES_DIR: String = "frames"

        /** The series' index, a line per image, inside the host's recording directory. */
        public const val INDEX_FILE: String = "frames.jsonl"

        /**
         * The prefix of another node's images directory (`frames-<node>`) and index
         * (`frames-<node>.jsonl`) in the host's recording directory.
         */
        public const val NODE_PREFIX: String = "frames-"

        /** The declarations `tear view` finds a host's artifacts through. */
        public const val ARTIFACTS_FILE: String = "artifacts.json"

        /** The artifact kind of a series of frames. */
        public const val FRAME_SERIES: String = "frame-series"

        /** The MIME of a `frame-series` index; the format every host records. */
        public const val FRAME_SERIES_MIME: String = "application/vnd.tear.frame-series+jsonl"

        /** One lock per recording directory, so writers sharing one merge `artifacts.json` safely. */
        private val LOCKS = ConcurrentHashMap<String, Any>()

        /** The lock that serializes the index and declaration of the recording at [root]. */
        private fun lockFor(root: File): Any = LOCKS.computeIfAbsent(root.absolutePath) { Any() }

        /**
         * [node] as a file name, for the `frames-<slug>/` directory and `frames-<slug>.jsonl`
         * index: letters, digits and `-` are kept, and every other character (the underscore
         * included) is written as `_` and its UTF-8 bytes in lowercase hex, so `app` stays
         * `app`, `app.one` becomes `app_2eone` and `app_one` becomes `app_5fone`.
         * Distinct nodes get distinct names, so their series can't overwrite each other; an empty
         * node, which no name encodes to, becomes `_`.
         */
        private fun fileSlug(node: String): String {
            val out = StringBuilder()
            for (byte in node.toByteArray(Charsets.UTF_8)) {
                val value = byte.toInt() and 0xFF
                val c = value.toChar()
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-') {
                    out.append(c)
                } else {
                    out.append('_').append(HEX[value shr 4]).append(HEX[value and 0x0F])
                }
            }
            return if (out.isEmpty()) "_" else out.toString()
        }

        /** The lowercase hex digits [fileSlug] writes a byte's two halves as. */
        private const val HEX: String = "0123456789abcdef"
    }
}
