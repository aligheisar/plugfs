package com.plugfs.android

internal class DebugConnection(
    val socket: java.io.Closeable,
    val input: java.io.InputStream,
    val output: java.io.OutputStream,
)
