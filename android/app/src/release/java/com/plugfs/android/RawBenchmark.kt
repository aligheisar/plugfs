package com.plugfs.android

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

@Suppress("UNUSED_PARAMETER")
internal object RawBenchmark {
    fun framed(input: InputStream, output: OutputStream, running: () -> Boolean) {
        throw IOException("Framed benchmark requires a debug build")
    }

    fun run(input: InputStream, output: OutputStream, running: () -> Boolean, abort: () -> Unit) {
        throw IOException("Raw benchmark requires a debug build")
    }
}
