package com.edde746.mpv.engine.jvm.os

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout

/** DXGI's adapters, through their COM vtables. */
internal object Dxgi {
    /** Qualcomm's DXGI vendor ids: the FourCC 'QCOM' its Windows driver reports (Adreno X1-85), and its PCI-SIG id. */
    private val QUALCOMM_VENDOR_IDS = setOf(0x4D4F4351, 0x5143)

    /**
     * Whether mpv renders on a Qualcomm Adreno: DXGI's first adapter, the one mpv's d3d11 output takes when no
     * `d3d11-adapter` names another. An x64 build emulated on Windows on Arm sees the same adapter. False when DXGI
     * can't be read, which is logged.
     */
    val rendersOnQualcomm: Boolean by lazy {
        try {
            firstAdapterVendorId() in QUALCOMM_VENDOR_IDS
        } catch (e: Exception) {
            System.getLogger(Dxgi::class.java.name).log(System.Logger.Level.WARNING, "reading DXGI's adapter failed", e)
            false
        }
    }

    /** The vendor id of DXGI's first adapter; null when there is none. */
    private fun firstAdapterVendorId(): Int? = Arena.ofConfined().use { a ->
        val create = SymbolLookup.libraryLookup("dxgi", a).fn("CreateDXGIFactory1", I32, PTR, PTR)
        val iid = a.allocate(16).also { guid(it, IID_IDXGI_FACTORY1) }
        val out = a.allocate(PTR)
        val hr = create.call(iid, out) as Int
        check(hr >= 0) { "CreateDXGIFactory1 failed: 0x%08x".format(hr) }
        val factory = out.get(ValueLayout.ADDRESS, 0).reinterpret(Long.MAX_VALUE)
        try {
            if (method(factory, ENUM_ADAPTERS1, I32, PTR, I32, PTR).call(factory, 0, out) as Int != 0) return@use null
            val adapter = out.get(ValueLayout.ADDRESS, 0).reinterpret(Long.MAX_VALUE)
            try {
                val desc = a.allocate(DESC1_BYTES)
                val got = method(adapter, GET_DESC1, I32, PTR, PTR).call(adapter, desc) as Int
                check(got >= 0) { "IDXGIAdapter1::GetDesc1 failed: 0x%08x".format(got) }
                desc.get(ValueLayout.JAVA_INT, VENDOR_ID_OFFSET)
            } finally {
                release(adapter)
            }
        } finally {
            release(factory)
        }
    }

    private fun release(obj: MemorySegment) {
        method(obj, RELEASE, I32, PTR).call(obj)
    }

    /** The vtable entry [index] of the COM object [obj]. */
    private fun method(obj: MemorySegment, index: Int, ret: ValueLayout, vararg args: ValueLayout) = linker.downcallHandle(
        obj.get(ValueLayout.ADDRESS, 0).reinterpret(Long.MAX_VALUE).getAtIndex(ValueLayout.ADDRESS, index.toLong()),
        FunctionDescriptor.of(ret, *args),
    )

    private fun guid(segment: MemorySegment, text: String) {
        val hex = text.replace("-", "")
        segment.set(ValueLayout.JAVA_INT, 0, hex.substring(0, 8).toLong(16).toInt())
        segment.set(ValueLayout.JAVA_SHORT, 4, hex.substring(8, 12).toInt(16).toShort())
        segment.set(ValueLayout.JAVA_SHORT, 6, hex.substring(12, 16).toInt(16).toShort())
        for (b in 0 until 8) segment.set(ValueLayout.JAVA_BYTE, 8L + b, hex.substring(16 + b * 2, 18 + b * 2).toInt(16).toByte())
    }

    private const val IID_IDXGI_FACTORY1 = "770aae78-f26f-4dba-a829-253c83d1b387"

    /** IUnknown's Release, IDXGIFactory1's EnumAdapters1, IDXGIAdapter1's GetDesc1. */
    private const val RELEASE = 2
    private const val ENUM_ADAPTERS1 = 12
    private const val GET_DESC1 = 10

    /** DXGI_ADAPTER_DESC1: Description (WCHAR[128]) and then VendorId. */
    private const val DESC1_BYTES = 312L
    private const val VENDOR_ID_OFFSET = 256L
}
