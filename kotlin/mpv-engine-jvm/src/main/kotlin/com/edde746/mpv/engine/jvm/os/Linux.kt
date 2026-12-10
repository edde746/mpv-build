package com.edde746.mpv.engine.jvm.os

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/**
 * libc's numeric locale. mpv_create refuses to run under an LC_NUMERIC other than `C` (mpv prints and parses numbers
 * with the C library), and the JVM sets the C library's locale from the user's environment as it starts.
 */
internal object Posix {
    // glibc's LC_NUMERIC; macOS' libc numbers it 4 (only a developer's libmpv runs there: the libmpv tests).
    private val LC_NUMERIC = if (System.getProperty("os.name").startsWith("Mac")) 4 else 1
    private val setlocale by lazy { linker.defaultLookup().fn("setlocale", PTR, I32, PTR) }

    /** Sets LC_NUMERIC to `C` for the whole process; throws when the C library refuses. */
    fun useCNumericLocale() = Arena.ofConfined().use { a ->
        val result = setlocale.call(LC_NUMERIC, a.allocateFrom("C")) as MemorySegment
        check(result.address() != 0L) { "setlocale(LC_NUMERIC, \"C\") failed" }
    }
}

/**
 * GL entry points resolved through glXGetProcAddressARB (context-independent under GLX), for the render-API video
 * host. Every call must run on Skiko's render thread with its GL context current.
 */
internal object Gl {
    const val TEXTURE_2D = 0x0DE1
    const val RGBA8 = 0x8058
    private const val RGBA = 0x1908
    private const val UNSIGNED_BYTE = 0x1401
    private const val TEXTURE_MIN_FILTER = 0x2801
    private const val TEXTURE_MAG_FILTER = 0x2800
    private const val LINEAR = 0x2601
    private const val FRAMEBUFFER = 0x8D40
    private const val COLOR_ATTACHMENT0 = 0x8CE0
    private const val FRAMEBUFFER_COMPLETE = 0x8CD5
    private const val FRAMEBUFFER_BINDING = 0x8CA6

    private val libGL = SymbolLookup.libraryLookup("libGL.so.1", Arena.global())
    private val getProc = libGL.fn("glXGetProcAddressARB", PTR, PTR)

    fun procAddress(name: MemorySegment): MemorySegment = getProc.call(name) as MemorySegment

    private fun fn(name: String, ret: ValueLayout?, vararg args: ValueLayout): MethodHandle {
        val address = Arena.ofConfined().use { a -> procAddress(a.allocateFrom(name)) }
        check(address.address() != 0L) { "GL function $name not found" }
        val desc = if (ret == null) FunctionDescriptor.ofVoid(*args) else FunctionDescriptor.of(ret, *args)
        return linker.downcallHandle(address, desc)
    }

    private val genTextures by lazy { fn("glGenTextures", null, I32, PTR) }
    private val bindTexture by lazy { fn("glBindTexture", null, I32, I32) }
    private val texImage2D by lazy { fn("glTexImage2D", null, I32, I32, I32, I32, I32, I32, I32, I32, PTR) }
    private val texParameteri by lazy { fn("glTexParameteri", null, I32, I32, I32) }
    private val genFramebuffers by lazy { fn("glGenFramebuffers", null, I32, PTR) }
    private val bindFramebuffer by lazy { fn("glBindFramebuffer", null, I32, I32) }
    private val framebufferTexture2D by lazy { fn("glFramebufferTexture2D", null, I32, I32, I32, I32, I32) }
    private val checkFramebufferStatus by lazy { fn("glCheckFramebufferStatus", I32, I32) }
    private val deleteFramebuffers by lazy { fn("glDeleteFramebuffers", null, I32, PTR) }
    private val getIntegerv by lazy { fn("glGetIntegerv", null, I32, PTR) }

    private fun gen(h: MethodHandle): Int = Arena.ofConfined().use { a ->
        val out = a.allocate(ValueLayout.JAVA_INT)
        h.call(1, out)
        out.get(ValueLayout.JAVA_INT, 0)
    }

    fun newTexture(w: Int, h: Int): Int {
        val t = gen(genTextures)
        bindTexture.call(TEXTURE_2D, t)
        texParameteri.call(TEXTURE_2D, TEXTURE_MIN_FILTER, LINEAR)
        texParameteri.call(TEXTURE_2D, TEXTURE_MAG_FILTER, LINEAR)
        texImage2D.call(TEXTURE_2D, 0, RGBA8, w, h, 0, RGBA, UNSIGNED_BYTE, MemorySegment.NULL)
        bindTexture.call(TEXTURE_2D, 0)
        return t
    }

    fun newFramebuffer(texture: Int): Int {
        val f = gen(genFramebuffers)
        bindFramebuffer.call(FRAMEBUFFER, f)
        framebufferTexture2D.call(FRAMEBUFFER, COLOR_ATTACHMENT0, TEXTURE_2D, texture, 0)
        val status = checkFramebufferStatus.call(FRAMEBUFFER) as Int
        check(status == FRAMEBUFFER_COMPLETE) { "framebuffer incomplete: 0x%x".format(status) }
        return f
    }

    fun deleteFramebuffer(f: Int) = Arena.ofConfined().use { a ->
        val ids = a.allocate(ValueLayout.JAVA_INT)
        ids.set(ValueLayout.JAVA_INT, 0, f)
        deleteFramebuffers.call(1, ids)
        Unit
    }

    fun bindFramebuffer(f: Int) { bindFramebuffer.call(FRAMEBUFFER, f) }

    fun currentFramebuffer(): Int = Arena.ofConfined().use { a ->
        val out = a.allocate(ValueLayout.JAVA_INT)
        getIntegerv.call(FRAMEBUFFER_BINDING, out)
        out.get(ValueLayout.JAVA_INT, 0)
    }
}
