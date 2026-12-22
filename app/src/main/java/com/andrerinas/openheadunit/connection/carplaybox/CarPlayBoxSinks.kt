package com.andrerinas.openheadunit.connection.carplaybox

/**
 * Pure sink interfaces matching open-headunit's AirPlayStreams & CarPlayWirelessManager contract,
 * wired directly to our TS7-optimized zero-copy HardwareVideoDecoder and OpenSL ES audio engine.
 * (No CarPlayBox dongle or FFmpeg bloat.)
 */
interface BoxVideoSink {
    fun decode(buf: ByteArray, off: Int, len: Int)
    fun hookKeyframeRequests(request: (reason: String) -> Unit)
    fun unhookKeyframeRequests()
    fun stop(reason: String)
}

interface BoxAudioSink {
    fun open()
    fun configure(channel: Int, format: CarPlayBoxAudioFormat.Format)
    fun write(channel: Int, buf: ByteArray, off: Int, len: Int)
    fun close()
}
