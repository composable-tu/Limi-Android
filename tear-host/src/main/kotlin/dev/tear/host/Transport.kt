package dev.tear.host

import dev.tear.host.wire.Hello
import dev.tear.host.wire.MAX_FRAME_BYTES
import dev.tear.host.wire.encodeHello
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress

/**
 * Where a host connects: a TCP address (host and port) or a Unix domain socket's path.
 *
 * A target is written `tcp://127.0.0.1:9000`, `127.0.0.1:9000`, `[::1]:9000`,
 * `localhost:9000`, or as a path (`/tmp/host.sock`), which is a Unix socket.
 */
public sealed class HostTarget {
    /** A TCP address. */
    public data class Tcp(public val host: String, public val port: Int) : HostTarget() {
        override fun toString(): String = host + ":" + port
    }

    /** A Unix domain socket at [path]. */
    public data class Unix(public val path: String) : HostTarget() {
        override fun toString(): String = path
    }
}

/**
 * Parses a connection target, accepting a `tcp://` prefix, a bracketed IPv6 address and
 * `localhost`. Anything that isn't `host:port` is a Unix socket path.
 */
public fun parseTarget(raw: String): HostTarget {
    val text = raw.trim()
    require(text.isNotEmpty()) { "a target must not be empty" }
    if (text.startsWith("unix://")) return HostTarget.Unix(text.substring("unix://".length))
    var body = text
    var tcp = false
    if (body.startsWith("tcp://", ignoreCase = true)) {
        tcp = true
        body = body.substring("tcp://".length)
    }
    val address = parseHostPort(body)
    if (address != null) return address
    if (tcp) throw IllegalArgumentException("not a TCP address: " + raw)
    return HostTarget.Unix(body)
}

private fun parseHostPort(text: String): HostTarget.Tcp? {
    if (text.startsWith("[")) {
        val close = text.indexOf(']')
        if (close < 0 || close + 1 >= text.length || text[close + 1] != ':') return null
        val host = text.substring(1, close)
        val port = text.substring(close + 2).toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 0..65535) return null
        return HostTarget.Tcp(host, port)
    }
    val colon = text.lastIndexOf(':')
    if (colon <= 0 || colon == text.length - 1) return null
    val host = text.substring(0, colon)
    if (host.isEmpty() || host.contains('/') || host.contains(':')) return null
    val portText = text.substring(colon + 1)
    if (!portText.all { it in '0'..'9' }) return null
    val port = portText.toIntOrNull() ?: return null
    if (port !in 0..65535) return null
    val resolved = if (host.equals("localhost", ignoreCase = true)) "127.0.0.1" else host
    return HostTarget.Tcp(resolved, port)
}

/** Parses `TEAR_CHANNEL_FDS` ("3,4") into the read and write descriptor numbers. */
public fun parseChannelFds(raw: String?): Pair<Int, Int>? {
    val parts = raw?.split(',') ?: return null
    if (parts.size != 2) return null
    val read = parts[0].trim().toIntOrNull() ?: return null
    val write = parts[1].trim().toIntOrNull() ?: return null
    if (read < 0 || write < 0) return null
    return read to write
}

/** A frame longer than the protocol's limit arrived; the connection can't be trusted after it. */
public class FrameTooLargeException(public val limit: Int) :
    IOException("a frame is longer than " + limit + " bytes")

/**
 * Reads one line at a time from an [InputStream], buffering 64 KiB reads and refusing a line
 * longer than the frame limit before it can grow the buffer without bound.
 *
 * A line's newline is not part of it, a trailing carriage return is dropped, and empty lines are
 * skipped. At end of input a final line without a newline is still returned.
 */
public class BoundedLineReader(
    private val input: InputStream,
    public val maxFrameBytes: Int = MAX_FRAME_BYTES,
) {
    private val chunk = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0
    private var eof = false
    private var line = ByteArray(1024)
    private var length = 0
    private val maxLineBytes: Int = maxFrameBytes + 2

    /** The next line, or null at end of input. */
    public fun readLine(): String? {
        while (true) {
            if (start == end) {
                if (eof) {
                    if (length == 0) return null
                    val last = finish()
                    if (last.isEmpty()) return null
                    return last
                }
                fill()
                continue
            }
            var newline = -1
            var i = start
            while (i < end) {
                if (chunk[i] == NEWLINE) {
                    newline = i
                    break
                }
                i++
            }
            if (newline >= 0) {
                append(chunk, start, newline - start)
                start = newline + 1
                val text = finish()
                if (text.isEmpty()) continue
                return text
            }
            append(chunk, start, end - start)
            start = end
        }
    }

    private fun fill() {
        val n = input.read(chunk, 0, chunk.size)
        if (n <= 0) {
            eof = true
            start = 0
            end = 0
            return
        }
        start = 0
        end = n
    }

    private fun append(source: ByteArray, offset: Int, count: Int) {
        if (count <= 0) return
        if (length + count > maxLineBytes) {
            discardLine()
            length = 0
            throw FrameTooLargeException(maxFrameBytes)
        }
        if (length + count > line.size) {
            var size = line.size
            while (size < length + count) size *= 2
            line = line.copyOf(size)
        }
        System.arraycopy(source, offset, line, length, count)
        length += count
    }

    /** Drops the rest of an over-long line so the next read starts at a frame boundary. */
    private fun discardLine() {
        while (true) {
            var i = start
            while (i < end) {
                if (chunk[i] == NEWLINE) {
                    start = i + 1
                    return
                }
                i++
            }
            start = end
            if (eof) return
            try {
                fill()
            } catch (_: IOException) {
                eof = true
                return
            }
            if (eof && start == end) return
        }
    }

    private fun finish(): String {
        var text = String(line, 0, length, Charsets.UTF_8)
        length = 0
        if (text.endsWith("\r")) text = text.substring(0, text.length - 1)
        return text
    }

    private companion object {
        private const val NEWLINE: Byte = '\n'.code.toByte()
    }
}

/** A connection that reads and writes protocol frames: one line per frame. */
public interface Duplex : Closeable {
    /** The next frame, or null at end of input. */
    public fun readLine(): String?

    /** Writes one whole frame, retrying partial writes. */
    public fun write(frame: String)

    /** Pushes everything written so far to the other end. */
    public fun flush()

    /** Half-closes the connection when the transport supports it. */
    public fun shutdownOutput() {}

    /** What this connection is, for messages. */
    public val description: String
}

/** A [Duplex] over one input and one output stream, buffered in both directions. */
public class StreamDuplex(
    input: InputStream,
    output: OutputStream,
    public override val description: String = "",
    private val closeStreams: Boolean = true,
    private val onClose: (() -> Unit)? = null,
) : Duplex {
    private val reader = BoundedLineReader(input)
    private val out = BufferedOutputStream(output, 64 * 1024)
    private val input0 = input
    private val output0 = output

    public override fun readLine(): String? = reader.readLine()

    public override fun write(frame: String) {
        out.write(frame.toByteArray(Charsets.UTF_8))
    }

    public override fun flush() {
        out.flush()
    }

    public override fun shutdownOutput() {
        try {
            out.flush()
        } catch (_: IOException) {
            // The other end is gone; close() reports it no better.
        }
    }

    public override fun close() {
        try {
            out.flush()
        } catch (_: IOException) {
            // A broken pipe on close is the other end's exit, not an error to report.
        }
        if (closeStreams) {
            runCatching { input0.close() }
            runCatching { output0.close() }
        }
        onClose?.let { runCatching { it() } }
    }
}

/** A transport that opens one kind of connection. */
public interface HostTransport : Closeable {
    /** What this transport connects to, for messages. */
    public val description: String

    /** Connects and returns the open connection. */
    public fun open(): Duplex

    public override fun close() {}
}

/**
 * `TEAR_CHANNEL_FDS` ("3,4"): requests arrive on the first descriptor and frames leave on the
 * second. stdout, stderr and stdin stay the app's, so nothing the app prints reaches the channel.
 *
 * Reopening `/dev/fd/N` (or `/proc/self/fd/N` on a Linux without it) duplicates the descriptor
 * with close-on-exec set. The descriptors inherited from tear keep their own flags, which the
 * JVM can't change, and the JVM can't remove `TEAR_CHANNEL_FDS` from its environment either.
 * A child started through `ProcessBuilder` doesn't inherit the channel, though: the JDK's Unix
 * launcher (childproc.c) closes the descriptors the child wasn't given, or marks them
 * close-on-exec, before exec. It does inherit the variable, stale, because it gets this
 * process's environment, so a host that starts children should clear `TEAR_CHANNEL_FDS` (and
 * `TEAR_CHANNEL_ADDR`, `TEAR_SOCKET`) from the builder's environment (see the host-protocol
 * page's Channels section).
 */
public class FdTransport(private val readFd: Int, private val writeFd: Int) : HostTransport {
    public override val description: String = "fds " + readFd + "," + writeFd

    public override fun open(): Duplex {
        val readPath = fdPath(readFd) ?: throw IOException("this system has no /dev/fd or /proc/self/fd")
        val writePath = fdPath(writeFd) ?: throw IOException("this system has no /dev/fd or /proc/self/fd")
        val input = FileInputStream(readPath)
        val output = try {
            FileOutputStream(writePath)
        } catch (e: IOException) {
            runCatching { input.close() }
            throw e
        }
        return StreamDuplex(input, output, description)
    }

    private fun fdPath(fd: Int): String? = when {
        File("/dev/fd/" + fd).exists() -> "/dev/fd/" + fd
        File("/proc/self/fd/" + fd).exists() -> "/proc/self/fd/" + fd
        else -> null
    }
}

/**
 * `TEAR_CHANNEL_ADDR`: tear already owns the connection and speaks first, so no hello is sent
 * unless [helloName] is given (the `TEAR_SOCKET` TCP path).
 *
 * Nagle's algorithm is off: a frame is one write, and waiting for more would stall a step.
 */
public class TcpTransport(
    private val host: String,
    private val port: Int,
    private val helloName: String? = null,
    private val connectTimeoutMs: Int = 10_000,
    private val helloToken: String? = null,
) : HostTransport {
    public override val description: String = "tcp " + host + ":" + port

    public override fun open(): Duplex {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
        val output = socket.getOutputStream()
        if (helloName != null) {
            output.write(
                encodeHello(Hello(name = helloName, token = helloToken)).toByteArray(Charsets.UTF_8),
            )
            output.flush()
        }
        return StreamDuplex(socket.getInputStream(), output, description, true) {
            runCatching { socket.close() }
        }
    }
}

/**
 * A Unix domain socket (JDK 16+), for `TEAR_SOCKET` or `tear test --listen <path>`.
 *
 * It lives in its own class so a runtime without Unix sockets (an older Android, say) can still
 * load the rest of the library; [Transports.dial] creates it by name and falls back cleanly.
 */
public class UnixSocketTransport(
    private val path: String,
    helloName: String,
    helloToken: String? = null,
) : HostTransport {
    private val helloName: String? = helloName.ifEmpty { null }
    private val helloToken: String? = helloToken?.ifEmpty { null }

    public override val description: String = "unix " + path

    public override fun open(): Duplex {
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            channel.connect(UnixDomainSocketAddress.of(path))
        } catch (e: Throwable) {
            runCatching { channel.close() }
            throw e
        }
        val input = Channels.newInputStream(channel)
        val output = Channels.newOutputStream(channel)
        if (helloName != null) {
            output.write(
                encodeHello(Hello(name = helloName, token = helloToken)).toByteArray(Charsets.UTF_8),
            )
            output.flush()
        }
        return StreamDuplex(input, output, description, true) {
            runCatching { channel.close() }
        }
    }
}

/**
 * stdin and stdout, for driving a host by hand. Neither stream is ever closed, and nothing but
 * frames is written to stdout.
 */
public class StdioTransport : HostTransport {
    public override val description: String = "stdio"

    public override fun open(): Duplex =
        StreamDuplex(System.`in`, System.out, description, closeStreams = false)
}

/**
 * Chooses the connection tear gave this host, in the protocol's order:
 *
 * 1. `TEAR_CHANNEL_FDS`: two descriptors, leaving the app's stdio alone. tear names this
 *    channel only when it started the host with those descriptors, so a value that can't be
 *    used fails here instead of falling through: the next transports would end on stdio, where
 *    tear attached /dev/null, and the host would exit 0 without reporting its broken channel;
 * 2. `TEAR_CHANNEL_ADDR`: a connected TCP socket, with no hello;
 * 3. `TEAR_SOCKET`: tear is listening; connect, say hello as `TEAR_HOST` (default `main`)
 *    carrying `TEAR_SOCKET_TOKEN`;
 * 4. stdin and stdout.
 */
public object Transports {
    /** Opens the connection the environment names. */
    public fun openEnvironment(env: (String) -> String? = { System.getenv(it) }): Duplex {
        env("TEAR_CHANNEL_FDS")?.let { raw ->
            val fds = parseChannelFds(raw)
                ?: throw IOException("TEAR_CHANNEL_FDS is not two descriptors: \"" + raw + "\"")
            try {
                return FdTransport(fds.first, fds.second).open()
            } catch (e: IOException) {
                throw IOException(
                    "TEAR_CHANNEL_FDS names descriptors " + fds.first + "," + fds.second +
                        ", which this process can't open: " + e.message,
                    e,
                )
            }
        }
        env("TEAR_CHANNEL_ADDR")?.let { raw ->
            val target = parseTarget(raw)
            if (target is HostTarget.Tcp) {
                return TcpTransport(
                    target.host,
                    target.port,
                    helloName = null,
                    connectTimeoutMs = connectTimeout(env),
                ).open()
            }
        }
        env("TEAR_SOCKET")?.let { raw ->
            return dial(raw, dialedHostName(env), sendHello = true, env = env)
        }
        return StdioTransport().open()
    }

    /**
     * Connects to [target] (a TCP address or a Unix socket path), sending the hello for
     * [hostName] when [sendHello] is true. The hello carries the run's token ([token], else
     * `TEAR_SOCKET_TOKEN` from [env]), which a `--listen` listener requires.
     */
    public fun dial(
        target: String,
        hostName: String = "main",
        sendHello: Boolean = true,
        token: String? = null,
        env: (String) -> String? = { System.getenv(it) },
    ): Duplex {
        val runToken = (token ?: env("TEAR_SOCKET_TOKEN"))?.takeIf { it.isNotEmpty() }
        return when (val parsed = parseTarget(target)) {
            is HostTarget.Tcp ->
                TcpTransport(
                    parsed.host,
                    parsed.port,
                    helloName = if (sendHello) hostName else null,
                    helloToken = if (sendHello) runToken else null,
                    connectTimeoutMs = connectTimeout(env),
                ).open()
            is HostTarget.Unix ->
                unixTransport(
                    parsed.path,
                    if (sendHello) hostName else null,
                    if (sendHello) runToken else null,
                )
        }
    }

    private fun connectTimeout(env: (String) -> String?): Int {
        val raw = env("TEAR_CONNECT_TIMEOUT_MS")?.trim()?.toLongOrNull() ?: return 10_000
        if (raw <= 0L) return 10_000
        return if (raw > 24L * 60L * 60L * 1000L) (24L * 60L * 60L * 1000L).toInt() else raw.toInt()
    }

    private fun unixTransport(path: String, helloName: String?, helloToken: String?): Duplex {
        val transport = try {
            val type = Class.forName("dev.tear.host.UnixSocketTransport")
            type.getConstructor(String::class.java, String::class.java, String::class.java)
                .newInstance(path, helloName ?: "", helloToken) as HostTransport
        } catch (e: Throwable) {
            throw IOException("Unix sockets are unavailable on this runtime: " + e, e)
        }
        return transport.open()
    }
}