package com.andrerinas.openheadunit.connection.carplaynative.airplay

import com.andrerinas.openheadunit.connection.carplaybox.BoxAudioSink
import com.andrerinas.openheadunit.connection.carplaybox.BoxVideoSink
import com.andrerinas.openheadunit.connection.carplaynative.CarPlaySigner
import com.andrerinas.openheadunit.connection.carplaynative.SignerException
import com.andrerinas.openheadunit.connection.carplaynative.airplay.RtspRoutes.Route
import com.andrerinas.openheadunit.connection.carplaynative.codec.BinaryPlist
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistException
import com.andrerinas.openheadunit.connection.carplaynative.codec.PlistValue
import com.andrerinas.openheadunit.connection.carplaynative.codec.Rtsp
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlaySocketFactory
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpListener
import com.andrerinas.openheadunit.connection.carplaynative.net.AirPlayTcpStream
import com.andrerinas.openheadunit.connection.carplaynative.net.JvmAirPlaySocketFactory
import com.andrerinas.openheadunit.utils.AppLog
import com.example.CarPlayHandshakeLog
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The AirPlay receiver of one session, bound to [bindAddress] (the tunnel address only); [close] ends every thread and socket.
 * Follows xcertplay (https://github.com/shilapi/xcertplay) `airplay/AirPlaySession.kt` and `CarPlayMediaEngine.kt`,
 * with the peer check and the bounded buffers of DiPlay (https://github.com/shihabal3amri/DiPlay); the silence rule follows LIVI (https://github.com/f-io/LIVI) crate livi-cp.
 */
class AirPlayServer(
    private val bindAddress: InetAddress,
    private val info: InfoPlist.Config,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    private val signer: CarPlaySigner,
    private val video: BoxVideoSink,
    private val audio: BoxAudioSink,
    private val listener: Listener,
    private val elapsed: () -> Long,
    private val acceptsPeer: (InetAddress) -> Boolean = { PeerGate.isNcmPeer(it, bindAddress) },
    private val nanoClock: () -> Long = System::nanoTime,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val sockets: AirPlaySocketFactory = JvmAirPlaySocketFactory(bindAddress),
) : Closeable {

    interface Listener {
        /**
         * Gate called before accepting an incoming control connection. Returning `false` closes the
         * socket immediately without starting RTSP/video/audio or replacing an active session.
         */
        fun onControlConnectionAccepted(peer: String): Boolean = true

        /** The phone opened a control connection. [peer] is the short address text. */
        fun onControlConnection(peer: String)

        /** The size of the picture in the screen config. */
        fun onVideoSize(width: Int, height: Int)

        /** The first frame went to the decoder. */
        fun onStreaming()

        /** /setup negotiated screen/audio streams (never blocks on a SurfaceView). */
        fun onSetupComplete(peer: String) = Unit

        /** RTSP FLUSH requested by the iPhone; flush decoder and audio buffers cleanly. */
        fun onFlush() = Unit

        /** An authentication or pairing step failed (/auth-setup, /pair-setup, /pair-verify, or MFi signer). */
        fun onAuthFailed(reason: String) = Unit

        /** The user tapped the OEM "Return to Car" icon in CarPlay (`POST /command` with `type = "requestUI"`). */
        fun onRequestUi() = Unit

        /** The session ended on its own: a teardown, a silent phone or a lost channel after SETUP. Never called by [close]. */
        fun onEnded(reason: String)

        /** The current control connection ended before its SETUP. A replaced connection and [close] do not call it. */
        fun onEndedBeforeSetup(reason: String)
    }

    private val closed = AtomicBoolean(false)
    private val resources = Resources()
    private val connectionCount = AtomicInteger()
    private val formats = AudioChannelFormats()
    private val throttle = KeyFrameThrottle()
    @Volatile private var current: Connection? = null
    @Volatile private var server: AirPlayTcpListener? = null
    private val maxX = (info.main.widthPixels and 0xffff).toInt()
    private val maxY = (info.main.heightPixels and 0xffff).toInt()
    private val touchLogged = AtomicBoolean(false)
    private val keyframeLogged = AtomicBoolean(false)

    /** Binds the control listener and returns its port. Call once. */
    fun start(strictPort: Boolean = false): Int {
        check(!closed.get() && server == null) { "AirPlayServer is single use" }
        val listening = resources.track(
            if (strictPort) {
                sockets.bindTcp(7000, 2)
            } else {
                try { sockets.bindTcp(7000, 2) } catch (_: IOException) { sockets.bindTcp(0, 2) }
            },
        )
        server = listening
        resources.spawn("carplay-airplay-accept") { acceptLoop(listening) }
        return listening.localPort
    }

    /**
     * Sends a touch report. [contacts] are in pixels of the picture [pictureWidth] by [pictureHeight]; they are mapped to
     * the display /info declared and clamped to it. False when the event channel is not ready.
     */
    fun sendTouch(contacts: List<AirPlayTouchReport.Contact>, pictureWidth: Int, pictureHeight: Int): Boolean {
        val scaled = AirPlayTouchReport.toDisplay(contacts, pictureWidth, pictureHeight, maxX, maxY)
        val sent = current?.send(AirPlayCommands.touch(AirPlayTouchReport.touch(scaled))) == true
        if (!sent && touchLogged.compareAndSet(false, true)) AppLog.w("CarPlayNative: touch dropped, the event channel is not ready")
        return sent
    }

    /** Sends an arbitrary HID report (media, telephony, knob) on the event channel. */
    fun sendHidReport(uid: Long, report: ByteArray): Boolean =
        current?.send(AirPlayCommands.hidSendReport(uid, report)) == true

    /** Asks the phone for a key frame of the main screen, at most once a second. [reason] goes to the log. */
    fun requestKeyframe(reason: String) {
        val connection = current
        if (connection == null || !connection.eventReady) {
            if (keyframeLogged.compareAndSet(false, true)) AppLog.i("CarPlayNative: keyframe not requested ($reason), the event channel is not ready")
            return
        }
        if (!throttle.tryAcquire(elapsed())) return
        if (connection.send(AirPlayCommands.forceKeyFrame())) AppLog.i("CarPlayNative: keyframe requested ($reason)") else throttle.release()
    }

    /** Drops the active client session (if any) without closing the listening socket. */
    fun disconnectCurrent(reason: String) {
        current?.close(reason, quiet = true)
        current = null
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        current?.close("server closed", quiet = true)
        current = null
        resources.close()
    }

    private fun acceptLoop(listening: AirPlayTcpListener) {
        while (!closed.get()) {
            val socket = try { listening.accept() } catch (_: IOException) { return }
            val peer = socket.peerAddress
            if (!acceptsPeer(peer)) {
                AppLog.w("CarPlayNative: AirPlay connection from a host outside the NCM link refused")
                runCatching { socket.close() }
                continue
            }
            val text = Ipv6Text.of(peer)
            AppLog.i("CarPlayNative: AirPlay connection from $text")
            CarPlayHandshakeLog.record("AirPlay TCP connected from $text")
            if (!listener.onControlConnectionAccepted(text)) {
                AppLog.w("CarPlayNative: AirPlay connection from $text refused by listener")
                CarPlayHandshakeLog.record("AirPlay TCP from $text refused by listener")
                runCatching { socket.close() }
                continue
            }
            current?.close("replaced by a new connection", quiet = true)
            val connection = Connection(socket, peer, connectionCount.incrementAndGet())
            current = connection
            if (closed.get()) { connection.close("server closed", quiet = true); return }
            // Start RTSP handshake thread BEFORE notifying UI so no reply ever waits on ProjectionActivity.
            connection.start()
            listener.onControlConnection(text)
        }
    }

    private fun connectionEnded(connection: Connection, reason: String) {
        if (current !== connection) return
        if (!connection.setupDone) {
            AppLog.i("CarPlayNative: AirPlay connection ended before SETUP ($reason)")
            listener.onEndedBeforeSetup(reason)
            return
        }
        if (connection.ended.compareAndSet(false, true)) listener.onEnded(reason)
    }

    private inner class Connection(private val socket: AirPlayTcpStream, val peer: InetAddress, private val number: Int) {
        private val own = Resources()
        private val isClosed = AtomicBoolean(false)
        private val pairSetup = PairSetup(identity, pairings)
        private val pairVerify = PairVerify(identity, pairings)
        private val tracker = AirPlayCommandTracker()
        private val eventQueue = LinkedBlockingQueue<ByteArray>(EVENT_QUEUE)
        private val eventWriteLock = Any()
        private val cseq = AtomicInteger()
        private val authLogged = AtomicBoolean(false)
        private val queueLogged = AtomicBoolean(false)
        private val feedbackCount = AtomicInteger(0)
        @Volatile private var cipher: ControlCipher? = null
        @Volatile private var eventCipher: ControlCipher? = null
        @Volatile private var eventSocket: AirPlayTcpStream? = null
        @Volatile var eventReady = false
            private set
        @Volatile var setupDone = false
            private set

        /** Once per connection: the wireless manager keeps one server for many sessions. */
        val ended = AtomicBoolean(false)
        @Volatile private var silence: PhoneSilence? = null
        @Volatile private var screen: Resources? = null
        private val audioStreams = HashMap<Int, Resources>()
        private var sessionOpen = false
        // Rtsp.parse caps a header at 64 KiB and a body at 1 MiB; a record is at most 64 KiB, so both buffers stay bounded.
        private var encrypted = ByteArray(0)
        private var plain = ByteArray(0)
        private var inFlight: String? = null

        fun start() {
            own.spawn("carplay-airplay-control-$number") { run() }
        }

        /** Queues a command for the event channel. False when the channel is not ready or the queue is full. */
        fun send(command: PlistValue.Dict): Boolean {
            if (!eventReady) return false
            val number = cseq.incrementAndGet()
            val type = command["type"]?.asText ?: "?"
            tracker.sent(number, type)
            val queued = eventQueue.offer(AirPlayCommands.eventRequest(command, number))
            if (!queued && queueLogged.compareAndSet(false, true)) AppLog.w("CarPlayNative: the event queue is full ($EVENT_QUEUE); a command was dropped")
            return queued
        }

        fun close(reason: String, quiet: Boolean) {
            if (!isClosed.compareAndSet(false, true)) return
            eventReady = false
            runCatching { socket.close() }
            // Every stream group is tracked by own; walking audioStreams here could race a SETUP on the control thread.
            own.close()
            if (!quiet) connectionEnded(this, reason)
        }

        private fun run() {
            var reason = "the phone closed the control connection"
            try {
                socket.setSoTimeout(POLL_MS)
                val input = socket.inputStream
                val output = socket.outputStream
                val buffer = ByteArray(READ_BYTES)
                while (!isClosed.get()) {
                    val count = try { input.read(buffer) } catch (_: SocketTimeoutException) {
                        if (silence?.isSilent(elapsed()) == true) { reason = "the phone has been silent for ${PhoneSilence.SILENT_MS / 1000} s"; break }
                        continue
                    }
                    if (count < 0) break
                    silence?.heard(elapsed())
                    val failure = onBytes(buffer, count, output)
                    if (failure != null) { reason = failure; break }
                }
            } catch (e: IOException) {
                if (!isClosed.get()) reason = failed(e)
            } catch (e: RuntimeException) {
                reason = failed(e)
            }
            close(reason, quiet = false)
        }

        /** Names the message, the request in flight and where it threw: users' logs carry no stack trace. */
        private fun failed(e: Exception): String {
            val during = inFlight?.let { ", during $it" } ?: ""
            val top = e.stackTrace.firstOrNull()?.let { " at ${it.className.substringAfterLast('.')}.${it.methodName}" } ?: ""
            val ours = e.stackTrace.firstOrNull { it.className.startsWith("com.andrerinas.") }
                ?.let { " from ${it.className.substringAfterLast('.')}.${it.methodName}" } ?: ""
            return "control connection failed (${e.javaClass.simpleName}: ${e.message}$during$top$ours)"
        }

        /** Returns a reason to end the connection, or null. */
        private fun onBytes(chunk: ByteArray, count: Int, output: java.io.OutputStream): String? {
            val active = cipher
            val data = if (active == null) chunk.copyOf(count) else {
                encrypted += chunk.copyOf(count)
                val decrypted = active.decrypt(encrypted) ?: return "a control record failed its tag"
                encrypted = decrypted.rest
                decrypted.data
            }
            plain += data
            val parsed = Rtsp.parse(plain)
            if (parsed !is Rtsp.Parsed.Ok) return "an RTSP message was too large"
            plain = parsed.rest
            for (request in parsed.requests) {
                val routeLabel = "${request.method} ${request.path}"
                inFlight = routeLabel
                val route = RtspRoutes.route(request.method, request.path, cipher != null)
                val response = try { handle(request, route) } catch (e: SignerException) {
                    val msg = "AirPlay auth failed: MFi signer error on $routeLabel (${e.message})"
                    AppLog.w("CarPlayNative: $msg")
                    CarPlayHandshakeLog.record(msg)
                    listener.onAuthFailed("AirPlay auth failed")
                    Rtsp.Response(500)
                } catch (e: RuntimeException) {
                    val msg = "AirPlay $routeLabel failed (${e.javaClass.simpleName}: ${e.message})"
                    AppLog.w("CarPlayNative: $msg")
                    CarPlayHandshakeLog.record(msg)
                    if (route == Route.AuthSetup || route == Route.PairSetup || route == Route.PairVerify) {
                        listener.onAuthFailed("AirPlay auth failed")
                    }
                    Rtsp.Response(500)
                }
                val shouldLog = when (route) {
                    Route.Feedback -> feedbackCount.incrementAndGet() <= 2
                    Route.Options -> false
                    else -> true
                }
                if (shouldLog) {
                    CarPlayHandshakeLog.record("RTSP $routeLabel -> ${response.status}")
                }
                val wire = Rtsp.buildResponse(request, response)
                output.write(active?.encrypt(wire) ?: wire)
                output.flush()
                inFlight = null
                if (cipher == null) pairVerify.controlKeys?.let {
                    cipher = ControlCipher(it.readKey, it.writeKey)
                    AppLog.i("CarPlayNative: pair-verify done")
                    CarPlayHandshakeLog.record("AirPlay pair-verify complete (encrypted control active)")
                }
            }
            return null
        }

        private fun handle(request: Rtsp.Request, route: Route): Rtsp.Response = when (route) {
            Route.NeedsPairVerify -> Rtsp.Response(RtspRoutes.STATUS_NEEDS_PAIR_VERIFY)
            Route.PairSetup -> Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_PAIRING), body = pairSetup.handle(request.body))
            Route.PairVerify -> Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_PAIRING), body = pairVerify.handle(request.body))
            Route.AuthSetup -> {
                val body = AuthSetup.handle(request.body, signer)
                if (body == null) {
                    CarPlayHandshakeLog.record("AirPlay /auth-setup rejected request (400)")
                    listener.onAuthFailed("AirPlay auth failed")
                    Rtsp.Response(400)
                } else {
                    if (authLogged.compareAndSet(false, true)) {
                        AppLog.i("CarPlayNative: auth-setup done")
                        CarPlayHandshakeLog.record("AirPlay auth-setup complete")
                    }
                    Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_OCTET), body = body)
                }
            }
            Route.Info -> {
                AppLog.i("CarPlayNative: /info sent (audio=${!info.disableAudioOutput}, rate=${info.entertainmentSampleRate}, wirelessMedia=${info.wirelessMediaAudio})")
                Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_PLIST), body = InfoPlist.encode(info))
            }
            Route.Setup -> setup(request)
            Route.Record -> {
                CarPlayHandshakeLog.record("AirPlay /record accepted (Audio-Latency: 0) -> starting media loop")
                listener.onSetupComplete(Ipv6Text.of(peer))
                Rtsp.Response(headers = listOf("Audio-Latency" to "0"))
            }
            Route.Flush -> {
                CarPlayHandshakeLog.record("AirPlay FLUSH -> clearing video/audio buffers")
                listener.onFlush()
                Rtsp.Response()
            }
            Route.Teardown -> teardown(request)
            Route.Command -> {
                val type = (decode(request.body) as? PlistValue.Dict)?.get("type")?.asText
                if (type != null) {
                    AppLog.d("CarPlayNative: phone command $type")
                    CarPlayHandshakeLog.record("RTSP POST /command type=$type")
                }
                if (type == "requestUI") {
                    AppLog.i("CarPlayNative: phone requested host UI (OEM icon tapped)")
                    listener.onRequestUi()
                }
                if (type == "changeModes") {
                    Rtsp.Response(
                        headers = listOf("Content-Type" to RtspRoutes.CONTENT_PLIST),
                        body = InfoPlist.encodePlist(PlistValue.Dict(emptyList())),
                    )
                } else {
                    Rtsp.Response()
                }
            }
            Route.Feedback -> Rtsp.Response(
                headers = listOf("Content-Type" to RtspRoutes.CONTENT_PLIST),
                body = InfoPlist.encodePlist(PlistValue.Dict(emptyList())),
            )
            Route.Options -> Rtsp.Response(
                headers = listOf("Public" to "SETUP, RECORD, TEARDOWN, FLUSH, OPTIONS, GET_PARAMETER, SET_PARAMETER, POST, GET"),
            )
            Route.Other -> Rtsp.Response()
        }

        private fun decode(body: ByteArray): PlistValue? = try {
            BinaryPlist.decode(body)
        } catch (e: PlistException) {
            CarPlayHandshakeLog.record("AirPlay plist decode error during ${inFlight ?: "RTSP"}: ${e.message}")
            null
        }

        private fun setup(request: Rtsp.Request): Rtsp.Response {
            val body = decode(request.body) ?: return Rtsp.Response(400)
            val shared = pairVerify.sharedSecret ?: return Rtsp.Response(500)
            val answer = when (val parsed = SetupNegotiation.parse(body)) {
                null -> return Rtsp.Response(400)
                is SetupNegotiation.Request.SessionSetup -> openSession(parsed.session)
                is SetupNegotiation.Request.Streams -> openStreams(parsed.streams, shared)
            } ?: return Rtsp.Response(400)
            return Rtsp.Response(headers = listOf("Content-Type" to RtspRoutes.CONTENT_PLIST), body = InfoPlist.encodePlist(answer))
        }

        private fun openSession(session: SetupNegotiation.Session): PlistValue.Dict? {
            if (sessionOpen) { AppLog.w("CarPlayNative: a second session SETUP was refused"); return null }
            sessionOpen = true
            val quiet = PhoneSilence(elapsed()).also { silence = it }
            val timingPort = TimingChannel(sockets, peer, session.peerTimingPort, own, quiet, elapsed, nanoClock, wallClock).listen()
            val keepAlivePort = if (session.wantsKeepAlive) KeepAliveChannel(sockets, peer, own, quiet, elapsed).listen() else null
            val eventPort = openEvent()
            val features = SetupNegotiation.enabledFeatures(session.offeredFeatures, info.main.viewArea != null)
            return SetupNegotiation.sessionResponse(timingPort, eventPort, keepAlivePort, features)
        }

        private fun openEvent(): Int {
            val listening = own.track(sockets.bindTcp(0, 1))
            own.spawn("carplay-event-accept") {
                try {
                    val accepted = own.track(listening.acceptFrom(peer) { AppLog.w("CarPlayNative: event channel refused a host outside the session") })
                    runCatching { listening.close() }
                    serveEvents(accepted)
                } catch (_: IOException) {
                    // closed with the connection
                }
            }
            return listening.localPort
        }

        private fun serveEvents(event: AirPlayTcpStream) {
            val shared = pairVerify.sharedSecret ?: return close("pair-verify secret missing", quiet = false)
            event.setTcpNoDelay(true)
            val keys = StreamKeys.events(shared)
            val sealing = ControlCipher(keys.readKey, keys.writeKey)
            eventCipher = sealing
            eventSocket = event
            own.spawn("carplay-event-write") { writeEvents() }
            eventReady = true
            AppLog.i("CarPlayNative: event channel open")
            var pending = ByteArray(0)
            var framed = ByteArray(0)
            val buffer = ByteArray(READ_BYTES)
            val input = event.inputStream
            var reason = "the event channel closed"
            try {
                while (!isClosed.get()) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    pending += buffer.copyOf(count)
                    val decrypted = sealing.decrypt(pending)
                    if (decrypted == null) { reason = "an event record failed its tag"; break }
                    pending = decrypted.rest
                    framed += decrypted.data
                    val parsed = Rtsp.parse(framed)
                    if (parsed !is Rtsp.Parsed.Ok) { reason = "an event message was too large"; break }
                    framed = parsed.rest
                    parsed.requests.forEach(::onEventMessage)
                }
            } catch (e: IOException) {
                if (!isClosed.get()) reason = "the event channel failed (${e.javaClass.simpleName})"
            }
            close(reason, quiet = false)
        }

        private fun onEventMessage(message: Rtsp.Request) {
            if (message.method.startsWith("RTSP/") || message.method.startsWith("HTTP/")) {
                val answered = message.headers["cseq"]?.toIntOrNull()?.let { tracker.answered(it) } ?: return
                if (answered.shouldLog) AppLog.i("CarPlayNative: command ${answered.type} answered (#${answered.count})")
                return
            }
            // The phone's own requests on the event channel get an empty 200.
            val reply = Rtsp.buildResponse(message, Rtsp.Response())
            writeSealed(reply)
        }

        private fun writeEvents() {
            try {
                while (!isClosed.get()) {
                    val next = eventQueue.poll(POLL_MS.toLong(), TimeUnit.MILLISECONDS) ?: continue
                    writeSealed(next)
                }
            } catch (_: InterruptedException) {
                // close() interrupts the writer.
            } catch (e: IOException) {
                if (!isClosed.get()) close("the event write failed (${e.javaClass.simpleName})", quiet = false)
            }
        }

        private fun writeSealed(plainBytes: ByteArray) {
            synchronized(eventWriteLock) {
                val sealing = eventCipher ?: return
                val out = (eventSocket ?: return).outputStream
                out.write(sealing.encrypt(plainBytes))
                out.flush()
            }
        }

        private fun openStreams(streams: List<SetupNegotiation.Stream>, shared: ByteArray): PlistValue.Dict {
            val entries = ArrayList<PlistValue>()
            for (stream in streams) {
                when (stream) {
                    is SetupNegotiation.Stream.Screen -> {
                        AppLog.i("CarPlayNative: SETUP stream screen (connId=${stream.connectionId != null})")
                        screenEntry(stream, shared)?.let(entries::add)
                    }
                    is SetupNegotiation.Stream.Audio -> {
                        AppLog.i("CarPlayNative: SETUP stream audio type=${stream.type} audioType=${stream.audioType} formatBits=0x${stream.formatBits.toString(16)} connId=${stream.connectionId != null}")
                        audioEntry(stream, shared)?.let(entries::add)
                    }
                    is SetupNegotiation.Stream.Unsupported -> AppLog.i("CarPlayNative: stream type ${stream.type} is not served")
                }
            }
            setupDone = true
            listener.onSetupComplete(Ipv6Text.of(peer))
            return SetupNegotiation.streamsResponse(entries)
        }

        private fun screenEntry(stream: SetupNegotiation.Stream.Screen, shared: ByteArray): PlistValue? {
            val id = stream.connectionId
            if (id == null) {
                AppLog.w("CarPlayNative: the screen stream has no streamConnectionID; refused")
                return null
            }
            val group = Resources().also { own.track(it) }
            replaceScreen(group)
            val events = object : ScreenReceiver.Events {
                override fun onVideoSize(width: Int, height: Int) = listener.onVideoSize(width, height)
                override fun onFirstFrame() = listener.onStreaming()
                override fun onScreenEnded(reason: String) {
                    if (screen === group && !isClosed.get()) close(reason, quiet = false)
                }
            }
            val port = ScreenReceiver(StreamKeys.dataStream(shared, id), sockets, peer, group, video, events).listen()
            return SetupNegotiation.screenEntry(InfoPlist.STREAM_TYPE_MAIN_SCREEN, port)
        }

        private fun audioEntry(stream: SetupNegotiation.Stream.Audio, shared: ByteArray): PlistValue? {
            val id = stream.connectionId
            val channel = AirPlayAudioRouting.channelFor(stream.type)
            if (id == null || channel == null) {
                AppLog.w("CarPlayNative: the audio stream ${stream.type} has no streamConnectionID; refused")
                return null
            }
            val format = AirPlayAudioRouting.formatFor(stream.formatBits)
            if (format.sinkFormat == null) {
                AppLog.w("CarPlayNative: audio ${stream.type} ${stream.audioType} is ${format.codec}; its packets are dropped")
            }
            audioStreams.remove(stream.type)?.close()
            val group = Resources().also { audioStreams[stream.type] = it; own.track(it) }
            val receiver = AudioReceiver(
                StreamKeys.dataStream(shared, id), sockets, peer, stream.type, stream.audioType, format, channel, formats, audio, group,
            )
            val (data, control) = receiver.listen()
            return SetupNegotiation.audioEntry(stream, data, control)
        }

        /** The new group is current before the old one closes, so the old reader's end is not taken for the stream's end. */
        private fun replaceScreen(next: Resources?) {
            val old = screen
            screen = next
            old?.close()
        }

        private fun teardown(request: Rtsp.Request): Rtsp.Response {
            val body = decode(request.body) as? PlistValue.Dict
            val types = (body?.get("streams")?.asItems ?: emptyList()).mapNotNull { (it as? PlistValue.Dict)?.get("type")?.asLong }
            if (types.isEmpty()) {
                // As the references do: every stream closes and the connection stays until the phone closes it.
                replaceScreen(null)
                audioStreams.values.forEach { it.close() }
                audioStreams.clear()
                return Rtsp.Response()
            }
            for (type in types) {
                if (type == InfoPlist.STREAM_TYPE_MAIN_SCREEN) replaceScreen(null) else audioStreams.remove(type.toInt())?.close()
            }
            return Rtsp.Response()
        }
    }

    private companion object {
        const val READ_BYTES = 16 * 1024
        const val POLL_MS = 250

        /** Commands waiting for the event writer. A touch is about 100 bytes, so a full queue is under 13 KiB. */
        const val EVENT_QUEUE = 128
    }
}
