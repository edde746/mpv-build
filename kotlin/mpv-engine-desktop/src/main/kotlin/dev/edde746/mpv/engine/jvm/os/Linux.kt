package dev.edde746.mpv.engine.jvm.os

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/**
 * libc: its numeric locale, and the eventfd and poll the Wayland video plane's threads wait on.
 *
 * mpv_create refuses to run under an LC_NUMERIC other than `C` (mpv prints and parses numbers with the C library), and
 * the JVM sets the C library's locale from the user's environment as it starts.
 */
internal object Posix {
    // glibc's LC_NUMERIC; macOS' libc numbers it 4 (only a developer's libmpv runs there: the libmpv tests).
    private val LC_NUMERIC = if (System.getProperty("os.name").startsWith("Mac")) 4 else 1
    // glibc's values: eventfd exists on Linux only.
    private const val EFD_CLOEXEC = 0x80000
    private const val EFD_NONBLOCK = 0x800
    const val POLLIN = 0x1
    const val POLLERR = 0x8
    const val POLLHUP = 0x10
    private val libc = linker.defaultLookup()
    private val setlocale by lazy { libc.fn("setlocale", PTR, I32, PTR) }
    private val eventfd by lazy { libc.fn("eventfd", I32, I32, I32) }
    private val poll by lazy { libc.fn("poll", I32, PTR, I64, I32) }
    private val read by lazy { libc.fn("read", I64, I32, PTR, I64) }
    private val write by lazy { libc.fn("write", I64, I32, PTR, I64) }
    private val close by lazy { libc.fn("close", I32, I32) }

    /** Sets LC_NUMERIC to `C` for the whole process; throws when the C library refuses. */
    fun useCNumericLocale() = Arena.ofConfined().use { a ->
        val result = setlocale.call(LC_NUMERIC, a.allocateFrom("C")) as MemorySegment
        check(result.address() != 0L) { "setlocale(LC_NUMERIC, \"C\") failed" }
    }

    /** A non-blocking eventfd: [signal] makes it readable until [drain]. */
    fun eventFd(): Int = (eventfd.call(0, EFD_CLOEXEC or EFD_NONBLOCK) as Int).also { check(it >= 0) { "eventfd failed" } }

    fun signal(fd: Int) = Arena.ofConfined().use { a ->
        write.call(fd, a.allocateFrom(ValueLayout.JAVA_LONG, 1L), 8L)
        Unit
    }

    fun drain(fd: Int) = Arena.ofConfined().use { a ->
        read.call(fd, a.allocate(ValueLayout.JAVA_LONG), 8L)
        Unit
    }

    fun close(fd: Int) {
        close.call(fd)
    }

    /**
     * Waits up to [timeoutMs] (-1: forever) for [fds] to be readable; returns each one's `revents` (POLLIN, POLLERR,
     * POLLHUP). EINTR and a timeout read as no events.
     */
    fun poll(fds: IntArray, timeoutMs: Int): IntArray = Arena.ofConfined().use { a ->
        val set = a.allocate(8L * fds.size, 4)
        fds.forEachIndexed { i, fd ->
            set.set(ValueLayout.JAVA_INT, 8L * i, fd)
            set.set(ValueLayout.JAVA_SHORT, 8L * i + 4, POLLIN.toShort())
            set.set(ValueLayout.JAVA_SHORT, 8L * i + 6, 0)
        }
        val n = poll.call(set, fds.size.toLong(), timeoutMs) as Int
        IntArray(fds.size) { i -> if (n > 0) set.get(ValueLayout.JAVA_SHORT, 8L * i + 6).toInt() and 0xFFFF else 0 }
    }
}

/**
 * The eventfd [fd] any thread wakes a plane's thread with. Once [close] has run a [signal] does nothing: the number may
 * belong to another file the process opened since, which the write would land in.
 */
internal class WakeFd(
    val fd: Int = Posix.eventFd(),
    private val write: (Int) -> Unit = Posix::signal,
    private val release: (Int) -> Unit = Posix::close,
) {
    private var closed = false

    @Synchronized
    fun signal() {
        if (!closed) write(fd)
    }

    @Synchronized
    fun close() {
        closed = true
        release(fd)
    }
}
