package app.retro.slingeur

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * Port of slingbox_server.py's control protocol (login, dynamic key exchange,
 * stream setup, keepalive, IR send, logout) and the Solo/ProHD per-packet stream
 * decryption (process_solo_msg). This talks directly to the Slingbox; there is no
 * Python server involved.
 *
 * Deliberately faithful to the reference, including its quirks (e.g. SendKeycode's
 * oddly-sized, non-8-byte-aligned payload -- see SlingboxCrypto.crypt), because the
 * real device expects exactly these bytes.
 */
class SlingboxClient(
    val host: String,
    val port: Int,
    val password: String,
    val log: (String) -> Unit = {}
) {
    // ---- Session state (mirrors the Python streamer()'s nonlocal/closure vars) ----
    private var sid = 0
    private var seq = 0
    private var smode = 0x2000
    private var skey = SlingboxCrypto.DEFAULT_KEY
    var stat = 0
        private set
    private var dbuf: ByteArray = ByteArray(0)

    // process_solo_msg carry-over state, persists across stream packets.
    private var tbd = 0
    private var dco: ByteArray = ByteArray(0)
    private var bco = 0
    private var bts = 0
    // Masked stream number (sn and 0x3F) that the current bco/dco carry actually
    // belongs to -- needed so a resolved carry can be emitted as a continuation of
    // the correct stream's frame, not whichever entry happens to resolve it next.
    private var pendingTailStreamNumber = -1

    private var controlSocket: Socket? = null
    private var controlOut: OutputStream? = null
    private var controlIn: InputStream? = null

    private var streamSocket: Socket? = null
    private var streamIn: InputStream? = null

    @Volatile var stopRequested = false

    // Whether readAndDemuxPacket() last returned false because nothing arrived
    // for the socket's whole read timeout, as opposed to the connection being
    // closed. Only tells the user which of the two happened.
    @Volatile var streamTimedOut = false
        private set

    companion object {
        // Fixed "random" challenge used by the reference server. The box doesn't
        // care that it's not actually random -- the dynamic key derivation mixes
        // in the box's own challenge too.
        val RAND16: ByteArray = hexToBytes("feedfacedeadbeef1111222233334444")

        // ASF Data Object GUID (75B22636-668E-11CF-A6D9-00AA0062CE6C in little-endian
        // byte layout). Marks the end of the ASF header and the start of the first
        // data packet; its fixed fields (GUID+Size+FileID+TotalPackets+Reserved) are
        // 50 bytes, hence +50 below.
        val ASF_DATA_OBJECT_GUID: ByteArray = byteArrayOf(
            0x36, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11,
            0xA6.toByte(), 0xD9.toByte(), 0x00, 0xAA.toByte(), 0x00, 0x62, 0xCE.toByte(), 0x6C
        )
        const val ASF_DATA_OBJECT_FIXED_SIZE = 50

        val SLINGBOX_MAGIC_UTF16LE: ByteArray = "Slingbox".toByteArray(Charset.forName("UTF-16LE"))

        fun hexToBytes(s: String): ByteArray {
            val n = s.length / 2
            val out = ByteArray(n)
            for (i in 0 until n) {
                out[i] = ((Character.digit(s[i * 2], 16) shl 4) + Character.digit(s[i * 2 + 1], 16)).toByte()
            }
            return out
        }

        private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int = 0): Int {
            if (needle.isEmpty()) return -1
            outer@ for (i in from..haystack.size - needle.size) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return i
            }
            return -1
        }

        /** [openHttpVideoStream]'s resolved target, after [parseSlingerServerHost]
         *  has sorted out which of the Host field, the Port field, and the
         *  reference server's own configurable "urlbase" path each actually won. */
        data class SlingerServerEndpoint(val host: String, val port: Int, val path: String)

        /**
         * Lets a Slinger-server box's "Host" field hold a full URL
         * (`[http://]host[:port][/urlbase]`) instead of a bare hostname/IP,
         * so a server running with a non-default `urlbase` config (see
         * [openHttpVideoStream]'s own doc) or a non-default port can be
         * reached without a separate field for each. `http://`/`https://`
         * are both accepted and stripped either way -- this client only
         * ever speaks plain HTTP (see [connectAndParseAsfOverHttp]), so
         * there's no behavioral difference between them here.
         *
         * Precedence, per field: a port embedded in the URL always wins
         * over [fallbackPort] (the separate Port field's own value); a path
         * embedded in the URL always wins over the "/slingbox" default. A
         * bare hostname/IP with no scheme, port, or path (the common case,
         * and the only form this field used to accept at all) round-trips
         * unchanged -- [fallbackPort] wins and the path defaults, exactly
         * like before this existed.
         */
        fun parseSlingerServerHost(rawHost: String, fallbackPort: Int): SlingerServerEndpoint {
            val trimmed = rawHost.trim()
            val schemeStripped = when {
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
                else -> trimmed
            }
            val slashIdx = schemeStripped.indexOf('/')
            val hostPort = if (slashIdx >= 0) schemeStripped.substring(0, slashIdx) else schemeStripped
            val path = if (slashIdx >= 0) schemeStripped.substring(slashIdx) else ""
            val colonIdx = hostPort.lastIndexOf(':')
            val portFromUrl = if (colonIdx >= 0) hostPort.substring(colonIdx + 1).toIntOrNull() else null
            val host = if (colonIdx >= 0 && portFromUrl != null) hostPort.substring(0, colonIdx) else hostPort
            return SlingerServerEndpoint(
                host = host.ifBlank { trimmed },
                port = portFromUrl ?: fallbackPort,
                path = path.ifEmpty { "/slingbox" }
            )
        }

        /**
         * Where slingbox_server.py may expect IR commands for the box streamed
         * from [streamPath], in the order to try them. It has two URL schemes:
         *
         * - one box ([SLINGBOX] in config.ini): stream at /urlbase, or at / if
         *   urlbase is empty; remote at /Remote
         * - several ([SLINGBOXES]): stream at /urlbase/box, or at /box if
         *   urlbase is empty; remote at /Remote/box
         *
         * A path with a single component can be either, hence two candidates.
         * The wrong one is answered with 404 before any key is sent.
         */
        fun remotePathsFor(streamPath: String): List<String> {
            val parts = streamPath.substringBefore('?').split('/').filter { it.isNotEmpty() }
            return when (parts.size) {
                0 -> listOf("/Remote")
                1 -> listOf("/Remote", "/Remote/${parts[0]}")
                else -> listOf("/Remote/${parts.last()}")
            }
        }

        private fun opcodeName(opcode: Int): String = when (opcode) {
            0x67 -> "LOGIN"
            0xc6 -> "SETUP_DYNAMIC_KEY"
            0x7e -> "STREAM_CONTROL"
            0x93 -> "KICK_OFF_USER"
            0x6a -> "UNK_0x6a"
            0x85 -> "SELECT_VIDEO_SOURCE"
            0x86 -> "GET_KEY_CODES"
            0xa6 -> "MISC_PARAMS"
            0xb5 -> "SET_VIDEO_PARAMETERS"
            0x66 -> "KEEPALIVE"
            0x87 -> "SEND_KEYCODE"
            0x89 -> "SEND_DOTTED_KEYCODE"
            0x68 -> "LOGOUT"
            else -> "OPCODE"
        }
    }

    // ---- small binary-packing helpers (all little-endian, matching struct '<' format) ----

    private fun leInt(v: Int): ByteArray {
        val b = ByteArray(4)
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putInt(0, v)
        return b
    }

    private fun leShort(v: Int): ByteArray {
        val b = ByteArray(2)
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).putShort(0, v.toShort())
        return b
    }

    private fun zeros(n: Int): ByteArray = ByteArray(n)

    /** UTF-16LE-ish encoding used by the Python futf16(): one ASCII char -> (char, 0x00). */
    private fun futf16(s: String): ByteArray {
        val out = ByteArray(s.length * 2)
        for (i in s.indices) {
            out[i * 2] = s[i].code.toByte()
            out[i * 2 + 1] = 0
        }
        return out
    }

    /** struct '<Ns' semantics: zero-padded to exactly [size] bytes; errors if longer. */
    private fun fixedField(data: ByteArray, size: Int): ByteArray {
        require(data.size <= size) { "field of ${data.size} bytes overflows fixed size $size" }
        val out = ByteArray(size)
        System.arraycopy(data, 0, out, 0, data.size)
        return out
    }

    // ---- low level socket IO ----

    private fun readFully(input: InputStream, n: Int): ByteArray? {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r <= 0) return null
            off += r
        }
        return buf
    }

    /** Mirrors a single Python `.recv(maxLen)` call: one read, whatever is available. */
    private fun recvUpTo(input: InputStream, maxLen: Int): ByteArray {
        val buf = ByteArray(maxLen)
        val r = input.read(buf, 0, maxLen)
        if (r <= 0) return ByteArray(0)
        return buf.copyOf(r)
    }

    private fun slingOpen(connectionType: String, sessionId: Int): Socket {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), 15_000)
        s.soTimeout = 20_000
        val request = "GET /stream.asf HTTP/1.1\r\nAccept: */*\r\n" +
            "Pragma: Sling-Connection-Type=$connectionType, Session-Id=$sessionId\r\n\r\n"
        s.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
        s.getOutputStream().flush()
        return s
    }

    // ---- control command plumbing (sling_cmd) ----

    @Synchronized
    private fun sendCmd(opcode: Int, data: ByteArray, msgType: Int = 0x0101): Boolean {
        val cOut = controlOut ?: return false
        val cIn = controlIn ?: return false

        log("→ ${opcodeName(opcode)} (0x${opcode.toString(16)}) seq=${seq + 1}")

        var parity = 0
        if (smode == 0x8000) {
            for (b in data) parity = parity xor (b.toInt() and 0xFF)
        }
        seq++

        val header = ByteArray(32)
        val hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        hb.putShort(0, msgType.toShort())
        hb.putShort(2, sid.toShort())
        hb.putShort(4, opcode.toShort())
        hb.putShort(6, 0)
        hb.putShort(8, seq.toShort())
        hb.putShort(16, data.size.toShort())
        hb.putShort(18, smode.toShort())
        hb.putShort(24, parity.toShort())

        val payload = try {
            SlingboxCrypto.crypt(data, skey)
        } catch (e: Exception) {
            log("Error encrypting command 0x${opcode.toString(16)}: $e")
            return false
        }

        try {
            cOut.write(header)
            cOut.write(payload)
            cOut.flush()
        } catch (e: Exception) {
            log("Error sending command 0x${opcode.toString(16)}: $e")
            return false
        }

        if (opcode == 0x66) return true // keepalive: fire and forget, no response read here

        // Unlike the write above, this read was never guarded -- a stale/dead
        // control connection (e.g. after a long idle period) throws
        // SocketTimeoutException here, which went uncaught all the way up
        // through an IR button's bare background Thread and crashed the
        // whole process. Every other failure mode in this function already
        // returns false + logs instead of throwing; this one should too.
        return try {
            val response = readFully(cIn, 32) ?: return false
            val rb = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN)
            sid = rb.getShort(2).toInt() and 0xFFFF
            stat = rb.getShort(12).toInt() and 0xFFFF
            val dlen = rb.getShort(16).toInt() and 0xFFFF

            if (opcode == 0x68) return true // logout: ignore errors / don't consume a body

            if (stat != 0 && stat != 0x0d && stat != 0x13) {
                log("cmd: 0x${opcode.toString(16)} err: 0x${stat.toString(16)} dlen=$dlen")
            }
            if (dlen > 0) {
                val raw = recvUpTo(cIn, 512)
                dbuf = try {
                    SlingboxCrypto.decrypt(raw, skey)
                } catch (e: Exception) {
                    log("Error decrypting response to 0x${opcode.toString(16)}: $e")
                    ByteArray(0)
                }
            }
            true
        } catch (e: Exception) {
            log("Error reading response to 0x${opcode.toString(16)}: $e")
            false
        }
    }

    // ---- session setup, port of start_slingbox_session ----

    /**
     * Logs in, negotiates the dynamic session key, kicks off any other connected
     * client, selects the configured video source and sets stream parameters.
     * Returns true on success. On failure, check [stat] / the log for why.
     */
    fun startSession(
        videoSource: Int?,
        resolution: Int,
        frameRate: Int,
        videoBandwidth: Int,
        videoSmoothness: Int,
        iframeRate: Int,
        audioBitRate: Int
    ): Boolean {
        skey = SlingboxCrypto.DEFAULT_KEY
        smode = 0x2000
        sid = 0
        seq = 0

        log("Connecting control channel to $host:$port ...")
        val s = slingOpen("Control", sid)
        controlSocket = s
        controlOut = s.getOutputStream()
        controlIn = s.getInputStream()

        log("Logging in ...")
        val loginData = leInt(0) + fixedField(futf16("admin"), 32) + fixedField(futf16(password), 32) + zeros(132)
        if (!sendCmd(0x67, loginData)) {
            log("Slingbox did not respond to login request.")
            return false
        }
        if (stat != 0) {
            when (stat) {
                0x2 -> log("Login error 0x2: check the admin password.")
                0x2b -> log("Login error 0x2b: Slingbox might be bricked.")
                else -> log("Unknown login error, stat=0x${stat.toString(16)}")
            }
            return false
        }
        log("Logged in, session id=$sid")

        log("Setting up dynamic key ...")
        val dynKeyData = leInt(1) + fixedField(RAND16, 16) + zeros(36)
        if (!sendCmd(0xc6, dynKeyData)) return false
        if (stat != 0) {
            log("Error setting up dynamic key, stat=0x${stat.toString(16)}")
            return false
        }
        if (dbuf.size < 16) {
            log("Dynamic key response too short (${dbuf.size} bytes)")
            return false
        }
        val challenge = dbuf.copyOfRange(0, 16)
        skey = SlingboxCrypto.newKey(sid, RAND16, challenge)
        smode = 0x8000
        log("Dynamic key established.")

        if (!sendCmd(0x7e, leInt(1) + leInt(0))) return false
        var retries = 0
        while (stat != 0 && retries < 3) {
            retries++
            log("Box in use, kicking off other user (attempt $retries) ...")
            val kickData = fixedField(futf16("admin"), 32) + fixedField(futf16(password), 32) + zeros(8)
            sendCmd(0x93, kickData)
            Thread.sleep(1000)
            sendCmd(0x6a, leInt(1) + zeros(172))
            sendCmd(0x7e, leInt(1) + leInt(0))
        }
        if (stat != 0) {
            log("Cannot kick off other user; giving up.")
            return false
        }

        if (videoSource != null) {
            log("Selecting video source $videoSource")
            if (!sendCmd(0x85, leShort(videoSource) + leShort(0) + leShort(0) + leShort(0))) return false
            if (stat != 0) {
                log("Error selecting video source, stat=0x${stat.toString(16)}")
                return false
            }
            sendCmd(0x86, leShort(0x0400 + videoSource) + zeros(254))
        }

        sendCmd(
            0xa6,
            leShort(0x1cf) + leShort(0) + leShort(0x40) + leShort(0x10) + leShort(0x5000) +
                leShort(0x180) + leShort(1) + leShort(0x1e) + leShort(0) + leShort(0x3d) + zeros(76)
        )

        if (!setVideoParameters(resolution, frameRate, videoBandwidth, videoSmoothness, iframeRate, audioBitRate)) {
            return false
        }

        log("Session established. sid=$sid")
        return true
    }

    /**
     * Sends SET_VIDEO_PARAMETERS (0xb5) over the already-established control
     * connection -- just a regular command, same mechanism as [sendKeycode]/
     * [keepAlive]. Factored out of [startSession] so a caller can re-send new
     * parameters mid-session (e.g. after the user changes resolution/bitrate/
     * etc. in Settings) without a fresh login -- nothing about this command
     * requires one.
     */
    fun setVideoParameters(
        resolution: Int, frameRate: Int, videoBandwidth: Int,
        videoSmoothness: Int, iframeRate: Int, audioBitRate: Int
    ): Boolean {
        log("Setting video parameters (${SlingboxResolution.dimensionsLabel(resolution)} framerate=$frameRate bw=$videoBandwidth smoothness=$videoSmoothness iframe=$iframeRate audio=$audioBitRate)")
        val vp = leInt(0xff) + leInt(0xff) + leInt(resolution) + leInt(1) +
            leInt((iframeRate shl 24) + (frameRate shl 16) + videoBandwidth) +
            leInt(0x10001 + (videoSmoothness shl 8)) +
            leInt(3) + leInt(1) + leInt(audioBitRate) + leInt(0x4f) + leInt(1) +
            fixedField(RAND16, 16) +
            leInt(0x1012020) + leInt(1) +
            zeros(92)
        if (!sendCmd(0xb5, vp)) return false
        if (stat != 0) {
            log("Error setting video parameters, stat=0x${stat.toString(16)}")
            return false
        }
        return true
    }

    // ---- IR / keycodes ----

    /**
     * Single (non-ProHD-dotted) keycode, e.g. digits/buttons.
     *
     * The reference server builds this payload with Python's
     * `pack('467x 4h', ...)` -- no explicit byte-order prefix, which makes
     * struct use *native* size/alignment rather than flat little-endian. That
     * silently inserts one extra padding byte here: offset 467 is odd, and
     * native 'h' (short) fields need 2-byte alignment, so struct pads to 468
     * before the shorts begin. Confirmed by actually running that exact
     * pack() call (476 bytes, not the naively-expected 475 from 467+8) rather
     * than assuming it -- this is exactly the kind of one-byte protocol
     * mismatch that's easy to get wrong and silent until the box rejects it.
     */
    fun sendKeycode(key: Int, rccode: Int) {
        val cmd = byteArrayOf(key.toByte(), 0, 0, (rccode and 0xFF).toByte())
        val payload = cmd + zeros(468) + leShort(rccode and 0xFF) + leShort(0) + leShort(0) + leShort(0)
        log("Sending keycode $key (rccode=$rccode)")
        sendCmd(0x87, payload)
    }

    /** ProHD-style "code.chan.subchan" keycode. */
    fun sendDottedKeycode(code: Int, chan: Int, subchan: Int) {
        val cmd = byteArrayOf(
            code.toByte(), 0, 0, 0,
            (chan and 0xFF).toByte(), ((chan shr 8) and 0xFF).toByte(),
            subchan.toByte(), 0
        )
        val payload = cmd + zeros(8)
        log("Sending dotted keycode $code.$chan.$subchan")
        sendCmd(0x89, payload)
    }

    // Synchronized as a whole (sendCmd() alone already is): otherwise the
    // drain below could swallow the response to a command another thread
    // (an IR keypress) sent in between, leaving that one blocked, holding the
    // lock, until its read times out.
    @Synchronized
    fun keepAlive() {
        sendCmd(0x66, ByteArray(0))
        // Drain any unsolicited bytes the box may have sent, same as the reference's
        // non-blocking select+recv after a keepalive.
        try {
            val cIn = controlIn
            if (cIn != null && cIn.available() > 0) {
                cIn.read(ByteArray(8192))
            }
        } catch (_: Exception) {
        }
    }

    fun logout() {
        try {
            sendCmd(0x68, ByteArray(0))
        } catch (_: Exception) {
        }
    }

    fun closeControl() {
        try {
            controlSocket?.close()
        } catch (_: Exception) {
        }
        controlSocket = null
        controlOut = null
        controlIn = null
    }

    fun closeStream() {
        try {
            streamSocket?.close()
        } catch (_: Exception) {
        }
        // Closing the socket above already closes its own input stream too,
        // making this redundant (but harmless) for every other mode -- the
        // one case that actually needs it is openLocalFileStream(), whose
        // InputStream has no backing Socket at all, so streamSocket?.close()
        // above never touches it and the underlying file descriptor would
        // otherwise leak.
        try {
            streamIn?.close()
        } catch (_: Exception) {
        }
        streamSocket = null
        streamIn = null
    }

    // ---- A/V stream: open, read header, decrypt data packets (Solo/ProHD path) ----

    private fun resetDecryptCarry() {
        tbd = 0
        dco = ByteArray(0)
        bco = 0
        bts = 0
        pendingTailStreamNumber = -1
    }

    data class StreamStart(val streamHeader: ByteArray, val packetSize: Int)

    /**
     * Opens the stream connection and returns the raw ASF header bytes (everything
     * up to and including the ASF Data Object's fixed fields) plus the packet size
     * to use for subsequent reads. Does NOT apply the reference server's cosmetic
     * header patches (source-name text, Solo/SB240 audio format-tag rewrite) --
     * this intentionally preserves the box's true, original header so the real
     * codec IDs can be inspected (e.g. with ffprobe) instead of being overwritten.
     */
    fun openStream(resolution: Int, solo: Boolean): StreamStart {
        log("Opening stream channel ...")
        // This client may be reused after an earlier stream, which can have
        // timed out, or been left in the middle of a frame.
        streamTimedOut = false
        resetDecryptCarry()
        val s = slingOpen("Stream", sid)
        streamSocket = s
        streamIn = s.getInputStream()

        val pksize = if (solo) {
            if (resolution != 0) 3000 else 1636
        } else 3072

        val peekBuf = peek(streamIn!!, pksize)
        val dataObjIdx = indexOf(peekBuf, ASF_DATA_OBJECT_GUID)
        if (dataObjIdx < 0) {
            throw IllegalStateException("ASF Data Object GUID not found in first $pksize bytes; unexpected stream format")
        }
        val headerLen = dataObjIdx + ASF_DATA_OBJECT_FIXED_SIZE
        val streamHeader = peekBuf.copyOfRange(0, headerLen)

        // Consume exactly headerLen bytes so the stream position is at the start of
        // the first data packet (matches stream.recv(h264_header_pos) in Python).
        // Must go through readFullyStream (not readFully) so it drains the bytes we
        // already buffered in peek() first, rather than blocking on fresh socket data.
        val consumed = readFullyStream(streamIn!!, headerLen)
            ?: throw IllegalStateException("Stream closed while consuming header")
        check(consumed.size == headerLen)

        log("Stream header is $headerLen bytes, packet size $pksize bytes.")
        return StreamStart(streamHeader, pksize)
    }

    /**
     * "Slinger server" mode: instead of the box's own login/dynamic-key
     * protocol, connects to a slingbox_server.py instance's plain HTTP
     * endpoint ([host]:[port]"/slingbox" by default -- that path matches
     * its own default URLbase config value). It has already logged into
     * the real box and decrypted its stream itself, so what comes back here
     * -- after a minimal HTTP response -- is a standard, unencrypted ASF
     * header and Data Packets: the same format [parseStandardAsfPacket]
     * already handles for the untested 350/500/M1/M2 and 240 box types.
     * No control channel is opened at all in this mode (no login, no
     * keepalive, no [sendKeycode]) -- see [sendHttpIrCommand] for IR
     * instead, and [password] is unused here.
     */
    fun openHttpVideoStream(path: String = "/slingbox"): StreamStart {
        log("Connecting to Slinger server stream ...")
        remotePaths = remotePathsFor(path)
        return connectAndParseAsfOverHttp(host, port, path)
    }

    /**
     * Shared helper for [openHttpVideoStream]: a plain HTTP/1.1 GET of
     * [path] from [targetHost]:[targetPort], then parses whatever comes
     * back (after the HTTP response headers) as a standard, unencrypted
     * ASF header -- the same format [parseStandardAsfPacket] already
     * handles for the untested 350/500/M1/M2 and 240 box types.
     */
    private fun connectAndParseAsfOverHttp(targetHost: String, targetPort: Int, path: String): StreamStart {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(targetHost, targetPort), 15_000)
        s.soTimeout = 20_000
        streamSocket = s
        val input = s.getInputStream()
        val request = "GET $path HTTP/1.1\r\nHost: $targetHost:$targetPort\r\nConnection: keep-alive\r\n\r\n"
        s.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
        s.getOutputStream().flush()
        skipHttpResponseHeaders(input)
        streamIn = input
        return readStandardAsfHeader(input, "Stream closed while consuming header")
    }

    /**
     * "Local file" mode: plays a previously-captured .asf file straight off
     * local storage/SAF instead of talking to a real box at all -- [input]
     * is expected to already be open (typically a SAF content Uri's
     * InputStream, opened by the caller via ContentResolver, since this
     * class otherwise has no Android Context/dependency at all) and
     * positioned at the very start of the file. The file's bytes are
     * assumed to already be a standard, unencrypted ASF stream -- the same
     * format [connectAndParseAsfOverHttp]/[parseStandardAsfPacket] already
     * handle for a Slinger server and for the untested 350/500/M1/M2 and
     * 240 box types -- which matches what a raw Slingbox capture (or an
     * ffmpeg-remuxed one) actually looks like on disk. No control channel
     * exists in this mode at all, same reasoning as the Slinger-server case
     * -- [host]/[port]/[password] are unused here, and IR sends/keepalive
     * just quietly no-op (see [sendCmd]'s own null-check on [controlOut]).
     */
    fun openLocalFileStream(input: InputStream): StreamStart {
        streamIn = input
        return readStandardAsfHeader(input, "File ended while reading header")
    }

    /**
     * Shared by [connectAndParseAsfOverHttp] and [openLocalFileStream]: finds
     * the ASF Data Object GUID in [input]'s first few KB, consumes exactly
     * up through it (leaving the stream position at the first Data Packet),
     * and computes the fixed per-packet size from the parsed header.
     */
    private fun readStandardAsfHeader(input: InputStream, eofMessage: String): StreamStart {
        // The real ASF Header Object is typically a few hundred bytes (582 in
        // one real capture); 8KB comfortably covers any realistic one.
        val peekSize = 8192
        val peekBuf = peek(input, peekSize)
        val dataObjIdx = indexOf(peekBuf, ASF_DATA_OBJECT_GUID)
        if (dataObjIdx < 0) {
            throw IllegalStateException("ASF Data Object GUID not found in first $peekSize bytes; unexpected stream format")
        }
        val headerLen = dataObjIdx + ASF_DATA_OBJECT_FIXED_SIZE
        val streamHeader = peekBuf.copyOfRange(0, headerLen)

        val consumed = readFullyStream(input, headerLen) ?: throw IllegalStateException(eofMessage)
        check(consumed.size == headerLen)

        val packetSize = AsfHeader.minDataPacketSize(streamHeader)
        log("Stream header is $headerLen bytes, packet size $packetSize bytes.")
        return StreamStart(streamHeader, packetSize)
    }

    /** Reads and discards an HTTP response's status line + headers, up to and
     *  including the blank line that ends them, leaving the stream positioned
     *  at the first byte of the body (here, the raw ASF header). */
    private fun skipHttpResponseHeaders(input: InputStream) {
        val target = byteArrayOf(13, 10, 13, 10) // \r\n\r\n
        var matched = 0
        while (matched < target.size) {
            val b = input.read()
            if (b < 0) throw IllegalStateException("Connection closed while reading HTTP response headers")
            matched = if (b.toByte() == target[matched]) matched + 1 else if (b.toByte() == target[0]) 1 else 0
        }
    }

    /**
     * "Slinger server" mode's IR path: a plain HTTP POST to the same server's
     * Flask-backed remote endpoint, which splits a comma-separated value
     * exactly like [value] already is (see sendIr's own doc) and sends each
     * as a real IR keypress server-side -- no client-side per-code delay
     * loop needed here unlike the direct-to-box macro path, the server
     * already paces that itself. The field name just needs to avoid a
     * handful of reserved ones the server treats specially (Digits, RCtest,
     * Restart, Channel); "key" isn't one of them.
     */
    fun sendHttpIrCommand(value: String): Boolean {
        return try {
            val paths = remotePaths
            for (path in paths) {
                val status = postIrCommand(path, value)
                if (status == 404) continue // not this box's address, see remotePathsFor()
                if (status !in 200..299) break
                remotePaths = listOf(path) // go straight there from now on
                return true
            }
            log("Slinger server refused the IR command (tried ${paths.joinToString()})")
            false
        } catch (e: Exception) {
            log("Slinger server IR POST failed: $e")
            false
        }
    }

    // See remotePathsFor(). Set when the stream is opened, narrowed down to the
    // one that works by the first IR command sent.
    @Volatile private var remotePaths = listOf("/Remote")

    /** Returns the HTTP status code, or -1 if there was no proper answer. */
    private fun postIrCommand(path: String, value: String): Int {
        Socket().use { s ->
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 10_000)
            s.soTimeout = 10_000
            val body = "key=" + java.net.URLEncoder.encode(value, "UTF-8")
            val bodyBytes = body.toByteArray(Charsets.US_ASCII)
            val request = "POST $path HTTP/1.1\r\n" +
                "Host: $host:$port\r\n" +
                "Content-Type: application/x-www-form-urlencoded\r\n" +
                "Content-Length: ${bodyBytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = s.getOutputStream()
            out.write(request.toByteArray(Charsets.US_ASCII))
            out.write(bodyBytes)
            out.flush()
            // Read to the end so the request completes cleanly server-side;
            // only the status line ("HTTP/1.1 200 OK") is of interest.
            val response = s.getInputStream().readBytes()
            val statusLine = String(response, 0, minOf(response.size, 64), Charsets.ISO_8859_1).lineSequence().first()
            return statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
        }
    }

    /** Peek [n] bytes without consuming them (Socket has no MSG_PEEK in java.net,
     *  so we read-and-buffer ourselves; the caller then re-consumes via readFully). */
    private fun peek(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r <= 0) break
            off += r
        }
        // Stash it so the subsequent "consume" read sees the same bytes again.
        pendingPeek = buf.copyOf(off)
        pendingPeekOffset = 0
        return pendingPeek!!
    }

    private var pendingPeek: ByteArray? = null
    private var pendingPeekOffset = 0

    /** readnbytes() port: blocking read of exactly n bytes, serving [pendingPeek] first. */
    private fun readFullyStream(input: InputStream, n: Int): ByteArray? {
        val out = ByteArray(n)
        var off = 0
        val pp = pendingPeek
        if (pp != null) {
            val avail = pp.size - pendingPeekOffset
            val take = minOf(avail, n)
            System.arraycopy(pp, pendingPeekOffset, out, 0, take)
            pendingPeekOffset += take
            off += take
            if (pendingPeekOffset >= pp.size) pendingPeek = null
        }
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r <= 0) return if (off == 0) null else out.copyOf(off)
            off += r
        }
        return out
    }

    /**
     * Reads and decrypts one Solo/ProHD stream packet. Returns the decrypted bytes
     * ready to append to the output, or null if the stream ended / the box signaled
     * a format restart (caller should stop and, if desired, reconnect).
     */
    fun readAndDecryptPacket(pksize: Int): ByteArray? {
        return try {
            val sIn = streamIn ?: return null
            val raw = readFullyStream(sIn, pksize) ?: return null
            if (raw.size < 16) return null // EOF mid-packet; not enough bytes for even the fixed packet header
            when (val r = processSoloMsg(raw, null)) {
                is SoloResult.Restart -> null
                is SoloResult.Data -> r.bytes
            }
        } catch (e: Exception) {
            if (!stopRequested) log("Error reading/processing stream packet: $e")
            null
        }
    }

    /**
     * One demuxed payload entry from a data packet's payload-parsing-info: which
     * ASF Stream Number it belongs to, whether it's flagged as a key frame, its
     * offset within the current Media Object (0 == start of a new frame), and the
     * (already-decrypted, where applicable) payload bytes.
     */
    data class StreamEntry(
        val streamNumber: Int,
        val keyFrame: Boolean,
        val mediaObjectOffset: Int,
        val payload: ByteArray,
        // Real presentation time in milliseconds, straight from the box's
        // own wire data -- the Solo path's "pktt" packet-header field, or
        // the standard ASF path's per-payload (falling back to packet-level
        // send time) Presentation Time field. -1 only if truly unavailable,
        // which shouldn't happen on either path in practice. A relative
        // clock (time since the box's own stream start, not wall-clock/
        // epoch), confirmed millisecond-accurate against a real capture --
        // see PlayerActivity.MediaPacer, which anchors pacing to it directly
        // instead of synthesizing timestamps from frame count.
        val packetTimeMs: Long = -1L
    )

    /**
     * Like [readAndDecryptPacket], but additionally invokes [onEntry] for every
     * payload-parsing-info entry found in the packet (not just the ones that
     * needed decryption), so a caller can demux by ASF Stream Number instead of
     * just getting back one flat blob. Returns false at genuine end of stream
     * (closed socket, short read, exception), and also when a Solo "format
     * restart" signal (see processSoloMsg) can't be recovered from on this
     * same connection -- the box emits that signal on its own whenever it has
     * to actually restart its encoder mid-session (e.g. a resolution change,
     * confirmed in practice; bitrate/framerate/etc. apply without one). This
     * used to be tolerated in place unconditionally (true, keep reading, no
     * further action) -- confirmed in practice instead (a stuck black screen,
     * key frame never arriving) that the marker isn't a harmless, self-
     * contained event: it almost certainly isn't padded to a full pksize-byte
     * packet like ordinary data is, so a plain pksize-aligned read left every
     * read after it permanently misaligned with real packet boundaries. Now
     * [onFormatRestart] fires first so the caller can reset its own decoder
     * state, then [resyncToNextAsfBoundary] tries to search forward on this
     * same socket for the box's own next ASF header (it most likely just
     * resent one in-band, same as it did at session start) and realign
     * without any reconnect at all; only if that search comes up empty does
     * this fall back to returning false, which routes through the same
     * "please reconnect" path a genuine disconnect already does -- see
     * PlayerActivity's own reuseClient path for why that's cheap, and
     * openStream()'s own GUID search for why it fixes the misalignment this
     * needs, same as the inline search just attempted. The box can also go
     * quiet on video alone without any restart signal at all
     * (e.g. the source device powered off via IR) while audio keeps flowing
     * normally -- that's not handled here, since it's not actually a stream
     * problem; see PlayerActivity's own "No video" test-card logic.
     *
     * [solo] selects which wire protocol to parse: Solo/ProHD boxes packetize
     * and TEA-encrypt the stream (processSoloMsg); other models (Classic, 350,
     * 500, ...) send a standard, unencrypted ASF Data Packet per the published
     * ASF spec -- confirmed from the reference server itself, whose non-Solo
     * branch does nothing to the raw bytes at all before forwarding them. See
     * [parseStandardAsfPacket].
     */
    fun readAndDemuxPacket(
        pksize: Int,
        solo: Boolean,
        // Invoked (on this same call, before the realignment attempt below)
        // whenever this packet turned out to be the Solo wire protocol's
        // own in-band "format restart" marker, or a later packet that
        // looked like the stream had gone misaligned following one (see
        // processSoloMsg's own SoloResult.Restart, and its own comment on
        // the length<0 check for why the two get treated the same way).
        // Lets the caller reset its own decoder state first.
        onFormatRestart: () -> Unit = {},
        // Fired right after a successful resyncToNextAsfBoundary(), with
        // the box's own freshly-found ASF Header Object bytes -- the
        // caller can feed this straight to AsfHeader.parse() to pick up
        // the new resolution (this is the box's own real new Stream
        // Properties Object, not a guess), something nothing previously
        // did: vWidth/vHeight used to stay frozen at whatever the
        // session's very first connection reported, even though this
        // event is specifically how the box signals a mid-session
        // resolution change. Also doubles as the "how often does this
        // actually happen" signal the two onAsfResync* callbacks exist
        // for in the first place.
        onAsfResyncFound: (ByteArray) -> Unit = {},
        // Fired instead of the above when no boundary turned up within
        // resyncToNextAsfBoundary()'s own search limit -- i.e. right
        // before this call falls back to returning false (reconnect).
        onAsfResyncFailed: () -> Unit = {},
        onEntry: (StreamEntry) -> Unit
    ): Boolean {
        return try {
            val sIn = streamIn ?: return false
            val raw = readFullyStream(sIn, pksize) ?: return false
            if (raw.size < 16) return false
            if (solo) {
                if (processSoloMsg(raw, onEntry) is SoloResult.Restart) {
                    // Any straddling-16-byte-block TEA carry from before this
                    // event belongs to data now being discarded, not to
                    // whatever real packet comes next (inline-resynced or
                    // picked up fresh after a reconnect) -- drop it so a
                    // later entry's decrypt can't be fed stale bytes.
                    resetDecryptCarry()
                    onFormatRestart()
                    val header = resyncToNextAsfBoundary(sIn, raw)
                    if (header != null) {
                        // Realigned on this same connection -- see
                        // resyncToNextAsfBoundary's own comment. No entries
                        // from this call (the restart packet carried none
                        // worth keeping), but the stream is healthy again,
                        // so the caller should just keep reading normally.
                        onAsfResyncFound(header)
                        true
                    } else {
                        // No boundary turned up nearby -- fall back to the
                        // same "stream ended, please reconnect" path a
                        // genuine socket close already takes, which (via
                        // PlayerActivity's own reuseClient path) tries just
                        // closeStream()+openStream() again first, cheaply.
                        onAsfResyncFailed()
                        false
                    }
                } else {
                    true
                }
            } else {
                parseStandardAsfPacket(raw, onEntry)
                true
            }
        } catch (e: Exception) {
            if (!stopRequested) log("Error reading/processing stream packet: $e")
            streamTimedOut = e is java.net.SocketTimeoutException
            false
        }
    }

    /**
     * Max extra bytes to read straight from the socket, beyond the ordinary
     * pksize-byte packet that just revealed a Solo "format restart" (see
     * processSoloMsg's SoloResult.Restart), while searching inline for the
     * box's own ASF Data Object GUID -- the exact same boundary openStream()
     * finds on first connect. A real ASF header has come in at a few hundred
     * bytes in every capture seen so far (readStandardAsfHeader's own comment
     * notes 582 in one); this is a deliberately generous multiple of that,
     * not a measured limit.
     */
    private val INLINE_RESYNC_SEARCH_LIMIT = 65536

    /**
     * Tries to recover real packet alignment on the *same* socket after a
     * Solo "format restart" event, instead of closing and reopening the
     * stream. The theory this tests: the box keeps the connection open and
     * the restart marker is genuinely in-band -- immediately followed by a
     * fresh ASF header, which (like any ASF header) ends in the same ASF
     * Data Object GUID openStream() already searches for on first connect.
     * If that GUID turns up nearby, this skips straight past the box's own
     * new header and leaves the stream realigned for ordinary pksize reads
     * to resume -- no socket churn, no control-channel round trip.
     *
     * [raw] is the pksize-byte buffer that just triggered the restart
     * (already consumed from the socket). Returns the box's own fresh ASF
     * Header Object bytes (everything from the start of [raw] up to and
     * including the Data Object's own fixed fields -- the same shape
     * [openStream]'s own `streamHeader` is, so [AsfHeader.parse] can read
     * it directly) if a boundary was found; any bytes past it that were
     * already read get stashed via [pendingPeek] (same mechanism [peek]
     * uses) so the next ordinary [readFullyStream] call picks them up
     * first, rather than being lost. Returns null if no boundary turned up
     * within [INLINE_RESYNC_SEARCH_LIMIT] extra bytes, in which case the
     * caller falls back to closing and reopening the stream, same as
     * before this existed.
     *
     * Accumulates every byte read into [buf] wholesale, rather than
     * trimming it back to a GUID-sized sliding window between chunks the
     * way this used to (back when the only thing this needed to return was
     * whether a match was found at all): a header spanning more than one
     * 4096-byte read chunk would otherwise have its own earlier bytes
     * already discarded by the time the match (at the very end of the
     * header) is found, with no way to reconstruct the bytes this now
     * needs to hand back. The whole accumulated buffer is bounded by
     * [INLINE_RESYNC_SEARCH_LIMIT] either way, so keeping all of it instead
     * of trimming costs nothing that matters here.
     */
    private fun resyncToNextAsfBoundary(sIn: InputStream, raw: ByteArray): ByteArray? {
        var buf = raw
        var searchedExtra = 0
        while (true) {
            val idx = indexOf(buf, ASF_DATA_OBJECT_GUID)
            if (idx >= 0) {
                val headerLen = idx + ASF_DATA_OBJECT_FIXED_SIZE
                val header: ByteArray
                if (headerLen > buf.size) {
                    // Found right at the tail -- read the few remaining
                    // bytes of the Data Object's own fixed fields so the
                    // socket position itself ends up exactly at headerLen,
                    // same as openStream()'s own "consume" step.
                    val tail = readFullyStream(sIn, headerLen - buf.size) ?: return null
                    header = buf + tail
                } else {
                    header = buf.copyOfRange(0, headerLen)
                    val leftover = buf.copyOfRange(headerLen, buf.size)
                    if (leftover.isNotEmpty()) {
                        pendingPeek = leftover
                        pendingPeekOffset = 0
                    }
                }
                log("Found ASF boundary inline after format restart; resuming on the same connection.")
                return header
            }
            if (searchedExtra >= INLINE_RESYNC_SEARCH_LIMIT) return null
            val chunkSize = minOf(4096, INLINE_RESYNC_SEARCH_LIMIT - searchedExtra)
            val more = readFullyStream(sIn, chunkSize) ?: return null
            searchedExtra += more.size
            buf += more
        }
    }

    /**
     * Parses one raw ASF Data Packet -- already plaintext for non-Solo boxes,
     * per the reference server's own handling -- into its payload entries, per
     * the published ASF specification's Data Packet layout. Verified bit-for-
     * bit against ffmpeg's own asfdec_f.c (asf_get_packet()/
     * asf_read_frame_header()) rather than from memory, since getting this
     * wrong silently would be exactly the class of bug the Solo/ProHD path
     * took this whole project to track down. Still genuinely best-effort: no
     * real non-Solo capture exists to test against, so this logs the parsed
     * header fields for every packet (tag "SlingboxAsfStd") to make any future
     * mismatch quick to diagnose against a real capture.
     *
     * Handles the common case (no declared Payload Extension System fields,
     * i.e. replicated-data size exactly 8: 4-byte Media Object Size + 4-byte
     * Presentation Time) and the "compact, no timing" case (replicated-data
     * size 0 or 1). Anything else for a given payload is skipped with a
     * warning rather than guessed at.
     */
    private fun parseStandardAsfPacket(raw: ByteArray, onEntry: (StreamEntry) -> Unit) {
        var pos = 0
        fun u8(): Int {
            val v = raw[pos].toInt() and 0xFF
            pos++
            return v
        }
        fun u32(): Long {
            val v = (raw[pos].toLong() and 0xFF) or
                ((raw[pos + 1].toLong() and 0xFF) shl 8) or
                ((raw[pos + 2].toLong() and 0xFF) shl 16) or
                ((raw[pos + 3].toLong() and 0xFF) shl 24)
            pos += 4
            return v
        }
        // ffmpeg's DO_2BITS: a 2-bit length-type code selects how many bytes
        // the field occupies (0=absent/default, 1=byte, 2=word, 3=dword).
        fun readByLengthType(code: Int, default: Long): Long {
            return when (code and 3) {
                1 -> u8().toLong()
                2 -> {
                    val v = (raw[pos].toLong() and 0xFF) or ((raw[pos + 1].toLong() and 0xFF) shl 8)
                    pos += 2
                    v
                }
                3 -> u32()
                else -> default
            }
        }

        val ecFlags = u8()
        val packetFlags: Int
        if (ecFlags and 0x80 != 0) {
            // Standard error-correction data is exactly 2 bytes (normally both
            // zero); (ecFlags and 0x0F) is its declared total length, which can
            // in principle exceed 2 -- skip whatever's left after those 2.
            if (ecFlags and 0x60 == 0) {
                pos += 2
                val ecdLen = ecFlags and 0x0F
                if (ecdLen > 2) pos += (ecdLen - 2)
            }
            packetFlags = u8()
        } else {
            packetFlags = ecFlags
        }
        val packetProperty = u8()

        val packetLength = readByLengthType(packetFlags ushr 5, raw.size.toLong())
        readByLengthType(packetFlags ushr 1, 0) // sequence -- present in the stream, but unused
        val padSize = readByLengthType(packetFlags ushr 3, 0)

        if (packetLength != raw.size.toLong()) {
            log("ASF packet length field ($packetLength) doesn't match actual packet size (${raw.size}) -- parse may be misaligned")
        }

        val sendTimeMs = u32() // packet-level fallback when a segment has no presentation time of its own
        pos += 2 // duration

        val multiplePayloads = (packetFlags and 0x01) != 0
        var segSizeType = 0
        val numSegments = if (multiplePayloads) {
            segSizeType = u8()
            segSizeType and 0x3F
        } else {
            1
        }

        android.util.Log.d(
            "SlingboxAsfStd",
            "packet: ecFlags=0x%02x packetFlags=0x%02x packetProperty=0x%02x packetLength=%d padSize=%d multi=%b segments=%d"
                .format(ecFlags, packetFlags, packetProperty, packetLength, padSize, multiplePayloads, numSegments)
        )

        for (seg in 0 until numSegments) {
            if (pos >= raw.size) break
            val streamByte = u8()
            val keyFrame = (streamByte and 0x80) != 0
            val streamNumber = streamByte and 0x7F

            readByLengthType(packetProperty ushr 4, 0) // media object number -- unused
            val fragOffset = readByLengthType(packetProperty ushr 2, 0)
            val replicSize = readByLengthType(packetProperty, 0)

            // Real per-frame presentation time (ms), straight from the box --
            // falls back to the packet-level send time when a segment's own
            // replicated data doesn't carry one (the compact/no-timing
            // cases), rather than leaving timing unknown for those.
            var entryTimeMs = sendTimeMs
            when {
                replicSize >= 8 -> {
                    pos += 4 // media object size (total frame size)
                    entryTimeMs = u32() // presentation time
                    val extra = (replicSize - 8).toInt()
                    if (extra > 0) pos += extra // payload extension system fields -- not needed, skipped opaque
                }
                replicSize.toInt() == 1 -> pos += 1 // packet_time_delta (compact multi-packet timing)
                replicSize.toInt() != 0 -> {
                    android.util.Log.w("SlingboxAsfStd", "segment $seg: unexpected replicated-data size $replicSize, skipping rest of packet")
                    return
                }
            }

            val fragSize = if (multiplePayloads) {
                readByLengthType(segSizeType ushr 6, 0).toInt()
            } else {
                (raw.size - padSize.toInt()) - pos
            }
            if (fragSize <= 0 || pos + fragSize > raw.size) {
                android.util.Log.w("SlingboxAsfStd", "segment $seg: invalid fragSize=$fragSize at pos=$pos (packet size ${raw.size}), stopping")
                return
            }
            android.util.Log.d(
                "SlingboxAsfStd",
                "  segment $seg: stream=$streamNumber keyFrame=$keyFrame fragOffset=$fragOffset replicSize=$replicSize fragSize=$fragSize"
            )
            onEntry(StreamEntry(streamNumber, keyFrame, fragOffset.toInt(), raw.copyOfRange(pos, pos + fragSize), entryTimeMs))
            pos += fragSize
        }
    }

    sealed class SoloResult {
        object Restart : SoloResult()
        data class Data(val bytes: ByteArray) : SoloResult()
    }

    /**
     * Port of process_solo_msg from slingbox_server.py. Parses the ASF data packet's
     * payload-parsing-info entries to find the (sn==0x82 or sn&63==1) video/audio
     * segments, TEA-decrypts them in 16-byte-aligned chunks, and carries any
     * sub-16-byte remainder (dco/bco/bts/tbd) across calls -- exactly like the
     * Python version's nonlocal state.
     */
    private fun processSoloMsg(msgIn: ByteArray, onEntry: ((StreamEntry) -> Unit)?): SoloResult {
        val msg = msgIn.copyOf()
        val bb = ByteBuffer.wrap(msg)

        bb.order(ByteOrder.BIG_ENDIAN)
        val pmode = bb.getInt(0)
        bb.order(ByteOrder.LITTLE_ENDIAN)

        val pad = bb.getInt(5)
        // Real per-frame presentation time (ms), straight from the box --
        // see StreamEntry.packetTimeMs. Packet-level (shared by every entry
        // this message carries), same as the standard ASF path's send time.
        val pktt = bb.getInt(9).toLong() and 0xFFFFFFFFL
        var pcnt = msg[15].toInt() and 0xFF

        if ((pmode and -2) != RESTART_PMODE) {
            if (indexOf(msg, SLINGBOX_MAGIC_UTF16LE) >= 0) {
                // Tested disabling this (treating the packet as ordinary
                // data instead) on the theory that it might be an artifact
                // of slingbox_server.py's own behavior rather than
                // something the real box does -- confirmed instead, via a
                // real crash, that this packet genuinely isn't laid out as
                // an ordinary data packet at all: pad/pktt/pcnt (the normal
                // header fields) read as garbage when this marker is
                // present, which fed a nonsense `length` into
                // ByteArray.copyOfRange and threw
                // (IllegalArgumentException: "31 > -968685223", i.e.
                // off=31 > a wildly negative off+length from length =
                // 2970 - pad with pad itself garbage). Whatever the exact
                // cause really is, this packet needs to be skipped, not
                // parsed as entries -- restored.
                log("Input video format changed, stream restarted.")
                return SoloResult.Restart
            }
        }

        var off = 16
        if (pmode == RESTART_PMODE) {
            off = 15
            pcnt = 1
        }

        // Diagnostic only (see its own check just after the loop): the end
        // position (off+length) of whichever gated entry most recently
        // computed `bts`. The carry capture below assumes msg's own
        // physical tail is exactly that entry's own trailing bytes, which
        // is only true if that entry was also the last one processed in
        // this packet -- i.e. nothing (gated or not) followed it. Packets
        // are already known to interleave audio/video entries (see
        // pendingTailStreamNumber's own comment -- that's an intentional,
        // already-handled case, not what this is checking), but nothing
        // currently confirms a *non*-gated entry can't trail the last
        // gated one, which this specific capture has no way to handle
        // correctly if it happens.
        var lastGatedEntryEnd = -1
        var p = 0
        while (p < (pcnt and 63)) {
            if (off > 2983) break
            if (off + 17 > msg.size) break
            val sn = msg[off].toInt() and 0xFF
            val objoff = bb.getInt(off + 2)
            val objsiz = bb.getInt(off + 7)
            var length = bb.getShort(off + 15).toInt() and 0xFFFF
            off += 17
            if ((pmode and 1) == 0) {
                off -= 2
                length = 2970 - pad
            }
            // emitEntry()/emitGatedEntry() below only ever guard against
            // `off + length` exceeding msg.size -- never against `length`
            // itself being negative, which a garbage `pad` (length = 2970
            // - pad, just above) can produce. A negative length slips
            // straight past that guard (it only ever shrinks off+length,
            // often into negative territory itself) and reaches
            // msg.copyOfRange(off, off + length) with off > off + length,
            // which throws IllegalArgumentException("$off > ${off +
            // length}") -- confirmed in practice (twice, logcat8.txt and a
            // later capture) as "31 > -968685223"/"31 > -977966727" at this
            // exact call, each time shortly after a Solo "format restart"
            // marker (see the indexOf(msg, SLINGBOX_MAGIC_UTF16LE) check
            // above) -- but on a *different*, later packet, not the marker
            // packet itself.
            //
            // That gap between the two is the real story: the marker
            // message is most likely in-band and NOT padded out to a full
            // pksize-byte packet the way ordinary data packets are, so
            // readFullyStream's own "always read exactly pksize bytes"
            // framing has no way to know it should read something shorter
            // here. Once that happens, every read after it is misaligned
            // by however many bytes short the marker actually was -- not
            // just the next one, *permanently*, until something finds a
            // genuine packet boundary again. A garbage length here is just
            // whichever misaligned read happened to produce numbers
            // extreme enough to trip this check; merely dropping the rest
            // of *this* packet and continuing (confirmed in practice: key
            // frame never arrives afterward, stuck on a black screen)
            // leaves every later read exactly as misaligned as before,
            // since nothing about that recovers real alignment. Escalating
            // to SoloResult.Restart here -- same as the explicit marker
            // case -- hands this back to readAndDemuxPacket, which now
            // tries resyncToNextAsfBoundary() first (search forward on
            // this same socket for the box's own next ASF header) rather
            // than this function guessing at one with no idea what the
            // in-band message's own true framing even is; only if that
            // search comes up empty does it fall back to closing and
            // reopening the stream so openStream() re-finds a boundary
            // the same way it does on first connect. See
            // readAndDemuxPacket's own comment for the full picture.
            if (length < 0 || off + length > msg.size) {
                android.util.Log.w(
                    "SlingboxSolo",
                    "entry at off=$off has invalid length=$length (pad=$pad, msg.size=${msg.size}); likely misaligned, requesting stream resync"
                )
                return SoloResult.Restart
            }
            fun emitEntry() {
                if (onEntry != null && off + length <= msg.size) {
                    // Stream Number is the LOW 6 BITS of sn here (matching the exact
                    // `sn & 63` mask the decrypt-gate condition below uses), not the
                    // low 7 bits a generic ASF payload-header flags byte would use --
                    // confirmed necessary: video continuation fragments apparently
                    // carry a 2-bit prefix (not 1-bit), so a 7-bit mask misrouted them
                    // and dropped them from the video stream, corrupting frames after
                    // the first fragment. keyFrame mirrors the exact sn==0x82 case the
                    // decrypt logic treats as "start of a video key frame" below,
                    // rather than guessing at a generic single top bit.
                    onEntry(StreamEntry(sn and 0x3F, sn == 0x82, objoff, msg.copyOfRange(off, off + length), pktt))
                }
            }

            // Like emitEntry(), but for a gated (decrypt-worthy) entry whose last
            // `tailLen` bytes haven't actually been decrypted yet at this point --
            // they're carried forward (dco/bco) and only resolved once the *next*
            // gated entry's decrypt runs. Emitting the full `length` here (as
            // emitEntry() does) was handing the live demuxer up to 15 bytes of raw
            // TEA ciphertext per fragment, scattered through every multi-fragment
            // frame -- confirmed via logcat (demux_log.txt) to be the actual source
            // of the keyframe corruption: carry-over math itself was correct, but it
            // only ever fed the *flat* decrypted blob (dco+msg), never back into the
            // per-entry payload already handed to onEntry for that fragment.
            fun emitGatedEntry(tailLen: Int) {
                if (onEntry == null || off + length > msg.size) return
                onEntry(StreamEntry(sn and 0x3F, sn == 0x82, objoff, msg.copyOfRange(off, off + length - tailLen), pktt))
            }

            // Emits a previously-held-back trailing remainder, now resolved by this
            // entry's own decrypt call, as a continuation (non-zero mediaObjectOffset)
            // of whichever stream it actually belongs to -- which may differ from the
            // current entry's own stream if packets interleave video and audio.
            fun emitResolvedTail(resolved: ByteArray) {
                if (onEntry == null || resolved.isEmpty() || pendingTailStreamNumber < 0) return
                onEntry(StreamEntry(pendingTailStreamNumber, false, 1, resolved, pktt))
            }

            if (sn == 0x82 || (sn and 63) == 1) {
                if (objoff == 0) tbd = objsiz and -16
                bts = (bco + length) and 15
                lastGatedEntryEnd = off + length
                val cbd = (bco + length) and -16
                var resolvedTail: ByteArray? = null
                if (cbd != 0) {
                    if (bco != 0) {
                        val avail = off + (cbd - bco)
                        if (avail > msg.size) {
                            emitEntry()
                            break
                        }
                        val merged = dco + msg.copyOfRange(off, avail)
                        val buf = SlingboxCrypto.decrypt(merged, skey)
                        dco = buf.copyOfRange(0, bco)
                        resolvedTail = dco
                        System.arraycopy(buf, bco, msg, off, cbd - bco)
                    } else {
                        if (off + cbd > msg.size) {
                            emitEntry()
                            break
                        }
                        val slice = msg.copyOfRange(off, off + cbd)
                        val buf = SlingboxCrypto.decrypt(slice, skey)
                        System.arraycopy(buf, 0, msg, off, cbd)
                    }
                    bco = 0
                }
                tbd -= cbd
                if (tbd == 0) bts = 0
                // IMPORTANT: this entry must be handed to onEntry before the
                // sn==0x82/objoff==0 break below -- that break fires exactly on the
                // entry marking the start of a video key frame, and a caller doing
                // live demuxing (PlayerActivity) needs to see that entry to ever
                // start feeding video at all. Emitting it only outside this if-block
                // (after a possible break) meant it never arrived.
                resolvedTail?.let { emitResolvedTail(it) }
                emitGatedEntry(bts)
                pendingTailStreamNumber = sn and 0x3F
                if (sn == 0x82 && objoff == 0) break
            } else {
                emitEntry()
            }
            off += length
            p++
        }

        // See lastGatedEntryEnd's own comment. bts > 0 means the capture
        // just below is about to assume msg's own tail is that entry's
        // trailing bytes -- true only if lastGatedEntryEnd == msg.size,
        // i.e. nothing else was processed after it. A mismatch here would
        // mean the next packet's carry gets resolved against bytes that
        // never belonged to the entry that actually produced them --
        // garbled (not necessarily duplicated) audio/video right at that
        // boundary, worth confirming or ruling out directly before trying
        // to fix anything here.
        if (bts > 0 && lastGatedEntryEnd in 0 until msg.size) {
            android.util.Log.w(
                "SlingboxSolo",
                "carry capture mismatch: lastGatedEntryEnd=$lastGatedEntryEnd but msg.size=${msg.size} (bts=$bts); trailing bytes may be wrong"
            )
        }

        var result = dco + msg
        bco = bts
        dco = if (bco > 0) {
            val tail = result.copyOfRange(result.size - bts, result.size)
            result = result.copyOfRange(0, result.size - bts)
            tail
        } else {
            ByteArray(0)
        }
        return SoloResult.Data(result)
    }
}

// 0x82000018 exceeds Int range as a bare positive literal; go through UInt to get
// the exact bit pattern unambiguously.
private val RESTART_PMODE = 0x82000018u.toInt()
