package app.retro.slingeur

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.PriorityBlockingQueue

/**
 * Real-time low-latency player: logs into the Slingbox, then demuxes the
 * decrypted ASF data packets by Stream Number and feeds H.264 Annex-B frames /
 * raw AAC frames straight into MediaCodec -- no MediaExtractor, no container
 * remux, no ExoPlayer. Both audio and video normally pace through one shared
 * queue against the box's own real timestamps (see [MediaPacer]), so the
 * deliberate buffer cushion delays both streams by exactly the same amount and
 * can never itself skew them apart.
 *
 * The AAC config is synthesized from the header's real sample-rate/channel
 * fields rather than read from the box's own WAVEFORMATEX extra data. See
 * AsfHeader.kt for why.
 *
 * Tapping the video toggles the on-screen remote and top bar and, unless
 * "Controlling mode" is Never, starts or extends control mode, which includes
 * a resync -- see [PlayerActivity.enterOrExtendControlMode] and doResync()
 * inside runSession(). While zoomed in, a double tap resets the zoom.
 */
class PlayerActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var videoContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var noVideoImage: ImageView
    @Volatile private var firstVideoFrameRendered = false
    // Raw wire bytes read so far this session; debugTick samples the delta
    // between ticks to compute an instantaneous rate for the debug line.
    @Volatile private var bytesReceivedTotal = 0L
    private var lastRateSampleAt = 0L
    private var lastRateSampleBytes = 0L
    private var lastDisplayedRateKbps = 0.0
    // Same "count, sample once a second" pattern as bytesReceivedTotal/
    // lastDisplayedRateKbps just above, but measuring what's actually
    // arriving rather than what the box was asked for (SET_VIDEO_PARAMETERS'
    // own FrameRate/AudioBitRate) -- see their own increment sites for why
    // each is counted where it is.
    @Volatile private var videoFramesReceivedTotal = 0L
    private var lastRateSampleVideoFrames = 0L
    private var lastDisplayedVideoFps = 0.0
    @Volatile private var audioBytesReceivedTotal = 0L
    private var lastRateSampleAudioBytes = 0L
    private var lastDisplayedAudioRateKbps = 0.0
    // The latest message status() was given -- statusView itself now also
    // carries the live resolution/backlog/rate stats appended on each
    // debugTick, so this is kept separately rather than reading it back out
    // of statusView.text (which would include that suffix too).
    private var lastStatusMessage = ""
    private lateinit var statusView: TextView
    private lateinit var debugOverlay: android.view.View
    private lateinit var debugInfoView: TextView
    private lateinit var settingsButton: Button
    private lateinit var aspectButton: Button
    private lateinit var reloginButton: Button
    private lateinit var quitButton: Button
    private lateinit var irFlashView: TextView
    private lateinit var controlModeIndicatorView: View
    private lateinit var clockView: TextView
    private lateinit var brightnessFeedbackView: TextView
    private var irFlashHideRunnable: Runnable? = null
    private var brightnessFeedbackHideRunnable: Runnable? = null
    private lateinit var irGrid: android.view.View
    private lateinit var irGridContent: android.view.View
    private lateinit var customButton: Button
    private lateinit var customGrid: android.widget.GridLayout
    private lateinit var rootFrame: android.view.View

    @Volatile private var running = false
    private var client: SlingboxClient? = null
    @Volatile private var playThread: Thread? = null
    // Set once the current runSession() call has a stream and working codecs,
    // see startPlayback()'s own retry handling.
    @Volatile private var sessionEstablished = false
    // True from losing an established session until the next one is up, so
    // that one can announce itself as "Reconnected".
    @Volatile private var reconnecting = false
    // The video codec that reported a fatal error through onError(), if any.
    // Checked by the session's main loop, which reopens the stream for it
    // (see there). Holds the instance rather than a flag, so an error from a
    // codec that has been replaced since is simply ignored.
    @Volatile private var failedVideoCodec: MediaCodec? = null
    // Catches a video codec that hangs without reporting anything: how many
    // frames went to it since it last returned one, and when the first of
    // those did. Counting frames, not just time, means a missing video signal
    // (nothing to decode) is never mistaken for a hang.
    private val videoFramesSinceOutput = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var firstUnansweredVideoFrameAtMs = 0L
    // How many times in a row the stream was reopened because of either of
    // these, and when the last time was, so that a decoder that never works
    // doesn't keep the stream restarting forever.
    @Volatile private var videoErrorRestarts = 0
    @Volatile private var lastVideoErrorAtMs = 0L
    private var keepAliveThread: Thread? = null

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var videoPump: CodecInputPump? = null
    private var audioPump: CodecInputPump? = null
    private var mediaPacer: MediaPacer? = null
    // Separate HandlerThreads for video vs audio MediaCodec callbacks -- AudioTrack.write()
    // in the audio output callback blocks when the hardware buffer is full, and sharing one
    // thread meant that could stall video's onInputBufferAvailable/onOutputBufferAvailable
    // callbacks too. That's a plausible cause of decode corruption that scales with frame
    // size/resolution (bigger video frames = more callback work = more chances to collide
    // with an audio stall) and is completely unaffected by MediaPacer's on/off state, which
    // matches it being ruled out as a factor.
    private var videoCodecThread: HandlerThread? = null
    private var videoCodecHandler: Handler? = null
    private var audioCodecThread: HandlerThread? = null
    private var audioCodecHandler: Handler? = null

    // Set right before launching Settings, cleared once fully resumed --
    // tells onPause()/surfaceDestroyed() to keep the session alive across
    // it instead of tearing the whole thing down (logout/reconnect), and
    // onActivityResult()/surfaceCreated() to resume in place instead of
    // reconnecting from scratch. See videoResumeMode below for how the
    // actual resume happens, on the session's own thread rather than this
    // (the main) one.
    // @Volatile: written on the main thread, also read by runSession().
    @Volatile private var settingsPending = false
    // Set from the Settings button's own click listener (and the Menu/
    // Settings long-press paths, which route through it), before
    // SettingsActivity is even started -- tells the session thread to stop
    // and release the video decoder right away, same as
    // pauseVideoForSettings() always did, just proactively instead of
    // reactively. Added after confirming (via logcat) that reacting in
    // surfaceDestroyed() isn't early enough on at least one real device:
    // its hardware decoder spontaneously corrupted itself (badly enough to
    // need a full reboot) within single-digit milliseconds of Android
    // abandoning the SurfaceView's BufferQueue, with no app-level call
    // involved at that exact moment -- there's no way to react fast enough
    // to that after the fact, only before. The actual stop()/release()
    // still only ever runs on the session thread (see
    // pauseVideoForSettings(), checked once per demux-loop iteration, same
    // discipline as everywhere else touching these fields); the click
    // listener just waits briefly on videoTeardownLatch for confirmation
    // before actually launching SettingsActivity, so Android can't abandon
    // the surface while the decoder's still configured against it.
    @Volatile private var videoTeardownRequested = false
    // Counted down once pauseVideoForSettings() (triggered by
    // videoTeardownRequested above) actually finishes. A fresh one is
    // created for each request (see the click listener) rather than
    // reused, so a slow or stuck previous wait can't affect a later one.
    @Volatile private var videoTeardownLatch: java.util.concurrent.CountDownLatch? = null
    // Set synchronously, on the main thread, the instant surfaceDestroyed()
    // fires -- now mostly a backstop for whenever videoTeardownRequested's
    // own wait (see its own comment) times out before the session thread
    // actually gets to it (a quiet connection with nothing currently
    // arriving could leave it blocked in a socket read a little longer);
    // the decoder is normally already stopped and released by the time
    // this fires at all. Still worth keeping regardless: the video codec's
    // own callback thread (videoCodecHandler, a different thread again)
    // could otherwise still fire onOutputBufferAvailable for a frame that
    // was already mid-decode, and that callback calling
    // releaseOutputBuffer(index, true) against an already-torn-down
    // surface is exactly the kind of thing that corrupted a real device's
    // hardware decoder badly enough to need a full reboot (confirmed via
    // logcat). onOutputBufferAvailable checks this and releases with
    // render=false instead whenever it's set, which never touches the
    // BufferQueue at all and so can't race it.
    //
    // Deliberately NOT cleared back in onPlayerSurfaceAvailable() the same
    // synchronous way it's set -- clearing it has to wait until video is
    // actually reattached to (or recreated against) the new surface, which
    // only happens later, on the session thread (resumeVideoForSettings()/
    // runSession()'s own per-session reset) -- see those for where this
    // actually gets cleared, and onPlayerSurfaceAvailable()'s own comment
    // for why clearing it that early would reopen the same race.
    @Volatile private var videoSurfaceGone = false
    // Likewise for resuming -- NONE means no resume pending, otherwise
    // which of the two strategies to use. See runSession's
    // resumeVideoForSettings() for what each one actually does.
    @Volatile private var videoResumeMode = VideoResumeMode.NONE
    // What onActivityResult() decided videoResumeMode should become. Main
    // thread only, and handed to the session thread only once the surface is
    // back (see onPlayerSurfaceAvailable()): publishing it right away used to
    // make the session thread resume twice, the first time against the
    // already released surface.
    private var settingsResumeMode = VideoResumeMode.FAST
    // SPS/PPS extracted from the most recently started key frame, cached so
    // a FAST Settings-resume can restart the decoder immediately without
    // waiting for a fresh one from the wire -- see
    // initVideoCodecFromFirstFrame and resumeVideoForSettings. Only ever
    // touched on the session's own thread.
    @Volatile private var cachedSps: ByteArray? = null
    @Volatile private var cachedPps: ByteArray? = null
    // The most recent key frame's own slice data (SPS/PPS already stripped,
    // same form as handleCompleteVideoFrame's own "toSend"), refreshed on
    // every key frame seen during normal playback -- unlike cachedSps/
    // cachedPps above, which are only set when the codec is cold-started. Fed to
    // the decoder immediately on a FAST Settings-resume, right after the
    // CSD, so it has an actual, self-contained reference picture to decode
    // against from the very first delta frame onward, instead of the
    // "whatever arrives next, with no reference at all" gap that otherwise
    // exists until the next real key frame arrives over the wire. The user's
    // own idea (confirmed worth trying after logcat50/51/52.txt's "no
    // reference -> zero output for 11 real seconds" finding on one device):
    // showing a real, if briefly stale, picture beats a black/grey/green
    // screen, and giving even a cheap/quirky hardware decoder a genuine
    // reference from the start is more likely to avoid whatever's making it
    // refuse to produce output at all for an unreferenced delta frame.
    @Volatile private var cachedKeyFrameBytes: ByteArray? = null
    // The box-affecting stream parameters as they were the last time
    // SET_VIDEO_PARAMETERS was actually sent for this session -- compared
    // against the active box after Settings closes to decide whether
    // anything stream-affecting actually changed (see onActivityResult).
    // Written on the session's own thread, read on the main thread, hence
    // @Volatile.
    @Volatile private var activeResolution = -1
    @Volatile private var activeFrameRate = -1
    @Volatile private var activeVideoBandwidth = -1
    @Volatile private var activeVideoSmoothness = -1
    @Volatile private var activeIframeRate = -1
    @Volatile private var activeAudioBitRate = -1
    // Buffer size (bufferFrames) is a purely local/global setting, never
    // sent to the box at all -- unlike the fields just above, it was never
    // part of onActivityResult's "did anything stream-affecting change"
    // check, so a buffer-size-only change used to go completely unnoticed
    // until the next full reconnect (MediaPacer's own cushionUs is set
    // once at construction and never revisited otherwise). Tracked here
    // the same way so resumeVideoForSettings() can detect and apply a
    // change live, independent of whatever that other check decides.
    @Volatile private var activeBufferFrames = -1
    // Same story as activeBufferFrames just above, for "Controlling mode"
    // -- also local-only, also never part of the stream-affecting check,
    // and submitVideoFrame/submitAudioFrame/doResync() used to read the
    // session-start Snapshot's own s.pacingEnabled directly (frozen for
    // the whole session, same gap bufferFrames had) rather than this, back
    // when this was a plain on/off "Pace video to real time" setting.
    // Derived from activeControllingMode below (true unless that's
    // CONTROLLING_MODE_ALWAYS) rather than read from AppSettings a second
    // time, so the two can never disagree with each other.
    @Volatile private var activePacingEnabled = false
    // Settings' three-way "Controlling mode": ALWAYS (pacing permanently
    // off, same as the old "Pace video to real time" unchecked --
    // activePacingEnabled above stays false the whole session regardless
    // of taps/keypresses), ON_INTERACTION (today's long-standing default --
    // paced normally, with enterOrExtendControlMode() bypassing that
    // temporarily on a tap/keypress, same as before this setting existed),
    // or NEVER (paced normally, and enterOrExtendControlMode() becomes a
    // no-op -- see its own early-return -- so a tap/keypress never
    // triggers a resync or the temporary bypass at all, just sends the IR
    // code and otherwise leaves playback alone).
    @Volatile private var activeControllingMode = AppSettings.CONTROLLING_MODE_ON_INTERACTION

    private val uiHandler = Handler(Looper.getMainLooper())
    private var hideControlsRunnable: Runnable? = null
    private val reloginRunnable = Runnable { startPlayback() }
    private var debugMessagesEnabled = false
    // "Detailed logcat logs" -- gates the high-volume/diagnostic Log.d
    // call sites scattered through this file (per-tick telemetry, per-
    // frame tracing, pacer-internals tracing) added while chasing specific
    // device-reported bugs, as opposed to the handful of genuinely major-
    // event ones (status()'s own log, resync decisions, video/audio codec
    // errors, a stuck audio decoder being restarted) that stay unconditional
    // regardless of this setting -- those are rare and almost always
    // exactly what you'd want in a bug report, where the gated ones are
    // normally just noise. @Volatile since, unlike debugMessagesEnabled
    // above (only ever read from the main-thread-driven debugTick), the
    // gated call sites run on the demux/session thread, the codec callback
    // thread, and MediaPacer's own dispatch thread. Refreshed in
    // applyDebugVisibility(), i.e. on every onResume(), alongside
    // debugMessagesEnabled: this only gates logging, never playback behavior,
    // so it needs no handling in resumeVideoForSettings() the way
    // activePacingEnabled/activeControllingMode do.
    @Volatile private var detailedLogsEnabled = false
    // Last physical key event seen by onKeyDown, shown on the debug row
    // when debug is on -- handy for checking what keyCode a given remote
    // button actually sends, without needing logcat.
    private var lastKeyDebugText = ""
    // Set (to the current time) by doResync() every time it runs, whether or
    // not it actually found a key frame to jump to -- shown as a brief flash
    // on the debug row (see debugTick) rather than left permanently, so it
    // reads as "a resync just happened" rather than a stuck/confusing label.
    @Volatile private var lastResyncAtMs = 0L
    // Sign of the slow corrector's own previously-computed *raw* step (-1,
    // 0, or +1) -- see its own use, in debugTick, for why this tracks the
    // raw step's sign specifically, not the (possibly heavily damped,
    // rounding to near-zero) applied one. 0 means "no step computed yet"
    // (or the corrector hasn't run since the last resync), never treated
    // as a same-direction match against a future step.
    @Volatile private var lastRawCorrectionStepSign = 0
    // Multiplies the corrector's own raw step before it's applied -- see
    // its own use for why this compounds down on repeated reversals
    // rather than just damping once at a flat rate (confirmed in practice,
    // logcat39.txt, as not enough on its own: a fixed 50% can still be
    // too strong for a persistent, lag-driven oscillation, which would
    // then just keep reversing at that same still-too-strong strength
    // forever instead of ever actually settling). Floored, not allowed to
    // reach zero, so a genuinely large bias can't get stuck unable to
    // move at all -- see its own floor constant.
    @Volatile private var correctionDampingFactor = 1.0
    // Which of doResync()'s three paths last ran -- "skip to keyframe"
    // (found one buffered, jumped to it), "draining" (none buffered,
    // fast-draining the queue instead -- see fastDrainBuffer), or "drop
    // backlog" (pacing disabled entirely, a different mechanism again).
    // Shown alongside lastResyncAtMs rather than a generic "resync" label,
    // since they mean quite different things (see PlayerActivity's own
    // doResync()).
    @Volatile private var lastResyncKind = ""
    // How far behind (avOffsetSec, positive = video behind -- see
    // MediaPacer.audioScheduleCorrectionUs's own comment for the sign
    // convention) before debugTick engages MediaPacer.videoCatchUpActive.
    // Deliberately small, well under the 1.5s hard-resync trigger. Not free
    // of side effects, though: see the comment at its use in debugTick.
    private val VIDEO_CATCH_UP_THRESHOLD_SEC = 0.15
    // Release threshold for videoCatchUpActive's own hysteresis -- see its
    // engage/release check below. Lower than the engage threshold on
    // purpose: without a gap between the two, a bias that happens to sit
    // right around VIDEO_CATCH_UP_THRESHOLD_SEC (confirmed in practice,
    // e.g. 500kbps oscillating 0.12-0.28s, 2000kbps oscillating 0.16-0.27s)
    // flips catchUp on and off every single tick -- it rushes video just
    // enough to dip back under the threshold, disengages, drifts back up,
    // re-engages, forever, which also feeds the slow corrector above a
    // measurement it's itself perturbing rather than a clean reading of
    // the real bias. A release point well under the engage one means once
    // catchUp turns on, it stays on until the offset is genuinely closed,
    // not just nudged below the engage line.
    private val VIDEO_CATCH_UP_RELEASE_SEC = 0.05
    // How much pending (not-yet-decoded) audio CodecInputPump.
    // dropOldestIfExceeding() tolerates before skipping ahead -- see its
    // own comment for why this exists only for audio. Expressed in
    // seconds and converted to a chunk count near its one call site
    // (clamped there to stay above AUDIO_PUMP_STUCK_THRESHOLD -- see that
    // call site's own comment for why), since that's the unit
    // CodecInputPump actually counts in.
    //
    // Lowered from 2.0: confirmed in practice (logcat12/13/14.txt) as a
    // real gap -- a slow, sustained audio decode-throughput shortfall
    // (aPending climbing into, and then staying in, roughly the 9-19
    // range for a long stretch, sometimes a whole session, correlating
    // with reported "scratchy"/"blurby" audio) never got anywhere near
    // the old 2s-equivalent cap (62-93 chunks depending on sample rate),
    // so this safety valve never engaged at all for exactly the case it
    // was meant to catch.
    private val AUDIO_PENDING_DROP_TARGET_SEC = 0.5
    // Watchdog thresholds for detecting a wedged audio decoder (see
    // restartAudioCodec()'s own comment) -- how high audioPump's
    // pendingCount must sit, and for how long continuously, before this is
    // treated as "the codec stopped responding" rather than ordinary
    // async depth or a brief, self-resolving backlog. Comfortably above
    // normal pipeline depth (0-2). Must also stay comfortably *below*
    // dropOldestIfExceeding()'s own cap (its call site clamps for exactly
    // this) -- dropOldestIfExceeding() runs on every single audio
    // submission regardless of decoder health, continuously trimming
    // pendingCount back down to at most its own cap, so pendingCount can
    // never exceed that cap by any real margin. If this threshold were
    // ever at or above that cap, it would become permanently unreachable
    // -- a genuinely wedged decoder would just have its backlog
    // continuously trimmed (silently losing audio) forever, never once
    // seen sitting above this threshold long enough to trigger
    // restartAudioCodec(). Confirmed as a real, if briefly introduced,
    // regression: lowering AUDIO_PENDING_DROP_TARGET_SEC to 0.5 above
    // computed a cap of 15 at 32kHz (a real sample rate seen in
    // practice), already below this 20 -- fixed at the cap's own call
    // site, not by changing this value.
    private val AUDIO_PUMP_STUCK_THRESHOLD = 20
    private val AUDIO_PUMP_STUCK_TIMEOUT_MS = 4000L
    // How long since the last resync before pumpsCalmEnough stops trusting
    // pendingCount at all and just assumes things have settled -- see its
    // own comment for why. Deliberately much longer than any ordinary
    // resync-aftermath drain actually takes (seconds, not tens of seconds,
    // in every case seen so far), so this can't mask a reading that's
    // genuinely still settling, only override one that demonstrably isn't.
    private val CALM_ENOUGH_RESYNC_AGE_MS = 10_000L
    // Lower bound on correctionDampingFactor -- see its own field comment.
    // 1/8th: low enough to meaningfully break a persistent, lag-driven
    // oscillation (each halving toward this still roughly doubles how long
    // the step size takes to decay away), but never low enough that a
    // genuinely large, real bias is left with only a token-sized step to
    // close it with.
    private val CORRECTION_DAMPING_FLOOR = 0.125
    // How much of the deficit MediaPacer.startCushionRamp()'s second
    // (short, fixed-duration) phase is left to close -- see its own
    // comment for why this needs to be small. Expressed in frames, not a
    // raw duration, so it scales with frame rate the same way cushionUs
    // itself does.
    private val RAMP_TAIL_FRAMES = 3
    // Shared by controlModeExpireRunnable (picks startCushionRamp()'s own
    // tailUs argument) and applyAudioCushionRampSlowdown() (needs the same
    // value to compute phase 2's matching real AudioTrack speed) -- kept
    // as one function rather than two separately-maintained computations
    // so they can't drift apart.
    private fun rampTailUs(): Long =
        RAMP_TAIL_FRAMES * (1_000_000L / activeFrameRate.coerceAtLeast(1))
    private val clockFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
    private val debugTick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            // Measured, not scheduled: AudioTrack.getTimestamp() gives the
            // real (frame position, nanoTime) of whatever's actually
            // audible right now, mapped back to the box's own timestamp via
            // audioPositionTracker (see its own class doc), then advanced
            // to "now" since that measurement itself can trail by a little.
            // Compared directly against lastRenderedVideoPtsMs -- the box
            // timestamp of whatever frame is actually on screen right now,
            // held constant until the next one renders. NaN whenever any
            // link in that chain isn't available yet (no audio track, no
            // video frame rendered yet this session, or the device declined
            // to give a fresh timestamp -- see AudioTrack.getTimestamp()'s
            // own docs for when that happens, e.g. right after start()) --
            // or while a cushion-ramp slowdown is actively running (see
            // currentAudioPlaybackSpeedPercent != 100 below).
            val avOffsetSec: Double = run {
                val track = audioTrack
                val sampleRate = audioSampleRateForTimestamp
                val videoPtsMs = lastRenderedVideoPtsMs
                // While a cushion-ramp slowdown is active, audio's own
                // *real* content position genuinely does fall behind
                // video's -- that's the ramp's whole mechanism (see
                // applyAudioCushionRampSlowdown()'s own comment), not a
                // measurement error, so the wall-time-scaling fix just
                // below this block can't correct for it: that fix only
                // accounts for elapsed time since the last AudioTrack
                // timestamp, not for however long the slowdown has
                // *already* been running. Confirmed in practice
                // (logcat36.txt) as a real, if different, regression from
                // the one that fix itself was for: a sustained ~-1s
                // reading for the entire length of a large cushion's own
                // phase-1 ramp (tens of seconds, not the ~3s the old
                // single-phase ramp ever ran for), fed straight into the
                // slow corrector below, which spent that whole stretch
                // unwinding audioScheduleCorrectionUs by nearly a full
                // second chasing a gap that was about to close on its own
                // the moment the ramp ended anyway -- a real, lasting
                // distortion of the one state the corrector's supposed to
                // track (persistent device/stream bias), not a brief,
                // self-correcting blip. Treating the whole reading as
                // untrustworthy for the ramp's own duration, the same way
                // "no audio track yet" or "no fresh timestamp" already
                // are, protects every consumer at once (this debug
                // display, the slow corrector, the hard resync trigger,
                // videoCatchUpActive) rather than patching each
                // separately.
                if (track == null || sampleRate <= 0 || videoPtsMs < 0 ||
                    currentAudioPlaybackSpeedPercent != 100
                ) {
                    Double.NaN
                } else {
                    val ts = android.media.AudioTimestamp()
                    if (!track.getTimestamp(ts)) {
                        Double.NaN
                    } else {
                        val audiblePtsAtTsMs = audioPositionTracker.estimatePtsAtFrame(ts.framePosition, sampleRate)
                        if (audiblePtsAtTsMs == null) {
                            Double.NaN
                        } else {
                            // Elapsed wall-clock time only equals elapsed
                            // *content* time at normal (1.0x) speed --
                            // currentAudioPlaybackSpeedPercent is guaranteed
                            // 100 here (the guard above bails out to NaN
                            // otherwise, same thread as this, so it can't
                            // change in between), so no scaling is needed.
                            // This used to scale by speed/100 instead of
                            // bailing out -- confirmed in practice
                            // (logcat32.txt) as insufficient on its own: it
                            // only corrects for time elapsed *since* the
                            // last AudioTrack timestamp, not for however
                            // long the slowdown had already been running
                            // before that, which (logcat36.txt, once the
                            // ramp's own phase 1 could run for tens of
                            // seconds rather than ~3) was the actual source
                            // of a sustained, badly wrong reading -- see the
                            // guard's own comment above.
                            val audiblePtsNowMs = audiblePtsAtTsMs +
                                (System.nanoTime() - ts.nanoTime) / 1_000_000.0
                            val raw = (audiblePtsNowMs - videoPtsMs) / 1000.0
                            // Treated as untrustworthy, not as a real
                            // reading, past this point -- confirmed in
                            // practice as reaching ~150s while actual
                            // playback looked properly in sync, so sizes
                            // anywhere near that are the measurement chain
                            // itself having glitched (one historical cause:
                            // audioPositionTracker's frame-position
                            // bookkeeping losing track after a resync),
                            // not "a real, severe lag". Readings of several
                            // real seconds, well under this limit, turned
                            // out to be possible too, though -- and for a
                            // genuine reason, not a glitch: a large audio
                            // decode/output backlog (see
                            // CodecInputPump.dropOldestIfExceeding()'s own
                            // comment) makes the *actually audible* position
                            // genuinely that many seconds stale, which this
                            // measurement correctly reflects. The hard resync
                            // trigger below does NOT reliably keep readings
                            // from reaching sizes like that -- confirmed in
                            // practice (logcat3.txt) as the trigger firing
                            // repeatedly while the reading kept getting
                            // *worse*, each firing's own recovery action
                            // piling more onto an already-backlogged audio
                            // pump before the previous one had drained. This
                            // sanity limit is the backstop for the
                            // measurement-glitch case; the audio-backlog
                            // case is bounded by dropOldestIfExceeding()'s
                            // own cap instead, not by staying under this.
                            if (kotlin.math.abs(raw) > AV_OFFSET_SANITY_LIMIT_SEC) Double.NaN else raw
                        }
                    }
                }
            }
            // Catches decode-side lag, not just network stalls -- e.g. a
            // software decoder too slow to keep up with real time on weak
            // hardware (confirmed in practice: video fell seconds behind
            // while hardware-decoded audio stayed fine). MediaPacer's own
            // stall detection can't see this at all -- it only watches its
            // own queue, measured before an item is handed off to
            // videoPump, and a slow decoder still drains that queue right
            // on schedule; the backlog it can't actually work through
            // piles up invisibly inside CodecInputPump's own pending-frame
            // queue instead, somewhere this class has no visibility into.
            // avOffsetSec, uniquely, measures the real rendered result
            // regardless of where the backlog is physically sitting, so
            // reusing it as the trigger needs no separate decode-side
            // instrumentation. Reuses the exact same doResync() a network
            // stall already triggers. That may flush audio too (when there's a
            // buffered key frame to jump to) -- not actually necessary here
            // (audio was never behind), but harmless, and far simpler than
            // building a video-only drop path just for this.
            // now - lastResyncAtMs is a plain cooldown
            // so this can't immediately retrigger itself while the just-
            // resynced decoder is still catching back up.
            //
            // Checked by magnitude (abs), not just a positive offset --
            // audio can fall behind video too (e.g. an audio-side decode
            // hiccup), and there was never a real reason this trigger only
            // watched one direction; it was just never generalized when
            // first added for the video-lagging case specifically.
            //
            // Gated on pumpsQuiet, not just the 3s cooldown -- confirmed
            // in practice via logcat3.txt as a real, self-sustaining
            // failure with a large cushion (bufferFrames=200): a resync's
            // own fastDrainBuffer() (see doResync()'s own comment) dumps
            // the whole queued cushion into both CodecInputPumps at once,
            // and AudioTrack.write() can only drain that in real time --
            // it took tens of seconds for aPending to work through ~200
            // pending chunks, during which avOffsetSec read the resulting
            // backlog as a huge, bogus "video way ahead" error (audible
            // position is genuinely that many seconds stale), which kept
            // re-tripping this very trigger every 3s and dumping *more* on
            // top of a flood that hadn't even finished draining yet --
            // never healing because each firing made the thing it was
            // reacting to worse. Not gated on this before now because
            // nothing had ever dumped a backlog this large into the pumps
            // in one shot until fastDrainBuffer() came back (previously
            // reset() just dropped it instead, which has its own, already
            //-discussed downsides but never had this specific failure
            // mode). Letting a pending flood actually drain before piling
            // another resync on top doesn't disable this trigger -- it
            // still fires again once pumpsQuiet if the offset is still
            // bad by then, which means a genuinely persisting problem
            // still gets caught, just without stacking recoveries.
            //
            // Triggers an actual resync on a genuinely large/stalled offset
            // -- still gated by the full 3s cooldown, since this also drives
            // doResync() and shouldn't retrigger faster than a resync can
            // actually resolve. No longer also halves audioScheduleCorrectionUs
            // here -- see that field's own removed-zeroing note in
            // MediaPacer.reset() for why: halving (on top of reset() zeroing
            // it outright on every "draining" resync) made this trigger
            // actively self-defeating for a persistent, non-transient bias
            // larger than the slow corrector's own per-tick step could ever
            // climb back from in 3 seconds. Confirmed in practice via
            // logcat8.txt: after a live bitrate change, avOffset sat around
            // -1.7 to -2s for 30+ seconds straight, re-triggering this every
            // ~3s, with corr=0us the entire time -- halving zero stays zero,
            // and reset() zeroing it right back down afterward meant the
            // slow corrector below never got to accumulate anything either.
            // That backlog staying small and steady the whole time (not
            // growing) is itself the tell that this wasn't a real stall --
            // just a large, steady bias the slow corrector should have been
            // allowed to work on.
            val vPendingNow = videoPump?.pendingCount ?: 0
            val aPendingNow = audioPump?.pendingCount ?: 0
            // Strict -- near-zero, not just "not elevated" -- since this
            // gates an actual resync, a disruptive action not worth risking
            // on a pump that's merely working through ordinary, healthy
            // async depth.
            val pumpsQuiet = vPendingNow <= 1 && aPendingNow <= 1
            // Looser, for the slow corrector below -- confirmed in practice
            // (logcat7.txt) as a real gap pumpsQuiet's own strict threshold
            // left open: aPending cycling in the 10-16 range (never once
            // both streams <=1 at the same instant, but also never
            // reaching AUDIO_PUMP_STUCK_THRESHOLD's 20 either) for 20+
            // seconds straight, during which avOffsetSec sat around -0.4s
            // with corr completely frozen the entire time -- not pinned at
            // a cap, not a wedged decoder either (the watchdog below never
            // saw a reason to fire), just permanently blocked from making
            // any progress at all because pumpsQuiet never once came true.
            // A nudge capped at 25ms/tick is gentle enough that reacting to
            // a somewhat-noisy reading here is a reasonable trade against
            // never reacting at all -- deliberately still well under
            // AUDIO_PUMP_STUCK_THRESHOLD, so this and the watchdog below
            // don't contend over the same range.
            //
            // Overridden once it's been a good while (CALM_ENOUGH_RESYNC_AGE_MS)
            // since any resync at all -- confirmed in practice (logcat35.txt)
            // as a second, distinct gap from the one logcat7.txt fixed above:
            // a *stable*, non-transient elevated pendingCount -- no resync
            // anywhere nearby, not draining from one, just steadily sitting
            // there (the audio decode pipeline's own real sustainable
            // throughput for this stream, not a disturbance) -- stayed
            // above 16 for minutes on end, with nothing here ever letting
            // the slow corrector see even one reading in all that time. The
            // premise behind the plain threshold above -- logcat9.txt's "a
            // resync's own aftermath disturbs the reading for a few
            // seconds" -- doesn't hold once a resync is this stale; whatever
            // pendingCount reads by then is the honest current state, not a
            // disturbance to wait out.
            val pumpsCalmEnough = (vPendingNow <= 16 && aPendingNow <= 16) ||
                now - lastResyncAtMs > CALM_ENOUGH_RESYNC_AGE_MS
            if (!avOffsetSec.isNaN() && kotlin.math.abs(avOffsetSec) > 1.5 && now - lastResyncAtMs > 3000 && pumpsQuiet) {
                resyncRequested = true
            }
            // Watchdog for a wedged audio decoder -- see
            // restartAudioCodec()'s own comment for why this is a
            // different failure mode from pumpsQuiet/pumpsCalmEnough's own
            // "just backlogged" cases above, and needs an actual restart
            // rather than more resyncing/pacing. AUDIO_PUMP_STUCK_TIMEOUT_MS
            // of continuous elevation, not just one high reading, so an
            // ordinary brief backlog spike (which drains back down well
            // within that window in every healthy case seen so far) can't
            // trip this.
            if (aPendingNow > AUDIO_PUMP_STUCK_THRESHOLD) {
                if (audioPumpStuckSinceMs == 0L) {
                    audioPumpStuckSinceMs = now
                } else if (now - audioPumpStuckSinceMs > AUDIO_PUMP_STUCK_TIMEOUT_MS && !audioRestartRequested) {
                    android.util.Log.d(
                        "SlingboxPlayer",
                        "[audio] pump stuck at %d pending for %dms, requesting restart".format(
                            aPendingNow, now - audioPumpStuckSinceMs
                        )
                    )
                    audioRestartRequested = true
                    // Reset now rather than waiting for the restart to
                    // actually run (on the session thread, possibly a tick
                    // or two later) -- otherwise this would keep
                    // re-evaluating true and logging/flagging again every
                    // tick in between.
                    audioPumpStuckSinceMs = 0L
                }
            } else {
                audioPumpStuckSinceMs = 0L
            }
            // Slow drift correction for a steady (not necessarily stall-
            // sized anymore -- see above) bias -- e.g. a fixed output-
            // latency mismatch between the video and audio pipelines on a
            // given device, confirmed in practice as video sitting
            // ~0.4-1s behind on an otherwise healthy connection, or (per
            // logcat8.txt) several seconds behind right after a live
            // bitrate change. Deliberately NOT mutually exclusive with the
            // hard trigger above any more (used to be an else-if sharing
            // its full 3s cooldown, which meant this could never even run
            // -- let alone converge -- for as long as the offset stayed
            // above the hard trigger's own 1.5s threshold, exactly the
            // regime where it's needed most). Still has its own short
            // cooldown, just much shorter than the hard trigger's -- a
            // resync genuinely does leave avOffsetSec reading the decoder
            // mid-catch-up for a moment (not a steady bias) right after it
            // fires, and feeding that transient reading in at full gain
            // was previously confirmed to yank the correction hard enough
            // to provoke a real stall of its own -- but there's no reason
            // to then also sit out the hard trigger's remaining ~2s of
            // cooldown once that moment has passed.
            //
            // A damped nudge (not a straight jump to the measured value) so
            // a single noisy reading can't cause a visible stutter: each
            // tick closes part of the current gap, capped per tick, and
            // MediaPacer.submit() applies the running total only to
            // whichever stream is currently ahead -- see its own field
            // comment. Worth naming honestly: accumulating a step into a
            // running total every tick is integral action, not proportional
            // (a true P term would set the output directly from the current
            // error, not add to whatever's already there). The reversal-based
            // damping below is NOT a derivative term on the raw reading --
            // differentiating avOffsetSec itself is deliberately avoided (it's
            // noisy enough already, quantized by chunk/frame size and
            // perturbed by resyncs/videoCatchUpActive, that differentiating it
            // would amplify exactly the wrong thing) -- it only ever compares
            // the signs of this loop's own consecutive raw steps.
            //
            // Gated on pumpsCalmEnough (see its own comment for why this
            // uses the looser threshold, not pumpsQuiet), not just the
            // cooldown -- confirmed in practice via logcat9.txt: a resync's
            // aftermath (CodecInputPump backlog draining back down) can
            // visibly disturb avOffsetSec for several seconds, well past
            // the 1s time-based cooldown, and feeding the corrector a
            // reading taken mid-disturbance is what turned a clean
            // convergence into a fresh excursion in that test. This is a
            // more honest "has it actually settled" signal than a bigger
            // fixed timer would be.
            if (!avOffsetSec.isNaN() && now - lastResyncAtMs > 1000 && pumpsCalmEnough) {
                mediaPacer?.let { pacer ->
                    // avOffsetSec is already the closed-loop residual --
                    // i.e. measured *after* whatever correction is
                    // currently in effect -- so the gain must apply to it
                    // directly (accumulated into the running total) for
                    // this to converge to zero. Subtracting the running
                    // total from it first (as this used to do) double-
                    // counts the already-applied correction, and that
                    // recurrence's fixed point works out to current =
                    // rawLag / 2 -- i.e. it structurally only ever closes
                    // half the gap, leaving a permanent residual no matter
                    // how high the gain is set (confirmed in practice: a
                    // small but steady leftover offset, e.g. -0.10s, that
                    // never fully goes away). Accumulating a fraction of
                    // the measured residual itself instead has its fixed
                    // point where that residual is actually zero.
                    val measuredOffsetUs = (avOffsetSec * 1_000_000.0).toLong()
                    val rawStep = (measuredOffsetUs * 0.18).toLong().coerceIn(-25_000L, 25_000L)
                    val rawSign = if (rawStep > 0) 1 else if (rawStep < 0) -1 else 0
                    // Compounding damping, not a flat one-time halving --
                    // confirmed in practice (logcat39.txt) as a real,
                    // sustained oscillation once the cap above was raised to
                    // 1.5s: a bias that used to get clamped quickly at the
                    // old 600ms ceiling now had far more room to swing before
                    // anything bounded it, and this loop's own lag (a corr
                    // change takes a while to reach items that are actually
                    // dispatched and measured) meant each swing overshot past
                    // zero, reversed, and overshot the other way again -- corr
                    // ranging over a full 1.3s and avOffsetSec itself swinging
                    // roughly +-0.5-0.6s, repeatedly, never settling. A flat
                    // halving on every reversal was tried first and rejected
                    // before this ever shipped: it only ever cuts the
                    // effective gain by a fixed 2x, which has no guarantee of
                    // actually being enough -- a lag/gain mismatch severe
                    // enough that even half-strength still overshoots would
                    // just keep reversing at that same still-too-strong half
                    // strength forever, a smaller-amplitude version of the
                    // exact same unresolved loop. Halving again on every
                    // further consecutive reversal instead means the
                    // effective gain keeps shrinking each cycle -- 1.0, 0.5,
                    // 0.25, 0.125... -- until it drops low enough that the
                    // overshoot that was sustaining the reversals stops
                    // happening, rather than settling at one fixed strength
                    // that might still be exactly as unstable as the
                    // original. A reversal is the signature of overshoot (the
                    // previous step(s) already pushed past where avOffsetSec
                    // actually needed to land, and this is now correcting
                    // back the other way), not a genuine new bias that
                    // happens to point the opposite direction -- a real new
                    // bias keeps agreeing with itself tick after tick instead
                    // of flipping right back, which is exactly when this
                    // recovers back toward full strength again, at the same
                    // geometric rate it was damped down. Floored at
                    // CORRECTION_DAMPING_FLOOR, not allowed to reach zero --
                    // per the user's own explicit ask, a genuinely large, real
                    // bias still needs *some* chance to actually close, not to
                    // get damped into never moving again.
                    if (rawSign != 0 && lastRawCorrectionStepSign != 0 && rawSign != lastRawCorrectionStepSign) {
                        correctionDampingFactor =
                            (correctionDampingFactor / 2.0).coerceAtLeast(CORRECTION_DAMPING_FLOOR)
                    } else if (rawSign != 0) {
                        correctionDampingFactor = (correctionDampingFactor * 2.0).coerceAtMost(1.0)
                    }
                    if (rawSign != 0) lastRawCorrectionStepSign = rawSign
                    val step = (rawStep * correctionDampingFactor).toLong()
                    // Capped at +1.5s (audio-delay side) / -1.5s
                    // (video-delay side) -- now symmetric, deliberately
                    // matched to the hard avOffsetSec trigger just above
                    // (abs(avOffsetSec) > 1.5) rather than picked
                    // independently -- see audioScheduleCorrectionUs's own
                    // class-level comment for the full history (300ms,
                    // then 600ms, each a deliberate experiment) and for why
                    // audio's side has a real buffer-starvation ceiling
                    // video's doesn't. Raising it this far closes a real
                    // dead zone, confirmed in practice (logcat35.txt): a
                    // persistent ~0.5-0.9s bias sat pinned at the old
                    // +600ms cap for nearly 30 seconds straight, too big to
                    // close (climbs to the cap and stops) but too small to
                    // trip the 1.5s hard trigger -- nothing recovered it
                    // until a tap's own resync interrupted it. Matching the
                    // two thresholds exactly means there's no longer a
                    // range a bias can get stuck in: whatever this alone
                    // still can't close is, by definition, already at or
                    // past what the hard trigger reacts to instead. A gap
                    // larger than 1.5s itself (confirmed in practice,
                    // logcat8.txt: -1.7 to -2s, and once -4.7s) still can't
                    // be fully closed by this alone -- it'll climb to the
                    // cap and stop there, leaving a residual -- but that's
                    // still strictly better than never climbing at all.
                    // Raising the cap this much does raise the known
                    // underrun-click risk (see the class-level comment)
                    // further still -- accepted as the better trade against
                    // a bias that otherwise doesn't recover on its own;
                    // worth watching whether that click grows noticeably
                    // more frequent in practice now.
                    pacer.audioScheduleCorrectionUs = (pacer.audioScheduleCorrectionUs + step).coerceIn(-1_500_000L, 1_500_000L)
                }
            }
            // Separate from both branches above and deliberately not gated
            // by their cooldowns: it only ever rushes video that has already
            // arrived, never demands anything the source hasn't provided.
            //
            // It does interact with the slow corrector, though. A negative
            // audioScheduleCorrectionUs deliberately delays video, and
            // catch-up shortens exactly that delay, so the two can pull
            // against each other -- the likely (not yet confirmed) cause of
            // the ~1s oscillation in logcat54.txt.
            //
            // Hysteresis, not a plain threshold check -- see
            // VIDEO_CATCH_UP_RELEASE_SEC's own comment for why a single
            // shared value self-oscillates whenever the real bias sits
            // near it. Reads pacer.videoCatchUpActive's own current value
            // to decide which threshold applies: once engaged, stays
            // engaged until the offset drops under the (lower) release
            // line, not just under the (higher) engage line it crossed to
            // turn on.
            mediaPacer?.let { pacer ->
                pacer.videoCatchUpActive = !avOffsetSec.isNaN() && avOffsetSec > (
                    if (pacer.videoCatchUpActive) VIDEO_CATCH_UP_RELEASE_SEC else VIDEO_CATCH_UP_THRESHOLD_SEC
                    )
                // See videoCatchUpOffsetSec's own field comment -- written
                // every tick regardless of the flag above, a plain NaN
                // included (the dispatch loop never reads this unless
                // videoCatchUpActive is also true, which it never is at
                // the same time avOffsetSec is NaN).
                pacer.videoCatchUpOffsetSec = avOffsetSec
            }
            // Plain KB, not a percentage of some "full" baseline -- a
            // percentage was tried and didn't read as useful in practice:
            // against any baseline tried, it either looked alarming during
            // perfectly ordinary playback or wasn't a number anyone could
            // act on. Plain KB is at least an unambiguous, directly
            // comparable reading.
            val backlogKB = (mediaPacer?.queueBytes ?: 0L) / 1024.0
            // Ground truth for diagnosing choppiness/"draining" reports --
            // avOffsetSec and backlog are otherwise only ever visible in the
            // UI text, never logged, which made earlier logcat captures
            // useless for this (no way to tell a steady structural offset
            // from a brief spike, or correlate it with the system-level
            // stalls logcat does capture). Every tick (500ms) is deliberately
            // verbose here, not throttled -- a short reproduction capture is
            // the point, not continuous production logging -- which is
            // exactly why this is gated behind "Detailed logcat logs"
            // rather than left unconditional: at 2 lines/second for the
            // whole session, this is the single biggest source of the
            // "excessive" logcat volume that setting exists to silence.
            if (detailedLogsEnabled) {
                android.util.Log.d(
                    "SlingboxPlayer",
                    "[tick] avOffset=%.3fs corr=%dus backlogKB=%.0f catchUp=%b vPending=%d aPending=%d resync=%s (%dms ago)".format(
                        avOffsetSec, mediaPacer?.audioScheduleCorrectionUs ?: 0L, backlogKB,
                        mediaPacer?.videoCatchUpActive ?: false, videoPump?.pendingCount ?: -1, audioPump?.pendingCount ?: -1,
                        lastResyncKind, now - lastResyncAtMs
                    )
                )
            }
            // Only re-sampled once a full second has actually elapsed (ticks
            // in between just keep showing the last computed value), so this
            // reads as a stable per-second rate rather than jittering with
            // whatever happened to arrive in the last 500ms.
            if (lastRateSampleAt == 0L) {
                lastRateSampleAt = now
                lastRateSampleBytes = bytesReceivedTotal
                lastRateSampleVideoFrames = videoFramesReceivedTotal
                lastRateSampleAudioBytes = audioBytesReceivedTotal
            } else if (now - lastRateSampleAt >= 1000) {
                val elapsedSec = (now - lastRateSampleAt) / 1000.0
                lastDisplayedRateKbps = (bytesReceivedTotal - lastRateSampleBytes) * 8.0 / 1024.0 / elapsedSec
                lastDisplayedVideoFps = (videoFramesReceivedTotal - lastRateSampleVideoFrames) / elapsedSec
                lastDisplayedAudioRateKbps = (audioBytesReceivedTotal - lastRateSampleAudioBytes) * 8.0 / 1024.0 / elapsedSec
                lastRateSampleAt = now
                lastRateSampleBytes = bytesReceivedTotal
                lastRateSampleVideoFrames = videoFramesReceivedTotal
                lastRateSampleAudioBytes = audioBytesReceivedTotal
            }
            debugInfoView.text = lastVideoDecoderName
            val keySuffix = if (debugMessagesEnabled && lastKeyDebugText.isNotEmpty()) "  $lastKeyDebugText" else ""
            val resyncSuffix = if (debugMessagesEnabled && now - lastResyncAtMs < 2000) "  $lastResyncKind" else ""
            // controlModeActive suppresses pacing/resync (see its own field
            // comment and the activePacingEnabled checks next to it) for as
            // long as it's active, which otherwise looks indistinguishable
            // from ordinary paced playback on this line -- worth flagging
            // directly rather than only inferring it from behavior.
            val controlSuffix = if (debugMessagesEnabled && controlModeActive) "  controlling" else ""
            val audioSpeedSuffix = if (debugMessagesEnabled && currentAudioPlaybackSpeedPercent != 100) {
                "  audio spd: %d%%".format(currentAudioPlaybackSpeedPercent)
            } else ""
            statusView.text = "%s   %dx%d  %.1ffps  backlog %.0fKB  %.0f kb/s (audio %.0f)  A/V offset %+.2fs%s%s%s%s".format(
                lastStatusMessage, lastVideoWidth, lastVideoHeight, lastDisplayedVideoFps, backlogKB,
                lastDisplayedRateKbps, lastDisplayedAudioRateKbps, avOffsetSec, keySuffix, resyncSuffix, controlSuffix,
                audioSpeedSuffix
            )
            if (clockView.visibility == android.view.View.VISIBLE) {
                clockView.text = clockFormat.format(java.util.Date())
            }
            uiHandler.postDelayed(this, 500)
        }
    }

    @Volatile private var resyncRequested = false
    // Set by debugTick's own watchdog (see its own comment) when
    // audioPump's pendingCount has stayed elevated for too long to be
    // ordinary backlog -- checked once per main-loop iteration, same
    // pattern as resyncRequested/videoTeardownRequested, so the actual
    // restart runs on the session thread rather than debugTick's own
    // (main/UI) thread.
    @Volatile private var audioRestartRequested = false
    // How long audioPump's pendingCount has been continuously above
    // AUDIO_PUMP_STUCK_THRESHOLD -- 0 means "not currently elevated".
    // Tracked here (not a local in debugTick) since debugTick is a plain
    // Runnable object, not a function, so persistent state across ticks
    // needs to live on the class either way.
    @Volatile private var audioPumpStuckSinceMs = 0L
    // "Control mode": a short window of low-latency, unpaced video/audio
    // after any user-initiated action that implies they want immediate
    // feedback -- a tap, a channel swipe, or any hardware/on-screen key
    // that actually sends an IR command (see enterOrExtendControlMode(),
    // called from onTap() and sendIr()). Checked by submitVideoFrame/
    // submitAudioFrame (session thread) alongside activePacingEnabled, so
    // a true value here bypasses MediaPacer's real-time scheduling
    // entirely, same as "Controlling mode" set to Always, but
    // temporary and automatic rather than a standing user choice.
    @Volatile private var controlModeActive = false
    // Re-posted (not just scheduled once) on every
    // enterOrExtendControlMode() call, via uiHandler.removeCallbacks +
    // postDelayed -- same resettable-timer pattern as
    // scheduleHideControls(), so repeated activity (e.g. several channel
    // changes in a row) keeps extending the window rather than letting it
    // expire mid-sequence.
    private val controlModeExpireRunnable = Runnable {
        controlModeActive = false
        controlModeIndicatorView.visibility = android.view.View.GONE
        // See MediaPacer.startCushionRamp()'s own comment: control mode
        // bypassed the pacer entirely while active, so the very next item
        // it submits now would otherwise face a fresh, full cushionUs wait
        // with nothing actually queued behind it to justify that -- a
        // clean freeze right as control mode ends, very visible with a
        // large cushion. Ramping it back in instead of applying it in full
        // immediately avoids that without needing any extra decode
        // throughput (see that method's own comment for why).
        mediaPacer?.startCushionRamp(rampTailUs())
        // See its own comment: the ramp above means the *gap* between
        // successive audio chunks reaching AudioTrack grows for the next
        // few seconds, which without this was audible as crackling
        // (repeated brief underruns), not just a one-time hiccup.
        applyAudioCushionRampSlowdown()
    }

    // Companion to startCushionRamp() above: AudioTrack's own
    // pitch-preserving time-stretch (PlaybackParams with pitch left at 1.0
    // while speed != 1.0 -- the same mechanism behind "play at 0.5x/2x
    // speed" features) consumes already-buffered audio more slowly for
    // exactly as long as the ramp is widening the gap between successive
    // chunks, absorbing it smoothly instead of via repeated underrun/
    // silence/restart cycles. Confirmed in practice: with anything more
    // than a trivially small buffer-size setting, every tap/IR press
    // produced audible crackling for a few seconds afterward, exactly
    // matching the ramp's own duration.
    //
    // Two phases here, matching MediaPacer.startCushionRamp()'s own two
    // phases exactly (see its own comment for why there are two, and for
    // the full math) -- the real AudioTrack speed applied here must track
    // the deliberate-delay schedule that method sets up, or the two drift
    // apart and this is either slower or faster than the gap it's meant to
    // absorb. Phase 1 is held flat at RAMP_PHASE1_SPEED for exactly
    // phase1DurationUs (the same duration startCushionRamp() itself
    // derives from the same inputs); phase 2 uses the original
    // single-phase scheme's own math (a fixed speed for a fixed
    // CUSHION_RAMP_DURATION_US), just applied to the small tail left after
    // phase 1 instead of the whole cushion.
    private fun applyAudioCushionRampSlowdown() {
        if (Build.VERSION.SDK_INT < 23) return
        if (!activePacingEnabled) return // no cushion/ramp concept at all in this mode
        if (audioTrack == null) return
        // Supersedes whatever a previous call to this same method still
        // has scheduled -- see pendingRampCallback's own field comment for
        // why a still-in-flight ramp from an earlier control-mode exit
        // can't just be left to finish on its own schedule alongside this
        // new one.
        cancelPendingRampCallback()
        val frameIntervalUs = 1_000_000L / activeFrameRate.coerceAtLeast(1)
        val cushionUs = activeBufferFrames.coerceAtLeast(0) * frameIntervalUs
        if (cushionUs <= 0) return
        val tailUs = rampTailUs().coerceIn(0L, cushionUs)
        val phase1DurationUs = ((cushionUs - tailUs) / (1.0 - MediaPacer.RAMP_PHASE1_SPEED)).toLong()
        // Same speed = T / (T + deficit) formula the original single-phase
        // version used for the whole cushion -- applied to just tailUs
        // (a few frames' worth) here, which is small enough that this
        // normally comes out comfortably above RAMP_PHASE1_SPEED on its
        // own. Floored anyway, defensively, for a low enough frame rate
        // that "a few frames" stops being a short duration (e.g. well
        // under 10fps) -- not expected to actually bind at ordinary rates.
        val phase2Speed = (MediaPacer.CUSHION_RAMP_DURATION_US.toDouble() /
            (MediaPacer.CUSHION_RAMP_DURATION_US + tailUs)).toFloat()
            .coerceAtLeast(MediaPacer.RAMP_PHASE1_SPEED)
        val revert = Runnable {
            pendingRampCallback = null
            setAudioRampSpeed(1f)
        }
        // Reverts exactly when phase 2 completes (MediaPacer's own
        // rampDeficitUs self-clears at the same point) -- from then on
        // items are back to arriving at their normal real-time rate, so
        // normal-speed playback is correct again.
        val startPhase2 = Runnable {
            setAudioRampSpeed(phase2Speed)
            pendingRampCallback = revert
            uiHandler.postDelayed(revert, MediaPacer.CUSHION_RAMP_DURATION_US / 1000)
        }
        if (phase1DurationUs > 0) {
            setAudioRampSpeed(MediaPacer.RAMP_PHASE1_SPEED)
            pendingRampCallback = startPhase2
            uiHandler.postDelayed(startPhase2, phase1DurationUs / 1000)
        } else {
            // Cushion small enough that it's entirely "tail" -- nothing
            // for phase 1 to do, go straight to phase 2's own short ramp.
            startPhase2.run()
        }
    }

    // Whichever of applyAudioCushionRampSlowdown()'s own Runnables
    // (startPhase2, or revert once phase 2 itself has started) is
    // currently sitting in uiHandler's queue, waiting for its delay to
    // elapse -- null once nothing from this ramp is still pending (either
    // it ran to completion, or was cancelled). Needed because
    // uiHandler.postDelayed() has no return value to cancel by; without
    // tracking the Runnable itself, nothing could call removeCallbacks()
    // on exactly this one later. Confirmed in practice as a real gap, not
    // just a theoretical one: re-entering control mode while an earlier
    // ramp's own callback was still pending left that callback free to
    // fire later regardless -- either stomping a second, independently
    // scheduled ramp from a second control-mode exit with its own (by
    // then stale) speed value, or, if control mode happened to still be
    // active when it fired, applying a slowdown to what was supposed to
    // be full-speed direct-fed audio. See enterOrExtendControlMode() and
    // cancelPendingRampCallback().
    private var pendingRampCallback: Runnable? = null

    // Cancels whatever's in pendingRampCallback, if anything, and leaves
    // audio at normal speed -- shared by applyAudioCushionRampSlowdown()
    // itself (a fresh ramp always supersedes an older still-running one)
    // and enterOrExtendControlMode() (control mode starting/extending
    // always means direct-fed, full-speed audio from this instant on,
    // regardless of what any earlier ramp was still in the middle of).
    private fun cancelPendingRampCallback() {
        pendingRampCallback?.let { uiHandler.removeCallbacks(it) }
        pendingRampCallback = null
        setAudioRampSpeed(1f)
    }

    // Shared by applyAudioCushionRampSlowdown()'s two phases and its own
    // final revert -- re-reads audioTrack live each time rather than
    // closing over one snapshot, since a session restart could replace it
    // in between a phase starting and its own delayed callback firing.
    private fun setAudioRampSpeed(speed: Float) {
        if (Build.VERSION.SDK_INT < 23) return // no PlaybackParams, always plays at normal speed
        try {
            audioTrack?.playbackParams = android.media.PlaybackParams().setSpeed(speed).setPitch(1f)
        } catch (_: Exception) {
            return
        }
        // Surfaced on the debug line (see its own "audio spd" suffix) --
        // this was invisible before, so there was no way to tell "just
        // crackling as usual" apart from "the slowdown itself isn't
        // engaging" without this.
        currentAudioPlaybackSpeedPercent = (speed * 100).toInt()
    }
    // See applyAudioCushionRampSlowdown()'s own comment -- 100 means normal
    // speed (the common case, and also debugTick's own "nothing to show"
    // value, so the suffix it drives stays hidden then).
    @Volatile private var currentAudioPlaybackSpeedPercent = 100
    @Volatile private var lastVideoWidth = 0
    @Volatile private var lastVideoHeight = 0
    @Volatile private var lastVideoDecoderName = ""

    // Support for debugTick's measured A/V offset (see its own comment).
    // videoPtsMatcher/audioPtsMatcher recover each decode output's original
    // box timestamp -- pushed by submitVideoFrame/submitAudioFrame (in
    // submission order), popped by the matching codec's own
    // onOutputBufferAvailable (in decode-output order) -- relying on
    // decode order matching submission order 1:1, true for both streams
    // here since neither uses B-frame reordering. Never pushed for a codec
    // config buffer (BUFFER_FLAG_CODEC_CONFIG submissions bypass
    // submitVideoFrame entirely), since those never produce a matching
    // output buffer to pop against.
    private val videoPtsMatcher = PtsMatcher()
    private val audioPtsMatcher = PtsMatcher()
    // The box timestamp of whichever audio chunk popped from
    // audioPtsMatcher most recently, as a function of AudioTrack's own
    // frame-position counter -- see its own class doc for why this exists
    // instead of just using the popped value directly (the frame actually
    // audible right now is some buffer-depth behind the most recently
    // *written* one).
    private val audioPositionTracker = AudioPositionTracker()
    // The box timestamp of whatever video frame is actually on screen right
    // now -- held at that value (not reset to "unknown") until the next
    // frame renders, same as the picture itself stays on screen until then.
    @Volatile private var lastRenderedVideoPtsMs = -1L
    // Sample rate audioPositionTracker's frame counts are in -- set once in
    // setupAudioCodec, mirrored here so debugTick (not part of that
    // function) can convert a frame count back into milliseconds.
    @Volatile private var audioSampleRateForTimestamp = 0

    // Edge drags: right edge changes the device's own media volume (not an IR
    // command -- the box's own volume, if it even has one, is a separate
    // concern entirely), left edge changes this screen's own brightness.
    // Fields are only ever touched from the main thread (all touch events
    // arrive there), so no synchronization needed.
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var volumeDragActive = false
    private var volumeDragStartY = 0f
    private var volumeDragStartVolume = 0
    private var brightnessDragActive = false
    private var brightnessDragStartY = 0f
    private var brightnessDragStartValue = 0.5f
    private var touchDownX = 0f
    private var touchDownY = 0f

    // Pinch zoom (centered on the SurfaceView's own pivot) and, once zoomed,
    // single/multi-finger pan instead of the usual edge-drag/tap/swipe
    // gestures -- see onRootTouch. applyZoomPan() re-clamps and reapplies
    // scaleX/scaleY/translationX/Y every time either changes.
    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var panActive = false
    private var panLastX = 0f
    private var panLastY = 0f
    private lateinit var scaleGestureDetector: android.view.ScaleGestureDetector
    // Set on every pointer-count change (pinch start/end). The final finger
    // lifting off a pinch that landed back at 1x has nothing else marking it
    // as "not a plain single-finger gesture" -- touchDownX/Y are still from
    // whichever finger went down first, often a good distance from the last
    // one's lift point purely from the pinch motion itself, which read as a
    // large, fast swipe. This cooldown (checked on ACTION_UP) suppresses
    // tap/swipe for a brief window after any pinch activity instead.
    private var lastMultiTouchAt = 0L
    // Double-tap-to-unzoom: deliberately NOT Android's own GestureDetector/
    // OnDoubleTapListener, which would mean deferring every *single* tap's
    // own onTap() (resync + show/hide controls) by a few hundred ms to find
    // out whether a second one follows -- a real, noticeable regression
    // from today's instant response. Instead, onTap() keeps firing
    // immediately on every confirmed tap exactly as before; this just also
    // remembers when/where the most recent one landed, so a second
    // confirmed tap landing soon enough and close enough to it can be
    // recognized as a double-tap *in addition*, same spirit as
    // lastMultiTouchAt's own hand-rolled timing check just above. Reset to
    // 0 once consumed, so a third quick tap isn't misread as doubling up
    // with the second.
    private var lastTapUpAtMs = 0L
    private var lastTapUpX = 0f
    private var lastTapUpY = 0f
    // When showControls() last made the remote visible -- see
    // isLikelyDoubleTapOnFreshRemote()'s own comment for why.
    private var remoteShownAtMs = 0L

    private val SETTINGS_REQUEST_CODE = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        // Keeps the screen from dimming/locking while watching -- a window
        // flag rather than a WakeLock, so it needs no extra permission and
        // is automatically released the moment this Activity isn't the one
        // in front (no explicit cleanup needed in onPause/onDestroy either).
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyFullscreen()
        videoContainer = findViewById(R.id.videoContainer)
        surfaceView = findViewById(R.id.surfaceView)
        noVideoImage = findViewById(R.id.noVideoImage)
        statusView = findViewById(R.id.statusView)
        debugOverlay = findViewById(R.id.debugOverlay)
        debugInfoView = findViewById(R.id.debugInfoView)
        settingsButton = findViewById(R.id.settingsButton)
        aspectButton = findViewById(R.id.aspectButton)
        reloginButton = findViewById(R.id.reloginButton)
        quitButton = findViewById(R.id.quitButton)
        irFlashView = findViewById(R.id.irFlashView)
        controlModeIndicatorView = findViewById(R.id.controlModeIndicatorView)
        clockView = findViewById(R.id.clockView)
        brightnessFeedbackView = findViewById(R.id.brightnessFeedbackView)
        irGrid = findViewById(R.id.irGrid)
        irGridContent = findViewById(R.id.irGridContent)
        customButton = findViewById(R.id.customButton)
        customGrid = findViewById(R.id.customGrid)
        // Default: the remote's buttons are NOT reachable by D-pad focus-
        // search at all, even while visible -- this is what keeps a stock
        // Android device's physical/HW keyboard working exactly as before
        // (arrow keys sending IR nav codes, letters sending their own IR
        // codes, etc.) while the remote happens to be on-screen, since
        // without this, simply having the remote visible would let Android's
        // own focus-search jump an arrow key into a button instead of
        // reaching onKeyDown at all. Only long-pressing OK or C, or the
        // teletext key (see onLongPressShowRemote), switches this to
        // FOCUS_BEFORE_DESCENDANTS for a genuine D-pad-only remote
        // (Android TV) that has no other way to reach most buttons.
        (irGrid as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        // irGrid is now a HorizontalScrollView (the remote is wider than any
        // screen), so it must NOT get a blanket "always consume" touch
        // listener like before -- that would swallow the drag gesture the
        // ScrollView itself needs to see in order to pan. Instead,
        // irGridContent (the scrolled child) is just marked clickable in the
        // layout: that absorbs a tap that lands in a gap between buttons
        // (so it doesn't fall through to rootFrame's "tap outside controls"
        // handling) while leaving drag-to-scroll and individual button
        // clicks working exactly as Android's normal touch dispatch expects.
        // It also only ever returns false (never claims the event), so this
        // is purely an observer: it resets the auto-hide countdown on any
        // touch activity (panning included) without affecting scrolling or
        // button clicks, which are decided further down the dispatch chain.
        irGrid.setOnTouchListener { _, _ ->
            if (hideControlsRunnable != null) scheduleHideControls()
            false
        }
        rootFrame = findViewById(R.id.rootFrame)
        // A stable, always-present focus target to hand D-pad focus back to
        // whenever the remote hides -- see showControls/hideControls.
        rootFrame.isFocusable = true
        applyAspectRatio()
        applyDebugVisibility()
        applyClockVisibility()
        applyKeepScreenOn()
        applyInsetsPadding()
        surfaceView.holder.addCallback(this)

        scaleGestureDetector = android.view.ScaleGestureDetector(
            this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    val newScale = (zoomScale * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
                    // Snaps to exactly unzoomed when pinching down to within
                    // ZOOM_SNAP_THRESHOLD of it, rather than leaving the
                    // gesture's last imprecise pinch value (e.g. 1.05x)
                    // sitting there -- a deliberate "no zoom" is a real,
                    // meaningfully different state from "almost no zoom"
                    // (applyZoomPan's own pan clamping, the aspect-mode
                    // interaction, etc.), so landing back on it exactly
                    // matters, not just visually but for that state itself.
                    zoomScale = if (newScale in 1f..1f + ZOOM_SNAP_THRESHOLD) 1f else newScale
                    applyZoomPan()
                    return true
                }
            }
        )
        rootFrame.setOnTouchListener { view, event -> onRootTouch(view, event) }
        setRemoteClickListener(settingsButton) {
            // See settingsPending's own comment -- lets the stream (network
            // session, audio decode/playback) keep running underneath
            // instead of a full logout+reconnect while Settings is up.
            settingsPending = true
            // See videoTeardownRequested's own comment -- stop/release the
            // video decoder now, before SettingsActivity (and so Android
            // abandoning this surface) even starts, and wait briefly for
            // confirmation that actually happened. Bounded: on a quiet
            // connection the session thread could still be blocked in a
            // socket read when this fires and not notice the request for
            // a little while -- in that case this just times out and
            // launches Settings anyway, exactly the same (already
            // accepted) risk level as before this existed, never worse.
            val latch = java.util.concurrent.CountDownLatch(1)
            videoTeardownLatch = latch
            videoTeardownRequested = true
            try {
                latch.await(600, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
            startActivityForResult(Intent(this, SettingsActivity::class.java), SETTINGS_REQUEST_CODE)
        }
        setRemoteClickListener(aspectButton) { cycleAspectRatio() }
        setRemoteClickListener(reloginButton) {
            // stopPlayback() blocks briefly (bounded joins) same as
            // quitButton's own click handler -- fine inline on the main
            // thread. The new session is cancelled by onPause() if the player
            // is left in the meantime; onResume() then starts one anyway.
            stopPlayback()
            uiHandler.removeCallbacks(reloginRunnable)
            uiHandler.postDelayed(reloginRunnable, 2000)
        }
        setRemoteClickListener(quitButton) {
            // stopPlayback() -> releaseSessionResources() already does a
            // proper client.logout() before closing the socket, same as any
            // other teardown -- just also finish the Activity afterward
            // instead of letting onResume() reconnect.
            stopPlayback()
            finish()
        }
        setRemoteClickListener(customButton) { toggleCustomGrid() }
        // irGridContent is clickable (see its layout comment), so it absorbs
        // a tap landing on a gap between buttons. Nothing to do for such a
        // tap by itself, but it can still be the second half of a double tap
        // -- see isLikelyDoubleTapOnFreshRemote().
        setRemoteClickListener(irGridContent) {}

        // Every Button under irGrid carries its IR code(s) as android:tag
        // (a plain Int, or a comma-separated list for macro buttons like
        // 555/666/999) -- exactly mirroring ABCryptobox_Remote.html's own
        // value="..." attribute. Wiring it generically this way means a new
        // remote button only needs a layout change, no matching Kotlin. Run
        // before buildCustomGrid() below, deliberately -- customGrid is
        // still empty at this point, so this walk never reaches its 81
        // buttons at all; they set plain click listeners directly instead
        // (the grid is always collapsed when the remote appears, so they
        // can't be hit by the second half of a double tap).
        wireIrButtons(irGrid)
        buildCustomGrid()
    }

    // See customGrid's own layout comment. code -> the existing button's
    // own label, for every code already reachable via a simpler button
    // elsewhere on this remote -- deliberately not exhaustive (every other
    // code just shows its own bare two-digit number in the grid, in
    // italics -- see buildCustomGrid() -- to mark it as *not* one of
    // these). Kept as one small table here rather than duplicated across
    // 38 of the 81 hand-written Buttons customGrid would otherwise need.
    private val customGridLabels: Map<Int, String> = mapOf(
        1 to "PWR", 8 to "MUTE", 9 to "1", 10 to "2", 11 to "3", 12 to "4", 13 to "5",
        14 to "6", 15 to "7", 16 to "8", 17 to "9", 18 to "0", 21 to "LAST", 24 to "▶",
        25 to "■", 26 to "II", 27 to "«", 28 to "»", 29 to "●", 33 to "MENU", 35 to "EPG",
        36 to "EXIT", 38 to "▲", 39 to "▼", 40 to "◀", 41 to "▶", 42 to "OK", 43 to "PG-",
        44 to "PG+", 46 to "INFO", 63 to "FAV", 64 to "SAT", 69 to "TV/R", 71 to "SUB",
        74 to "FIND", 75 to "VMOD", 76 to "TXT", 77 to "AUDIO"
    )

    // customGrid's buttons are all the same 56dp square as the rest of the
    // remote's plain IrButton-styled ones (not IrButtonWide's wider 66dp),
    // so a label that already fits comfortably at IrButtonWide's own size
    // elsewhere (INFO/TV-R/FIND/VMOD/AUDIO) still needs shrinking further
    // here. Per-label, not per-length: several genuinely different-length
    // labels (the single glyphs here) already have their own proven size
    // from elsewhere on this exact 56dp button style, so reusing those
    // outright is safer than re-deriving a length-based rule that might
    // not actually fit them.
    private fun customGridTextSizeSp(label: String): Float = when (label) {
        "▲", "▼", "◀", "▶", "«", "»", "●", "■" -> 22f
        "II" -> 18f
        "OK" -> 15f
        "PWR", "EPG", "FAV", "SAT", "SUB", "TXT", "PG+", "PG-" -> 12f
        "MUTE", "MENU", "EXIT", "LAST", "INFO", "TV/R", "FIND", "VMOD" -> 11f
        "AUDIO" -> 9f
        else -> 13f // plain 1-2 digit numbers, same as IrButton's own default
    }

    // Populates customGrid with one Button per raw IR code 1..81, 4 to a
    // column (so it reads top-to-bottom within a column, then continues in
    // the next one to the right) -- see customGrid's own layout comment
    // for why this is built in code rather than by hand. Each button
    // mirrors IrButton's own visual style (same background drawable, bold
    // white text, same 56dp footprint) without actually applying that
    // style object, since a style's layout_width/height/margin items only
    // take effect through normal XML inflation, not when a View is
    // constructed directly in code -- setting the same handful of
    // properties here directly is simpler than working around that. A
    // code with no existing button elsewhere (customGridLabels has
    // nothing for it) shows its own bare code number instead, zero-padded
    // to two digits for a uniform width, and in italics specifically to
    // flag it as "not one of the existing buttons" at a glance -- every
    // mapped label stays upright (Typeface.BOLD, not BOLD_ITALIC) and
    // exactly as that other button already shows it, unpadded. Runs once,
    // in onCreate(): cheap enough (81 plain Buttons) to build eagerly
    // rather than tracking whether it's needed yet.
    private fun buildCustomGrid() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        for (code in 1..81) {
            val idx = code - 1
            val mappedLabel = customGridLabels[code]
            val label = mappedLabel ?: "%02d".format(code)
            val btn = Button(this)
            btn.background = getDrawable(R.drawable.ir_button_bg)
            btn.setTextColor(android.graphics.Color.WHITE)
            btn.isAllCaps = false
            btn.setTypeface(
                btn.typeface,
                if (mappedLabel != null) android.graphics.Typeface.BOLD else android.graphics.Typeface.BOLD_ITALIC
            )
            btn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, customGridTextSizeSp(label))
            btn.setPadding(dp(5), 0, dp(5), 0)
            btn.text = label
            btn.tag = code.toString()
            val lp = android.widget.GridLayout.LayoutParams(
                android.widget.GridLayout.spec(idx % 4), android.widget.GridLayout.spec(idx / 4)
            )
            lp.width = dp(56)
            lp.height = dp(56)
            lp.setMargins(dp(3), dp(3), dp(3), dp(3))
            btn.layoutParams = lp
            btn.setOnClickListener { sendIr(code.toString()) }
            customGrid.addView(btn, lp)
        }
    }

    // Toggles customGrid's own visibility -- see its layout comment for why
    // this (not an AppSettings-backed preference) is the whole of the
    // "expand/collapse" state: showControls() collapses it again on every
    // fresh remote show regardless of what this last left it at. Expanding
    // it also scrolls irGrid to actually bring it into view -- it's the
    // last block, off the right edge of the screen the vast majority of
    // the time this gets tapped, so without this the grid would appear
    // with no visible sign anything happened. Posted (runs after this
    // layout pass places customGrid's newly-visible children) rather than
    // computed from customGrid.left/width right here, since both are still
    // 0 until that pass runs.
    private fun toggleCustomGrid() {
        val expanding = customGrid.visibility != View.VISIBLE
        customGrid.visibility = if (expanding) View.VISIBLE else View.GONE
        if (expanding) {
            irGrid.post {
                (irGrid as android.widget.HorizontalScrollView).smoothScrollTo(
                    (customGrid.left - (16 * resources.displayMetrics.density).toInt()).coerceAtLeast(0), 0
                )
            }
        }
    }

    // Double-tap-to-unzoom's own blind spot: onTap()'s first tap shows the
    // remote, which can land the second tap directly on something that
    // wasn't there an instant ago -- a button, or just empty space within the
    // remote's layout (irGridContent). Either way Android dispatches the click
    // to that view, never reaching onRootTouch/isDoubleTap() at all, so the
    // gesture read as "show remote, then press/absorb whatever happened to be
    // underneath" instead of a double tap. Checked from
    // setRemoteClickListener() just below. A plain click callback carries no
    // touch coordinates for isDoubleTap() to compare, but "the remote was just
    // shown, and we're still zoomed" is already a strong enough signal.
    // Only while actually zoomed (nothing to reset otherwise) and only
    // within the same double-tap timeout isDoubleTap() itself uses, so an
    // ordinary, deliberate button press (or tap on a gap) well after the
    // remote settled in is never affected.
    private fun isLikelyDoubleTapOnFreshRemote(): Boolean =
        zoomScale > 1f && System.currentTimeMillis() - remoteShownAtMs <= ViewConfiguration.getDoubleTapTimeout()

    // For anything clickable on the remote that can already be on screen the
    // instant it's shown.
    private fun setRemoteClickListener(view: android.view.View, action: () -> Unit) {
        view.setOnClickListener { if (isLikelyDoubleTapOnFreshRemote()) resetZoom() else action() }
    }

    private fun wireIrButtons(view: android.view.View) {
        if (view is Button) {
            val tag = view.tag as? String
            if (tag != null) setRemoteClickListener(view) { sendIr(tag) }
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) wireIrButtons(view.getChildAt(i))
        }
    }

    // Lets a physical/Bluetooth keyboard drive the remote, mirroring
    // ABCryptobox_Remote.html's own keyMap (keycode -> IR value) rather than
    // inventing a separate mapping. Keys not in the map (volume, back, etc.)
    // fall through to the normal Activity handling untouched.
    private fun irCodeForKeyEvent(event: KeyEvent): Int? {
        // Some remotes that present themselves as a USB/BT keyboard have no
        // physical Shift key at all, using Caps Lock to send the uppercase
        // R/G/B/Y (etc.) letters instead -- treat that the same as Shift for
        // the letters below, since the intent (the "shifted" button) is the
        // same either way.
        val shift = event.isShiftPressed || (event.metaState and KeyEvent.META_CAPS_LOCK_ON) != 0
        return when (event.keyCode) {
            KeyEvent.KEYCODE_0 -> 18
            KeyEvent.KEYCODE_1 -> 9
            KeyEvent.KEYCODE_2 -> 10
            KeyEvent.KEYCODE_3 -> 11
            KeyEvent.KEYCODE_4 -> 12
            KeyEvent.KEYCODE_5 -> 13
            KeyEvent.KEYCODE_6 -> 14
            KeyEvent.KEYCODE_7 -> 15
            KeyEvent.KEYCODE_8 -> 16
            KeyEvent.KEYCODE_9 -> 17
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_CENTER -> 42
            KeyEvent.KEYCODE_DPAD_RIGHT -> 41
            KeyEvent.KEYCODE_DPAD_LEFT -> 40
            KeyEvent.KEYCODE_DPAD_UP -> 38
            KeyEvent.KEYCODE_DPAD_DOWN -> 39
            KeyEvent.KEYCODE_PAGE_UP -> 44
            KeyEvent.KEYCODE_PAGE_DOWN -> 43
            // The physical/remote Menu key itself -- same IR code as the
            // M-key fallback below, but handled as its own case since it
            // also needs long-press tracking (see onKeyDown/onKeyLongPress).
            KeyEvent.KEYCODE_MENU -> 33
            // M/m and G/g are each two different buttons depending on shift,
            // exactly like the reference keyMap's 'M'/'m' and 'G'/'g' entries.
            KeyEvent.KEYCODE_M -> if (shift) 8 else 33 // Mute / Menu
            KeyEvent.KEYCODE_G -> if (shift) 75 else 35 // Vmod (green) / Guide
            KeyEvent.KEYCODE_S -> if (!shift) 64 else null // Sat
            KeyEvent.KEYCODE_F -> if (!shift) 63 else null // Fav
            KeyEvent.KEYCODE_I -> if (!shift) 46 else null // Info
            KeyEvent.KEYCODE_X -> if (!shift) 36 else null // Exit
            KeyEvent.KEYCODE_L -> if (!shift) 21 else null // Last (this box's own "back")
            // Android's own naming here is a frequent trap: KEYCODE_DEL is
            // actually the Backspace key (deletes backward), and the key
            // labeled "Delete"/"Del" on a PC keyboard sends
            // KEYCODE_FORWARD_DEL instead. Both map to Exit here regardless
            // -- confirmed in practice that at least one real hardware
            // remote's "Del"-labeled button issues plain KEYCODE_DEL, not
            // KEYCODE_FORWARD_DEL as a PC keyboard's Delete key would.
            KeyEvent.KEYCODE_FORWARD_DEL -> 36 // Del -> Exit, same as x
            KeyEvent.KEYCODE_DEL -> 36 // Del (some remotes) -> Exit, same as x
            KeyEvent.KEYCODE_P -> if (!shift) 1 else null // Power
            KeyEvent.KEYCODE_R -> if (shift) 74 else null // Find (red)
            KeyEvent.KEYCODE_Y -> if (shift) 76 else null // Txt (yellow)
            KeyEvent.KEYCODE_B -> if (shift) 77 else null // Audio (blue)
            // Dedicated colour keys some remotes have alongside (or instead
            // of) the shifted letters above -- same codes either way.
            KeyEvent.KEYCODE_PROG_RED -> 74
            KeyEvent.KEYCODE_PROG_GREEN -> 75
            KeyEvent.KEYCODE_PROG_YELLOW -> 76
            KeyEvent.KEYCODE_PROG_BLUE -> 77
            // Standard Android/Bluetooth media keys -> the same transport-
            // controls codes the on-screen remote block uses.
            KeyEvent.KEYCODE_MEDIA_PLAY -> 24
            KeyEvent.KEYCODE_MEDIA_PAUSE -> 26
            // One physical toggle key, two separate IR codes on the box --
            // picked Pause, since most remotes land on this key to pause a
            // live/recorded stream more often than to resume one.
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> 26
            KeyEvent.KEYCODE_MEDIA_STOP -> 25
            KeyEvent.KEYCODE_MEDIA_REWIND -> 27
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 28
            KeyEvent.KEYCODE_MEDIA_RECORD -> 29
            else -> null
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        lastKeyDebugText = "key ${KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")} ($keyCode)"
        // Checked before the repeatCount==0 gate below (unlike everything
        // else in this method) so holding an arrow key pans smoothly via the
        // system's own key auto-repeat, instead of requiring a fresh press
        // per step -- auto-repeat is only suppressed elsewhere to avoid
        // flooding the box with repeated IR sends/zoom cycles/etc, which
        // doesn't apply here since this never calls sendIr() at all.
        if (zoomScale > 1f) {
            val stepPx = ARROW_PAN_STEP_DP * resources.displayMetrics.density
            when (keyCode) {
                // Inverted from how touch panning moves (there, content
                // follows the finger directly) -- for arrow keys, the key
                // direction is the viewpoint moving that way, e.g. Right
                // reveals more of what's to the right, so the content itself
                // shifts left.
                KeyEvent.KEYCODE_DPAD_UP -> { panY += stepPx; applyZoomPan(); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { panY -= stepPx; applyZoomPan(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { panX += stepPx; applyZoomPan(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { panX -= stepPx; applyZoomPan(); return true }
            }
        }
        if (event.repeatCount == 0) {
            // Tab opens this app's own Settings directly -- a keyboard-only
            // convenience key with no IR meaning of its own, unlike Menu
            // below (which does have a real box IR code).
            if (keyCode == KeyEvent.KEYCODE_TAB || keyCode == KeyEvent.KEYCODE_W) {
                settingsButton.performClick()
                return true
            }
            // Settings (the dedicated key some Android TV remotes have) has
            // no box IR code of its own -- short press does nothing but arm
            // long-press tracking (see onKeyLongPress, where the actual
            // "open Settings" action lives, same as Menu's long-press).
            if (keyCode == KeyEvent.KEYCODE_SETTINGS) {
                event.startTracking()
                return true
            }
            // A single physical/remote "Zoom" key cycles through the same
            // pinch-zoom levels a touch gesture would reach (see
            // onRootTouch/applyZoomPan) -- covers both the dedicated camera-
            // style zoom key and Android TV remotes' picture-zoom-mode key,
            // since there's no one standard "zoom button" keycode.
            if (keyCode == KeyEvent.KEYCODE_ZOOM_IN || keyCode == KeyEvent.KEYCODE_TV_ZOOM_MODE ||
                keyCode == KeyEvent.KEYCODE_Z) {
                cycleZoom()
                return true
            }
            // Dedicated "Zoom out" key, the same pinch-zoom levels in
            // reverse -- see cycleZoomOut()'s own comment.
            if (keyCode == KeyEvent.KEYCODE_ZOOM_OUT) {
                cycleZoomOut()
                return true
            }
            // Same as tapping the video: toggles the remote/top bar and
            // requests a resync. Also arms long-press tracking -- holding C
            // brings the remote up in D-pad-navigable mode instead (see
            // onKeyLongPress), same as long-pressing OK.
            if (keyCode == KeyEvent.KEYCODE_C) {
                event.startTracking()
                onTap()
                return true
            }
            // TV_TELETEXT also brings the remote up, but in D-pad-navigable
            // mode (same as long-pressing OK -- see onLongPressShowRemote)
            // rather than plain onTap()'s mode: on hardware where long-press
            // detection doesn't fire reliably, this is the only other
            // reachable way to get a navigable remote.
            if (keyCode == KeyEvent.KEYCODE_TV_TELETEXT) {
                onLongPressShowRemote()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_A || keyCode == KeyEvent.KEYCODE_CAPTIONS) {
                cycleAspectRatio()
                return true
            }
            // Dedicated channel keys some remotes have, same as the on-screen
            // remote's own quick-channel buttons (see nextChannel/previousChannel).
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP) {
                nextChannel()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) {
                previousChannel()
                return true
            }
            // While the on-screen remote is up in D-pad-navigable mode (see
            // showControls/onLongPressShowRemote), D-pad/OK presses are
            // meant to move focus between its buttons / click the focused
            // one -- not also fire the same codes as IR commands behind the
            // scenes. Leaving this unconsumed here lets super.onKeyDown()
            // (and whichever Button currently has focus) handle it instead.
            val isDpadNavKey = keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
            if (!(isDpadNavKey && remoteIsDpadNavigable())) {
                val code = irCodeForKeyEvent(event)
                if (code != null) {
                    // DPAD_CENTER/ENTER/MENU send their short-press IR code
                    // immediately here either way, but also need to arm the
                    // framework's own long-press tracking (see
                    // onKeyLongPress) -- returning true without calling
                    // startTracking() on the initial down event would
                    // otherwise leave the long-press timeout permanently
                    // unarmed, since KeyEvent.dispatch() only starts
                    // tracking a key when the handler that consumed its
                    // first down event explicitly asked it to.
                    if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
                        keyCode == KeyEvent.KEYCODE_MENU) {
                        event.startTracking()
                    }
                    sendIr(code.toString())
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun remoteIsDpadNavigable(): Boolean =
        irGrid.visibility == android.view.View.VISIBLE &&
            (irGrid as ViewGroup).descendantFocusability == ViewGroup.FOCUS_BEFORE_DESCENDANTS

    // Long-pressing OK (or C) brings the remote forward -- an easy, always-
    // present way to do that on an Android TV remote, which typically has
    // only a D-pad, OK, Back, Home and a numeric keypad, none of the other
    // keys this app maps (letters, Tab, etc.) on a full keyboard. A short
    // press of OK still sends the box's own OK code immediately either way
    // (see onKeyDown above; C's short press toggles the remote via onTap()
    // instead); this just additionally triggers once the system's own
    // long-press timer fires if the key is held, same as a long-press on
    // Home/Back elsewhere in Android.
    //
    // Long-pressing Menu or Settings opens this app's own Settings instead
    // -- Menu's short press sends the box's own Menu IR code either way
    // (see onKeyDown/irCodeForKeyEvent), same relationship as OK above;
    // Settings has no box IR code at all, so its short press does nothing.
    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_C) {
            onLongPressShowRemote()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            settingsButton.performClick()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    // Cycles 2x -> 3x -> 4x -> back to unzoomed, picking the next step up
    // from wherever zoomScale actually is (not just these four exact values,
    // since a pinch gesture could have left it anywhere in between) so the
    // zoom key and pinch-zoom stay consistent with each other.
    private fun cycleZoom() {
        zoomScale = when {
            zoomScale < 2f -> 2f
            zoomScale < 3f -> 3f
            zoomScale < 4f -> 4f
            else -> 1f
        }
        applyZoomPan()
    }

    // Mirror of cycleZoom(), same reasoning but the opposite direction:
    // 4x -> 3x -> 2x -> back to unzoomed, picking the next step down from
    // wherever zoomScale actually is. Wraps from unzoomed back to 4x, same
    // as cycleZoom() wraps from 4x back to unzoomed -- a consistent cycle
    // in either direction, not just a one-way ramp with no way back past
    // either end without going all the way around.
    private fun cycleZoomOut() {
        zoomScale = when {
            zoomScale > 3f -> 3f
            zoomScale > 2f -> 2f
            zoomScale > 1f -> 1f
            else -> 4f
        }
        applyZoomPan()
    }

    // Sends one or more (comma-separated in `value`) IR keycodes in the
    // background (sendKeycode does blocking socket I/O), using the rccode
    // the reference config recommends defaulting to -- the same value as
    // the configured VideoSource. A short gap between codes mirrors the
    // reference server's own multi-code macro handling (e.g. its "555"
    // quick-channel button), which sends each code as a separate keypress
    // rather than one combined command.
    private fun sendIr(value: String) {
        val c = client ?: return
        // The one choke point every IR send (hardware key, on-screen
        // button, swipe-driven channel change) already goes through --
        // see enterOrExtendControlMode()'s own comment.
        enterOrExtendControlMode()
        flashIrCommand(value)
        if (SlingboxType.isSlingerServer(AppSettings.load(this).slingboxType)) {
            // One POST with the whole comma-separated value -- the server
            // splits it itself and paces multi-code macros server-side, so
            // there's no need for the per-code delay loop the direct-to-box
            // path below uses.
            Thread { c.sendHttpIrCommand(value) }.start()
            return
        }
        val codes = value.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (codes.isEmpty()) return
        val rccode = AppSettings.load(this).videoSource ?: 1
        Thread {
            try {
                for ((i, code) in codes.withIndex()) {
                    c.sendKeycode(code, rccode)
                    if (i < codes.size - 1) Thread.sleep(150)
                }
            } catch (e: Exception) {
                // sendCmd() is exception-safe now (this crashed the whole app
                // via an uncaught SocketTimeoutException before that fix), but
                // this stays as a backstop for a bare background thread rather
                // than relying solely on the callee never throwing.
                android.util.Log.e("SlingboxPlayer", "sendIr failed", e)
            }
        }.start()
    }

    // Brief red flash of the keycode(s) just sent, top-left, independent of
    // the tap-revealed controls -- rapid presses just restart the timer
    // (same pattern as the toast fix for rapid swipes) rather than queuing
    // up and lagging behind what was actually pressed.
    private fun flashIrCommand(value: String) {
        runOnUiThread {
            irFlashHideRunnable?.let { uiHandler.removeCallbacks(it) }
            irFlashView.text = value
            irFlashView.visibility = android.view.View.VISIBLE
            val r = Runnable { irFlashView.visibility = android.view.View.GONE }
            irFlashHideRunnable = r
            uiHandler.postDelayed(r, 600)
        }
    }

    // Centered "NN%" readout while dragging the left-edge brightness strip
    // (see onRootTouch's own brightnessDragActive branch) -- volume gets its
    // feedback for free from AudioManager.FLAG_SHOW_UI's system OSD, but
    // brightness here is a purely local window attribute with no built-in
    // equivalent. Same transient-flash pattern as flashIrCommand() just
    // above: already on the UI thread (a touch listener), so no
    // runOnUiThread needed; a held drag keeps re-arming the hide timer
    // instead of piling up redundant ones.
    private fun flashBrightness(value: Float) {
        brightnessFeedbackHideRunnable?.let { uiHandler.removeCallbacks(it) }
        brightnessFeedbackView.text = "${(value * 100).toInt()}%"
        brightnessFeedbackView.visibility = android.view.View.VISIBLE
        val r = Runnable { brightnessFeedbackView.visibility = android.view.View.GONE }
        brightnessFeedbackHideRunnable = r
        uiHandler.postDelayed(r, 600)
    }

    // Shown together on tap: the remote grid and the top bar (decoder name).
    // statusView (bottom line) joins them -- while the remote is up, the debug
    // line is always visible regardless of the setting -- but on hide, it
    // follows the "Show debug messages" setting instead of disappearing
    // outright: on means it stays up permanently, off means it only shows
    // with the rest of the controls. See syncStatusVisibility/hideControls.
    // dpadFocus=true (only from onLongPressShowRemote(), i.e. a long press on
    // OK or C, or the teletext key) switches the remote into a D-pad-navigable
    // mode: the buttons become reachable by focus-search, with Aspect
    // starting focused -- deliberately not OK, since a long-press's own
    // key-up is occasionally delivered as an extra click on whatever
    // currently has focus, which would otherwise fire a spurious OK IR
    // send every time (confirmed in practice); Aspect's own click handler
    // just re-cycles the aspect ratio locally, harmless if it fires
    // spuriously the same way. A plain tap or a short press of C (onTap())
    // leaves this false,
    // which keeps a stock device's physical/HW keyboard working exactly as
    // before while the remote happens to be visible, since
    // FOCUS_BLOCK_DESCENDANTS (set in onCreate, restored on hide below)
    // means the remote's buttons simply aren't focus-search candidates at
    // all in that case -- arrow keys/letters still reach onKeyDown.
    private fun showControls(dpadFocus: Boolean = false) {
        // See isLikelyDoubleTapOnFreshRemote().
        remoteShownAtMs = System.currentTimeMillis()
        irGrid.visibility = android.view.View.VISIBLE
        // See customGrid's own layout comment -- always starts collapsed
        // on a fresh show, regardless of whatever toggleCustomGrid() last
        // left it at.
        customGrid.visibility = android.view.View.GONE
        debugOverlay.visibility = android.view.View.VISIBLE
        syncStatusVisibility()
        if (dpadFocus) {
            (irGrid as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            aspectButton.requestFocus()
        }
        scheduleHideControls()
    }

    // Called by the framework for every key/touch event dispatched to this
    // Activity, consumed or not -- including D-pad focus navigation between
    // remote buttons and OK-clicking a focused one, both of which are
    // consumed entirely by the focused Button itself (via its own built-in
    // key handling) and so never reach onKeyDown/onTap at all. Without this,
    // navigating the D-pad-mode remote (see showControls/onKeyLongPress)
    // would let it auto-hide out from under an otherwise-active user.
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (irGrid.visibility == android.view.View.VISIBLE) scheduleHideControls()
    }

    // Restarts the 5-second auto-hide countdown without touching visibility,
    // so panning the remote (a drag the HorizontalScrollView consumes for
    // itself, never reaching onTap/showControls) still counts as activity
    // instead of letting the remote vanish mid-drag.
    private fun scheduleHideControls() {
        hideControlsRunnable?.let { uiHandler.removeCallbacks(it) }
        val r = Runnable {
            // Move focus off whatever remote button has it first (only ever
            // applicable if this was shown in D-pad mode) -- a focused view
            // becoming GONE gets reassigned somewhere by Android regardless,
            // but to somewhere unpredictable; rootFrame is a stable,
            // always-present fallback. Also restores the safe default of
            // blocking the remote's buttons from focus-search entirely,
            // whether or not this particular show was in D-pad mode.
            rootFrame.requestFocus()
            (irGrid as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            irGrid.visibility = android.view.View.GONE
            debugOverlay.visibility = android.view.View.GONE
            syncStatusVisibility()
        }
        hideControlsRunnable = r
        uiHandler.postDelayed(r, 5000)
    }

    private fun hideControls() {
        hideControlsRunnable?.let { uiHandler.removeCallbacks(it) }
        rootFrame.requestFocus()
        (irGrid as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        irGrid.visibility = android.view.View.GONE
        debugOverlay.visibility = android.view.View.GONE
        syncStatusVisibility()
    }

    // statusView combines four independent reasons to be up: the "Show debug
    // messages" setting (permanent while on), the rest of the controls being
    // shown (tap-revealed, auto-hides with them), the no-video placeholder
    // being shown, and video simply not playing yet at all (connecting,
    // reconnecting -- before the test card would even show, see
    // releaseSessionResources). The last two override the setting, since
    // that's exactly when the status text (what's actually going on) is most
    // needed, setting or not.
    private fun syncStatusVisibility() {
        val show = debugMessagesEnabled ||
            irGrid.visibility == android.view.View.VISIBLE ||
            noVideoImage.visibility == android.view.View.VISIBLE ||
            !firstVideoFrameRendered
        statusView.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
    }

    // setDecorFitsSystemWindows(false) (set below whenever fullscreen is on)
    // makes content draw edge-to-edge, under where the status bar/camera
    // cutout/navigation bar are -- without this, debugOverlay (pinned to the
    // very top) and statusView (pinned to the very bottom) end up physically
    // obscured by those areas instead of just "fullscreen," which looked like
    // the Settings/Aspect buttons (then in that top bar) had vanished. Pads
    // them by the live inset
    // instead of a fixed guess, so it stays correct whether fullscreen is on
    // or off and across different cutout shapes.
    private fun applyInsetsPadding() {
        val basePad = (8 * resources.displayMetrics.density).toInt() // matches debugOverlay's 8dp
        val baseStatusPad = (6 * resources.displayMetrics.density).toInt() // matches statusView's 6dp
        rootFrame.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val topInset = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottomInset = insets.systemWindowInsetBottom
            debugOverlay.setPadding(basePad, basePad + topInset, basePad, basePad)
            statusView.setPadding(baseStatusPad, baseStatusPad, baseStatusPad, baseStatusPad + bottomInset)
            insets
        }
    }

    // Hides (or shows) the status/navigation bars per the Settings toggle, so
    // the video fills the whole screen when enabled. The system clears these
    // flags whenever the window loses focus (e.g. the Settings activity
    // opening, or a system dialog), so onWindowFocusChanged re-applies it
    // every time focus comes back -- the standard pattern for sticky
    // immersive mode, since there's no one-shot "stay fullscreen forever"
    // flag.
    private fun applyFullscreen() {
        val fullscreen = AppSettings.load(this).fullscreenEnabled
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(!fullscreen)
            if (fullscreen) {
                window.insetsController?.let {
                    it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                window.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (fullscreen) {
                (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_IMMERSIVE
                    )
            } else {
                View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != SETTINGS_REQUEST_CODE) return
        if (resultCode == SettingsActivity.RESULT_DISCONNECT) {
            settingsPending = false
            stopPlayback()
            finish()
            return
        }
        // Saved, or just backed out, with the session kept alive the whole
        // time (see settingsPending) -- decide how video should resume once
        // the surface comes back (surfaceCreated/onResume): instantly with
        // the cached SPS/PPS if nothing stream-affecting changed, or with a
        // fresh SET_VIDEO_PARAMETERS sent in place (no reconnect -- the
        // official app can change these live, so this should be possible
        // too; see resumeVideoForSettings) if it did (box==null shouldn't
        // normally happen mid-session, but falls back to the safer
        // cold-start path rather than assuming nothing changed).
        if (settingsPending && running) {
            val box = AppSettings.activeBox(this)
            // Only a real box is ever sent these; a Slinger server or a local
            // file has parameters of its own.
            val ignored = box != null &&
                (SlingboxType.isSlingerServer(box.slingboxType) || SlingboxType.isLocalFile(box.slingboxType))
            val changed = box == null || !ignored && (
                box.resolution != activeResolution ||
                box.frameRate != activeFrameRate ||
                box.videoBandwidth != activeVideoBandwidth ||
                box.videoSmoothness != activeVideoSmoothness ||
                box.iframeRate != activeIframeRate ||
                box.audioBitRate != activeAudioBitRate
            )
            settingsResumeMode = if (changed) VideoResumeMode.PARAMS_CHANGED else VideoResumeMode.FAST
        }
    }

    // Common to both possible "the player's surface is usable again" signals
    // (surfaceCreated and onResume's own isValid check below) -- whichever
    // fires first handles it; the other's call is a safe no-op, since
    // startPlayback() already guards against a redundant call on its own
    // (running is already true by then) and settingsPending is already
    // false by then too.
    private fun onPlayerSurfaceAvailable() {
        // videoSurfaceGone itself is NOT cleared here -- unlike setting it
        // true in surfaceDestroyed(), clearing it has to wait until the
        // decoder is actually recreated against this new surface, which
        // happens later, on the session thread, inside
        // resumeVideoForSettings()/runSession()'s own reset. See
        // videoSurfaceGone's own field comment.
        if (settingsPending && running) {
            // Resuming from Settings with the session kept alive the whole
            // time -- just re-arm video (see resumeVideoForSettings, run on
            // the session's own thread via videoResumeMode), don't
            // reconnect from scratch.
            settingsPending = false
            // Still set if no session was running to act on it (e.g. during a
            // reconnect): it would pause the next session's video for good.
            videoTeardownRequested = false
            videoResumeMode = settingsResumeMode
            settingsResumeMode = VideoResumeMode.FAST
        } else {
            // Can still be set if the session ended for good while Settings
            // was open; the new one must not take it for being open now.
            settingsPending = false
            videoTeardownRequested = false
            startPlayback()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        onPlayerSurfaceAvailable()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // See videoSurfaceGone's own field comment -- set synchronously,
        // right here, before anything else, regardless of which branch
        // below runs: unlike stopPlayback() (deferred to the session
        // thread's own loop) or Settings itself even finishing opening,
        // this needs to take effect immediately.
        videoSurfaceGone = true
        // Settings covering the screen is the only other case Android
        // tears this surface down for while still running -- normally
        // nothing further is needed here for that case specifically: the
        // Settings button's own click listener already stopped and
        // released the video decoder proactively, before SettingsActivity
        // (and so this surface teardown) even started -- see
        // videoTeardownRequested's own field comment for why reacting here
        // instead isn't fast enough on at least one real device. This stays
        // regardless, as a backstop for whenever that proactive attempt's
        // bounded wait timed out first.
        if (!(settingsPending && running)) {
            stopPlayback()
        }
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(debugTick)
        uiHandler.removeCallbacks(reloginRunnable)
        if (!(settingsPending && running)) {
            stopPlayback()
        }
    }

    override fun onResume() {
        super.onResume()
        applyFullscreen()
        applyAspectRatio()
        applyDebugVisibility()
        applyClockVisibility()
        applyKeepScreenOn()
        uiHandler.removeCallbacks(debugTick)
        uiHandler.post(debugTick)
        if (surfaceView.holder.surface.isValid) {
            onPlayerSurfaceAvailable()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopPlayback()
    }

    private fun status(s: String) {
        android.util.Log.d("SlingboxPlayer", "[status] $s")
        lastStatusMessage = s
        // debugTick (500ms tick) replaces this with the same message plus the
        // live resolution/backlog/rate suffix -- setting the plain message
        // first avoids a stale line between this call and the next tick.
        runOnUiThread { statusView.text = s }
    }

    // statusView keeps receiving every status() update either way (so it's
    // never stale once re-enabled). See syncStatusVisibility() for when it's
    // actually shown.
    private fun applyDebugVisibility() {
        val fresh = AppSettings.load(this)
        debugMessagesEnabled = fresh.debugMessagesEnabled
        detailedLogsEnabled = fresh.detailedLogsEnabled
        mediaPacer?.detailedLogsEnabled = fresh.detailedLogsEnabled
        syncStatusVisibility()
    }

    // Independent of the debug-messages/controls machinery above -- the
    // clock is its own persistent corner overlay, not tied to a tap to
    // reveal it. debugTick (already ticking every 500ms regardless) updates
    // clockView.text whenever it's visible; this just decides visibility.
    private fun applyClockVisibility() {
        clockView.visibility = if (AppSettings.load(this).displayTimeEnabled)
            android.view.View.VISIBLE else android.view.View.GONE
    }

    // FLAG_KEEP_SCREEN_ON only ever affects this window while it's actually
    // on top (Settings covering it doesn't clear it -- Android just stops
    // honoring it while this window isn't the foreground one), so there's
    // no need to also touch it from onPause/onResume around a Settings
    // visit; re-applying it here on every onResume (same call site as the
    // other apply*Visibility functions) is just so a change made in
    // Settings takes effect immediately on return.
    private fun applyKeepScreenOn() {
        if (AppSettings.load(this).keepScreenOnEnabled) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Cancels whatever toast is still showing before posting a new one --
    // without this, rapid swipes (each posting its own LENGTH_SHORT toast)
    // queue up behind each other instead of replacing, so what's on screen
    // lags further and further behind the actual swipe you just made.
    private var currentToast: android.widget.Toast? = null

    private fun toast(s: String) {
        runOnUiThread {
            currentToast?.cancel()
            val t = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT)
            currentToast = t
            t.show()
        }
    }

    // ---- edge drags: right = device volume, left = screen brightness ----
    // everything else: tap-to-resync/show-controls ----

    companion object {
        private const val EDGE_WIDTH_DP = 48f
        private const val SWIPE_THRESHOLD_DP = 60f
        private const val MAX_ZOOM = 4f
        // How close a pinch has to land to unzoomed (1.0x) to snap there
        // exactly instead of leaving whatever imprecise value the gesture's
        // last onScale callback happened to compute -- see its own call
        // site comment. 8% chosen as "comfortably within normal pinch-
        // release jitter" rather than a measured value.
        private const val ZOOM_SNAP_THRESHOLD = 0.08f
        private const val PINCH_COOLDOWN_MS = 400L
        private const val ARROW_PAN_STEP_DP = 40f
        // Past this, debugTick's measured A/V offset is treated as a
        // glitched reading, not a real one -- see its own comment at the
        // point it's applied. Generous: well above anything a working
        // resync should ever let a genuine lag reach.
        private const val AV_OFFSET_SANITY_LIMIT_SEC = 30.0
        // See controlModeActive's own field comment. Tunable -- no strong
        // reason behind 5s specifically yet, pending real testing.
        private const val CONTROL_MODE_DURATION_MS = 5000L
        // Waits between attempts when reconnecting fails outright (e.g. a
        // Wi-Fi outage), about a minute in all plus the attempts themselves.
        private val RECONNECT_DELAYS_MS = longArrayOf(2_000, 4_000, 8_000, 15_000, 30_000)
        // See videoErrorRestarts.
        private const val MAX_VIDEO_ERROR_RESTARTS = 3
        private const val VIDEO_ERROR_RESET_MS = 60_000L
        // See videoFramesSinceOutput. More frames than a decoder may
        // legitimately hold back (16, H.264's limit for reordering) before
        // returning its first one.
        private const val VIDEO_HANG_MIN_FRAMES = 30
        private const val VIDEO_HANG_TIMEOUT_MS = 5_000L
        // How long releaseSessionResources() waits for the codecs to stop.
        // Normally takes a few ms.
        private const val CODEC_RELEASE_TIMEOUT_MS = 1_500L
    }

    // See controlModeActive's own field comment. Idempotent/safe to call
    // repeatedly in quick succession (e.g. several channel-up presses) --
    // each call just re-arms the expiry timer, re-requests the same
    // resync (dropping to the latest buffered key frame, or whatever's
    // next if none is buffered -- see doResync()'s own "draining" branch),
    // and cancels/reverts any cushion-ramp slowdown still running from an
    // earlier control-mode exit (see cancelPendingRampCallback()'s own
    // comment). A no-op under "Controlling mode" = NEVER (see
    // activeControllingMode's own field comment) -- callers (sendIr(),
    // onTap()) keep doing whatever else they do regardless (sending the
    // actual IR code, showing/hiding the on-screen controls), only this
    // function's own resync/bypass/indicator side effects are skipped.
    private fun enterOrExtendControlMode() {
        if (activeControllingMode == AppSettings.CONTROLLING_MODE_NEVER) return
        controlModeActive = true
        controlModeIndicatorView.visibility = android.view.View.VISIBLE
        resyncRequested = true
        uiHandler.removeCallbacks(controlModeExpireRunnable)
        uiHandler.postDelayed(controlModeExpireRunnable, CONTROL_MODE_DURATION_MS)
        // See pendingRampCallback's own field comment: control mode means
        // direct-fed, full-speed audio from this instant on, regardless of
        // whether an earlier control-mode exit's own cushion-ramp slowdown
        // was still in the middle of running (or still had a delayed step
        // of its own pending) when this one started.
        cancelPendingRampCallback()
    }

    // Re-clamps pan to whatever the current zoom level actually allows (the
    // scaled view only overflows its own laid-out bounds by (zoomScale-1)/2
    // on each side, pivoting at its center by default) and reapplies both to
    // the SurfaceView. Called from both the pinch callback and pan dragging.
    private fun applyZoomPan() {
        val w = surfaceView.width.toFloat()
        val h = surfaceView.height.toFloat()
        val maxPanX = (zoomScale - 1f) * w / 2f
        val maxPanY = (zoomScale - 1f) * h / 2f
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
        surfaceView.scaleX = zoomScale
        surfaceView.scaleY = zoomScale
        surfaceView.translationX = panX
        surfaceView.translationY = panY
    }

    private fun nextChannel() {
        toast("Channel +")
        sendIr("4")
    }

    private fun previousChannel() {
        toast("Channel -")
        sendIr("5")
    }

    // Replaces a plain click listener on rootFrame, since detecting "this drag
    // started in an edge strip" needs raw touch events, not just a click
    // callback. A drag that starts in either edge strip is consumed entirely
    // as that gesture (never reaches onTap()); everything else behaves
    // exactly like the click listener did -- down-then-up without much
    // movement calls onTap(), same as before. Button children still get
    // their own touches first regardless (normal Android touch dispatch), so
    // Settings/Aspect/IR buttons are unaffected.
    //
    // Pinch-zoom and, once zoomed, pan take over from the edge-drag/swipe
    // gestures entirely -- every event is fed to scaleGestureDetector first
    // (it tracks pinch state internally regardless of what else happens
    // below), and while zoomed (zoomScale > 1f) a finger down starts a pan
    // instead of the usual volume/brightness-edge or channel-swipe handling,
    // since those wouldn't make sense while looking at a cropped, zoomed view.
    private fun onRootTouch(view: android.view.View, event: MotionEvent): Boolean {
        scaleGestureDetector.onTouchEvent(event)
        val edgePx = EDGE_WIDTH_DP * resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                if (zoomScale > 1f) {
                    panActive = true
                    panLastX = event.x
                    panLastY = event.y
                    volumeDragActive = false
                    brightnessDragActive = false
                } else {
                    panActive = false
                    volumeDragActive = event.x >= view.width - edgePx
                    brightnessDragActive = !volumeDragActive && event.x <= edgePx
                    if (volumeDragActive) {
                        volumeDragStartY = event.y
                        volumeDragStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    } else if (brightnessDragActive) {
                        brightnessDragStartY = event.y
                        brightnessDragStartValue = currentWindowBrightness()
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger just touched down -- this is becoming a
                // pinch (or just an extra stray touch), not a single-finger
                // drag; let the scale detector own it instead.
                volumeDragActive = false
                brightnessDragActive = false
                panActive = false
                lastMultiTouchAt = System.currentTimeMillis()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // One finger lifted but at least one remains (pinch ending,
                // most likely) -- if still zoomed, keep panning with
                // whatever's left rather than losing track mid-gesture. If
                // the pinch instead landed back at 1x (not zoomed), this
                // falls through to the plain swipe/tap path below with the
                // *other* finger's long-stale touchDownX/Y from when the
                // pinch started -- lastMultiTouchAt (checked below on the
                // final ACTION_UP) is what actually prevents that from being
                // misread as a channel swipe.
                if (zoomScale > 1f) {
                    panActive = true
                    // The lifting finger is still part of this event. The next
                    // ones' event.x/y are those of the first finger left, so
                    // panning has to continue from there, not from here.
                    val remaining = if (event.actionIndex == 0) 1 else 0
                    panLastX = event.getX(remaining)
                    panLastY = event.getY(remaining)
                }
                lastMultiTouchAt = System.currentTimeMillis()
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleGestureDetector.isInProgress) {
                    // Handled by the onScale callback already.
                } else if (panActive) {
                    panX += event.x - panLastX
                    panY += event.y - panLastY
                    panLastX = event.x
                    panLastY = event.y
                    applyZoomPan()
                } else if (volumeDragActive) {
                    val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    // Dragging up increases volume: a full screen-height drag
                    // sweeps the whole volume range.
                    val deltaY = volumeDragStartY - event.y
                    val deltaSteps = (deltaY / view.height * maxVolume).toInt()
                    val newVolume = (volumeDragStartVolume + deltaSteps).coerceIn(0, maxVolume)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVolume, AudioManager.FLAG_SHOW_UI)
                } else if (brightnessDragActive) {
                    // Same "full screen height = full range" sweep as volume,
                    // but adjusts this window's own brightness override
                    // (WindowManager.LayoutParams.screenBrightness) rather
                    // than the system-wide setting -- no extra permission
                    // needed, and it only affects this screen.
                    val deltaY = brightnessDragStartY - event.y
                    val deltaFraction = deltaY / view.height
                    val newBrightness = (brightnessDragStartValue + deltaFraction).coerceIn(0.01f, 1f)
                    val attrs = window.attributes
                    attrs.screenBrightness = newBrightness
                    window.attributes = attrs
                    flashBrightness(newBrightness)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                // Taken over by the system (e.g. an edge swipe for Back): not
                // a finished tap or channel swipe, so nothing to act on.
                volumeDragActive = false
                brightnessDragActive = false
                panActive = false
            }
            MotionEvent.ACTION_UP -> {
                if (panActive) {
                    val slop = ViewConfiguration.get(this).scaledTouchSlop
                    // Same cooldown as below: the last finger of a pinch can
                    // happen to lift where the first one touched down.
                    if (System.currentTimeMillis() - lastMultiTouchAt >= PINCH_COOLDOWN_MS &&
                        Math.abs(event.x - touchDownX) < slop && Math.abs(event.y - touchDownY) < slop) {
                        // panActive is only ever true while zoomed (see its
                        // own field comment), so this is exactly "a confirmed
                        // tap while zoomed in" -- the one place
                        // isDoubleTap()'s double-tap-to-unzoom actually
                        // applies.
                        if (isDoubleTap(event.x, event.y)) {
                            resetZoom()
                        } else {
                            recordTapUp(event.x, event.y)
                            onTap()
                        }
                    }
                } else if (!volumeDragActive && !brightnessDragActive &&
                    System.currentTimeMillis() - lastMultiTouchAt >= PINCH_COOLDOWN_MS) {
                    val slop = ViewConfiguration.get(this).scaledTouchSlop
                    val dx = event.x - touchDownX
                    val dy = event.y - touchDownY
                    val swipeThresholdPx = SWIPE_THRESHOLD_DP * resources.displayMetrics.density
                    if (Math.abs(dx) < slop && Math.abs(dy) < slop) {
                        // Not zoomed here (this whole branch is the "pan
                        // inactive" one), so there's nothing for a double-tap
                        // to do yet -- still recorded, so a double-tap that
                        // happens to straddle a zoom-level change right at
                        // this instant isn't misread by isDoubleTap()'s next
                        // call, but not itself checked.
                        recordTapUp(event.x, event.y)
                        onTap()
                    } else if (Math.max(Math.abs(dx), Math.abs(dy)) >= swipeThresholdPx) {
                        // Any of the four directions works, grouped into two
                        // actions: up or right = next channel, down or left =
                        // previous -- whichever axis moved further decides
                        // which pair is meant. IR 4/5 are the box's own
                        // dedicated channel-up/down keys (ABCryptobox_Remote.
                        // html's hidden duplicate block labels them "chup"/
                        // "chdown"), not the Pg+/Pg- (44/43) keypad buttons,
                        // which page an on-screen EPG grid instead.
                        if (Math.abs(dx) > Math.abs(dy)) {
                            if (dx > 0) nextChannel() else previousChannel()
                        } else {
                            if (dy < 0) nextChannel() else previousChannel()
                        }
                    }
                }
                volumeDragActive = false
                brightnessDragActive = false
                panActive = false
            }
        }
        return true
    }

    // The window's brightness override starts unset (-1, "use system
    // default"), which isn't usable as a numeric drag baseline -- fall back
    // to the actual system setting so the first drag doesn't jump.
    private fun currentWindowBrightness(): Float {
        val current = window.attributes.screenBrightness
        if (current in 0f..1f) return current
        return try {
            android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
        } catch (_: Exception) {
            0.5f
        }
    }

    // ---- double-tap-to-unzoom ----

    // True (and consumes lastTapUpAtMs, so a third quick tap can't double up
    // with the second) if this tap-up lands soon enough and close enough to
    // the previous one to count as the second half of a double-tap. Uses the
    // platform's own double-tap timeout/slop (ViewConfiguration), same as
    // scaledTouchSlop already used throughout onRootTouch, rather than a
    // hardcoded guess -- respects whatever a device/accessibility setting
    // overrides those to.
    private fun isDoubleTap(x: Float, y: Float): Boolean {
        val vc = ViewConfiguration.get(this)
        val isDouble = lastTapUpAtMs != 0L &&
            System.currentTimeMillis() - lastTapUpAtMs <= ViewConfiguration.getDoubleTapTimeout() &&
            Math.abs(x - lastTapUpX) < vc.scaledDoubleTapSlop &&
            Math.abs(y - lastTapUpY) < vc.scaledDoubleTapSlop
        if (isDouble) lastTapUpAtMs = 0L
        return isDouble
    }

    private fun recordTapUp(x: Float, y: Float) {
        lastTapUpAtMs = System.currentTimeMillis()
        lastTapUpX = x
        lastTapUpY = y
    }

    // isDoubleTap()'s own action once recognized while zoomed. Deliberately
    // doesn't also call onTap() -- meant to read as its own distinct
    // gesture (a pinch landing back at 1x doesn't pop the remote open
    // either), not "a tap that also happens to reset zoom."
    private fun resetZoom() {
        zoomScale = 1f
        panX = 0f
        panY = 0f
        applyZoomPan()
    }

    // ---- tap handling: resync + show/hide controls ----
    // The video plays distraction-free by default; a tap brings the remote
    // grid, the top bar (decoder name) and the bottom status line forward
    // together.

    private fun onTap() {
        enterOrExtendControlMode()
        // Tapping outside the controls while they're showing dismisses them
        // instead of just re-extending the auto-hide timer -- a tap directly
        // on one of the grid's own buttons never reaches here at all
        // (consumed by the button's own click handler), so this only ever
        // fires for taps elsewhere.
        if (debugOverlay.visibility == android.view.View.VISIBLE) {
            hideControls()
        } else {
            showControls()
        }
    }

    // Same show/hide toggle as onTap(), but for the long-press-OK/C trigger
    // (see onKeyLongPress): shows the remote in D-pad-navigable mode, since
    // that's the one case (TV remote with no other way to reach most
    // buttons) where grabbing focus is actually wanted.
    //
    // Checks remoteIsDpadNavigable(), not plain visibility -- C's own short
    // press (onTap(), which always fires first regardless of how long the
    // key ends up held, same as OK's short press always sends its IR code
    // first) can already have shown the remote in plain mode by the time
    // this fires. Toggling off whatever onTap() just toggled on would make
    // a held C flash the remote open then immediately closed instead of
    // landing on navigable mode; checking navigability specifically means
    // this always *upgrades* a plain-mode remote to navigable instead,
    // and only acts as a close when it's already navigable.
    private fun onLongPressShowRemote() {
        // Same exception as in enterOrExtendControlMode().
        if (activeControllingMode != AppSettings.CONTROLLING_MODE_NEVER) resyncRequested = true
        if (remoteIsDpadNavigable()) {
            hideControls()
        } else {
            showControls(dpadFocus = true)
        }
    }

    // ---- aspect ratio: letterbox/pillarbox the SurfaceView within its container ----

    // Deliberately synchronous, using display metrics instead of videoContainer's
    // own measured size (which would require a layout pass to have already
    // happened, i.e. videoContainer.post {}). Resizing a live SurfaceView can make
    // Android tear down and recreate its underlying native surface, which fires
    // surfaceDestroyed() -> stopPlayback() mid-decode -- applying the size once,
    // synchronously, before the surface is ever first created, avoids any later
    // resize racing against playback.
    private fun applyAspectRatio() {
        val s = AppSettings.load(this)
        val dm = resources.displayMetrics
        val cw = dm.widthPixels
        val ch = dm.heightPixels
        aspectButton.text = when (s.aspectRatio) {
            "16:9" -> "16:9"
            "4:3" -> "4:3"
            "zoom" -> "ZOOM"
            else -> "[]"
        }
        if (cw <= 0 || ch <= 0) return
        val lp = when (s.aspectRatio) {
            "16:9" -> fittedBox(cw, ch, 16, 9)
            "4:3" -> fittedBox(cw, ch, 4, 3)
            "zoom" -> {
                // Crops off "double windowboxing": an older 4:3 recording
                // broadcast on a 16:9 channel gets pillarboxed (black bars
                // left/right) to fill that 16:9 frame -- but if the 4:3
                // recording itself was a 16:9 movie letterboxed for 4:3
                // (black bars top/bottom, from an earlier 4:3-only
                // broadcast), the real picture ends up as a centered
                // sub-rectangle at exactly 3/4 width AND 3/4 height of the
                // full 16:9 frame: the 4:3-in-16:9 pillarbox alone accounts
                // for the 3/4 width (a 4:3 box is 3/4 as wide as a 16:9 one
                // of the same height), and the 16:9-in-4:3 letterbox alone
                // accounts for the 3/4 height (symmetric reasoning, swapping
                // width/height) -- same 3/4 factor on both axes, from two
                // independent causes. A uniform 4/3 zoom on top of an
                // ordinary 16:9 fit exactly undoes that on both axes at
                // once, leaving just the real picture, letterboxing/
                // pillarboxing of its own only if *this* device's own
                // screen isn't itself 16:9. Deliberately built on fittedBox()
                // rather than the real stream resolution (lastVideoWidth/
                // Height): this is a fixed geometric relationship between
                // nested standard frame shapes, not something that varies
                // with the box's own declared resolution.
                val base = fittedBox(cw, ch, 16, 9)
                FrameLayout.LayoutParams(base.width * 4 / 3, base.height * 4 / 3)
            }
            else -> FrameLayout.LayoutParams(cw, ch) // "fit": fill the available area, no letterboxing
        }
        lp.gravity = Gravity.CENTER
        surfaceView.layoutParams = lp
    }

    private fun fittedBox(cw: Int, ch: Int, ratioW: Int, ratioH: Int): FrameLayout.LayoutParams {
        var w = cw
        var h = w * ratioH / ratioW
        if (h > ch) {
            h = ch
            w = h * ratioW / ratioH
        }
        return FrameLayout.LayoutParams(w, h)
    }

    private fun cycleAspectRatio() {
        val s = AppSettings.load(this)
        val next = when (s.aspectRatio) {
            "4:3" -> "16:9"
            "16:9" -> "fit"
            "fit" -> "zoom"
            else -> "4:3"
        }
        AppSettings.setAspectRatio(this, next)
        applyAspectRatio()
        toast("Aspect: $next")
    }

    // ---- session ----

    // False once stopPlayback() gave up waiting for the calling thread (it
    // can be stuck in a socket connect for a while), even if a new play
    // thread has set `running` again since.
    private fun isCurrentPlayThread(): Boolean =
        running && playThread === Thread.currentThread()

    private fun startPlayback() {
        if (running) return
        running = true
        reconnecting = false
        failedVideoCodec = null
        videoErrorRestarts = 0

        playThread = Thread {
            try {
                // Gives the box a moment to actually release the previous
                // control session (acking LOGOUT doesn't necessarily mean
                // it's instantly ready for a new login -- see the "kicking
                // off other user" self-heal in SlingboxClient.startSession)
                // before the very first connect attempt too, not just
                // between automatic retries further down. Applies even to a
                // fresh app launch with no prior session, which is harmless
                // -- just an extra second before the first "Connecting...".
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                }
                var everEstablished = false
                var failedReconnects = 0
                while (isCurrentPlayThread()) {
                    // Reloaded on every attempt, not just the first -- a
                    // reconnect can be triggered by a Settings-driven stream
                    // restart (e.g. a resolution change the box can't apply
                    // without actually restarting its own encoder, unlike a
                    // bitrate tweak), and reusing a snapshot captured before
                    // that change would silently revert it on reconnect:
                    // confirmed in practice (resolution change reconnected
                    // but kept playing at the old resolution).
                    val s = AppSettings.load(this)
                    sessionEstablished = false
                    var failure: Exception? = null
                    val shouldRetry = try {
                        runSession(s, reuseClient = client)
                    } catch (e: Exception) {
                        // Only a failure to get a session going again is
                        // worth retrying, and only after it worked before:
                        // on a first connect, a wrong address or the like
                        // should be reported right away.
                        if (sessionEstablished || !everEstablished ||
                            failedReconnects >= RECONNECT_DELAYS_MS.size) throw e
                        failure = e
                        true
                    }
                    if (sessionEstablished) {
                        everEstablished = true
                        failedReconnects = 0
                    }
                    if (!isCurrentPlayThread() || !shouldRetry) break
                    // keepClient=true: don't log out/close the control
                    // connection here -- the next runSession() call gets a
                    // chance to reuse it (see its own reuseClient doc) and
                    // handles tearing it down itself if reuse doesn't pan
                    // out. client stays non-null across this call on
                    // purpose, unlike the old behavior.
                    releaseSessionResources(keepClient = true)
                    val delayMs: Long
                    if (failure != null) {
                        delayMs = RECONNECT_DELAYS_MS[failedReconnects]
                        failedReconnects++
                        android.util.Log.w("SlingboxPlayer", "Reconnect attempt $failedReconnects failed", failure)
                        status("Reconnect failed, retrying in ${delayMs / 1000}s ($failedReconnects/${RECONNECT_DELAYS_MS.size})")
                    } else {
                        delayMs = 1000L
                        status("Reconnecting...")
                    }
                    try {
                        Thread.sleep(delayMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (e: Exception) {
                if (isCurrentPlayThread()) status("ERROR: $e")
            } finally {
                // If running is still true here, nobody outside this thread
                // (stopPlayback()) asked it to stop -- it gave up on its own
                // (runSession returned false after its own retry attempts
                // were exhausted, e.g. a reconnect's startSession failing
                // after the "kicking off other user" self-heal gave up too,
                // or an uncaught exception from a reconnect attempt). That
                // used to fall straight through to here with no cleanup and
                // no sign to the user that anything happened -- client's
                // control/stream sockets were left dangling, unclosed, and
                // the screen just silently stopped updating, which looked
                // exactly like getting kicked out with no explanation.
                // stopPlayback() already does its own teardown + toast after
                // joining this thread, so only do it here when THIS loop is
                // the one deciding to quit.
                val gaveUp = isCurrentPlayThread()
                if (gaveUp) {
                    running = false
                    releaseSessionResources()
                    toast("Disconnected: could not reconnect to Slingbox")
                }
            }
        }
        playThread!!.start()
    }

    /**
     * Stops and releases [codec] on the thread that runs its callbacks, and
     * returns a latch that's counted down once that's done. MediaCodec isn't
     * safe to stop on one thread while another is inside one of its callbacks:
     * doing that corrupted a hardware decoder in practice, see
     * pauseVideoForSettings(). A caller that stops waiting must leave the codec
     * alone; it's still released as soon as its thread gets to it.
     */
    private fun releaseCodecOnItsThread(codec: MediaCodec, handler: Handler?): java.util.concurrent.CountDownLatch {
        val latch = java.util.concurrent.CountDownLatch(1)
        val release = Runnable {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            latch.countDown()
        }
        // No thread left to run callbacks means there's nothing to collide with.
        if (handler == null || !handler.post(release)) release.run()
        return latch
    }

    /**
     * Releases the current session's codec/audio/client resources without
     * touching [running] or [playThread] -- used both between automatic
     * reconnect attempts (runSession returning true, called from the play
     * thread) and as part of stopPlayback()'s own final teardown (called
     * from the main thread, after playThread has already stopped).
     *
     * [keepClient]: skips logout()/closeControl()/nulling [client] --
     * used only for the between-reconnect-attempts case, so the next
     * runSession() call can try reusing the still-potentially-logged-in
     * control session instead of a fresh LOGIN (see its own reuseClient
     * parameter doc). Always false from stopPlayback()'s own call, which
     * needs the real, full teardown.
     */
    private fun releaseSessionResources(keepClient: Boolean = false) {
        // Back to plain black (not the test card) -- that's reserved for an
        // actual audio-only signal, not "no session active right now".
        // firstVideoFrameRendered resets here too (not just at the next
        // runSession's start), so the status line stays forced-visible
        // through the "Reconnecting..." gap between sessions as well.
        firstVideoFrameRendered = false
        bytesReceivedTotal = 0L
        lastRateSampleAt = 0L
        lastRateSampleBytes = 0L
        lastDisplayedRateKbps = 0.0
        videoFramesReceivedTotal = 0L
        lastRateSampleVideoFrames = 0L
        lastDisplayedVideoFps = 0.0
        audioBytesReceivedTotal = 0L
        lastRateSampleAudioBytes = 0L
        lastDisplayedAudioRateKbps = 0.0
        runOnUiThread { noVideoImage.visibility = android.view.View.GONE; syncStatusVisibility() }
        keepAliveThread?.interrupt()
        mediaPacer?.shutdown()

        // Both started before waiting for either, so that they share one time
        // limit: this can be the main thread.
        val codecReleases = listOfNotNull(
            videoCodec?.let { releaseCodecOnItsThread(it, videoCodecHandler) },
            audioCodec?.let { releaseCodecOnItsThread(it, audioCodecHandler) }
        )
        val releaseDeadlineMs = System.currentTimeMillis() + CODEC_RELEASE_TIMEOUT_MS
        try {
            for (latch in codecReleases) {
                val leftMs = (releaseDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0)
                if (!latch.await(leftMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    android.util.Log.w("SlingboxPlayer", "A codec didn't stop in time, leaving it to its own thread")
                }
            }
        } catch (_: InterruptedException) {
        }
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}

        if (!keepClient) {
            // logout() does blocking socket I/O; run it on its own thread with a
            // short synchronous wait rather than risk NetworkOnMainThreadException
            // when this is called from stopPlayback() on the main thread.
            val c = client
            val teardown = Thread {
                if (c != null) {
                    c.logout()
                    c.closeControl()
                }
            }
            teardown.start()
            try {
                teardown.join(3000)
            } catch (_: InterruptedException) {
            }
        }

        videoCodecThread?.quitSafely()
        audioCodecThread?.quitSafely()

        videoCodec = null
        audioCodec = null
        audioTrack = null
        videoPump = null
        audioPump = null
        mediaPacer = null
        videoCodecThread = null
        videoCodecHandler = null
        audioCodecThread = null
        audioCodecHandler = null
        if (!keepClient) client = null
    }

    /**
     * Runs one full connect-and-stream session until it ends, one way or
     * another. Returns true if the caller should immediately reconnect (the
     * stream ended on its own while still meant to be running -- e.g. the box
     * renegotiating from audio-only to full video on power-on sends a
     * format-changed/stream-restart signal that ends the current
     * connection, which otherwise looked like a dead end rather than
     * something to recover from), false if it should stop entirely.
     *
     * [reuseClient], when given (a previous session's still-not-logged-out
     * client -- see startPlayback()'s own reconnect loop and
     * releaseSessionResources()'s keepClient parameter), is tried first
     * instead of a fresh login: just closeStream()+openStream() again on
     * its existing, still-logged-in control session (sid/skey), skipping
     * LOGIN/SETUP_DYNAMIC_KEY/SELECT_VIDEO_SOURCE/SET_VIDEO_PARAMETERS
     * entirely. Why this is believed safe to attempt: setVideoParameters()
     * and openStream() are both already documented (SlingboxClient's own
     * comments) as needing only sid, not a fresh login -- openStream() in
     * particular is just "give me a new stream connection tagged with this
     * session", the same thing a fresh login would do afterward anyway,
     * just without redoing the login/key/video-source negotiation first.
     * The specific case this targets: a resolution change (unlike a
     * bitrate-only one) makes the box actually restart its encoder, which
     * going by what's observed in practice looks like the box closing the
     * *stream* socket specifically, not necessarily invalidating the whole
     * login session -- same story for audio-only-to-full-video on source
     * power-on. readAndDemuxPacket's own Solo "format restart" handling
     * (see its own comment) now reaches this same path too, but only as a
     * fallback: it first tries to realign on the existing stream connection
     * in place (resyncToNextAsfBoundary), and only ends up here at all if
     * that inline search fails to find a boundary nearby. Not confirmed the
     * box actually keeps the control session
     * alive across that, which is exactly why this always falls back to a
     * fresh login automatically (inside this same call) on any failure --
     * strictly a fast path attempt, never a requirement, and no worse than
     * the old always-fresh-login behavior if the box doesn't cooperate.
     */
    private fun runSession(s: AppSettings.Snapshot, reuseClient: SlingboxClient? = null): Boolean {
        videoCodecThread = HandlerThread("video-codec-callbacks").also { it.start() }
        videoCodecHandler = Handler(videoCodecThread!!.looper)
        audioCodecThread = HandlerThread("audio-codec-callbacks").also { it.start() }
        audioCodecHandler = Handler(audioCodecThread!!.looper)

        // See onActivityResult/resumeVideoForSettings -- these track what
        // was last actually sent to the box, so a Settings-close can tell
        // whether anything stream-affecting changed.
        activeResolution = s.resolution
        activeFrameRate = s.frameRate
        activeVideoBandwidth = s.videoBandwidth
        activeVideoSmoothness = s.videoSmoothness
        activeIframeRate = s.iframeRate
        activeAudioBitRate = s.audioBitRate
        activeBufferFrames = s.bufferFrames
        activeControllingMode = s.controllingMode
        activePacingEnabled = s.controllingMode != AppSettings.CONTROLLING_MODE_ALWAYS
        // A stale non-100 reading (e.g. a session that died mid-ramp)
        // shouldn't carry over and show as still-slowed on a brand new one
        // that hasn't actually touched audioTrack's playback params at all.
        currentAudioPlaybackSpeedPercent = 100
        cachedSps = null
        cachedPps = null
        cachedKeyFrameBytes = null
        // Stale values from a previous session shouldn't leak into a brand
        // new one -- e.g. if that session died while Settings happened to
        // be open, this could otherwise still be set when this fresh
        // session's loop starts.
        videoResumeMode = VideoResumeMode.NONE

        val isSlingerServer = SlingboxType.isSlingerServer(s.slingboxType)
        val isLocalFile = SlingboxType.isLocalFile(s.slingboxType)
        val c: SlingboxClient
        val isSolo: Boolean
        val start: SlingboxClient.StreamStart
        if (isSlingerServer || isLocalFile) {
            // Neither of these ever reuses the previous attempt's client
            // (unlike the real-box branch below, which explicitly manages
            // reuseClient's own stream lifecycle itself) -- a fresh one is
            // built every single time, including on every automatic retry.
            // So the *previous* client's stream (if any; null on the very
            // first attempt) would otherwise never get closed at all once
            // this replaces it below: releaseSessionResources() between
            // retries deliberately leaves the stream alone too (see its own
            // call site a few lines up the call stack), on the assumption
            // that whichever path reconnects will handle its own stream --
            // true for the real-box branch (reuseClient.closeStream() right
            // before reopening), but nothing did that here before this.
            // Harmless for Slinger-server's rarer reconnects, but would leak
            // a file descriptor on every single loop of a local file.
            client?.closeStream()
        }
        if (isSlingerServer) {
            // No login, no control channel, no resolution/decoder/bitrate/etc
            // -- those are the real box's own concern, decided by whatever
            // the server was configured with, not something this client
            // sends. isSolo is always false here: the server re-emits a
            // standard, unencrypted ASF stream regardless of the real box's
            // own native protocol (see openHttpVideoStream's doc).
            // The Host field doubles as a full URL for this type -- see
            // SlingboxClient.parseSlingerServerHost's own doc for exactly
            // which of the URL/the Port field/the "/slingbox" default wins
            // for each of host/port/path.
            val endpoint = SlingboxClient.parseSlingerServerHost(s.host, s.port)
            c = SlingboxClient(endpoint.host, endpoint.port, s.password, log = { status(it) })
            isSolo = false
            start = try {
                c.openHttpVideoStream(endpoint.path)
            } catch (e: Exception) {
                c.closeStream()
                throw e
            }
        } else if (isLocalFile) {
            // See SlingboxType.KEY_LOCAL_FILE's own comment. host/port/
            // password are meaningless here and never used; this
            // SlingboxClient instance exists only to reuse its generic ASF
            // demux/decrypt machinery (readAndDemuxPacket et al), not to
            // open any real connection of its own.
            val uriString = s.localFileUri
            if (uriString.isNullOrEmpty()) {
                status("No local file selected -- pick one in Manage Slingboxes")
                return false
            }
            val input = try {
                contentResolver.openInputStream(android.net.Uri.parse(uriString))?.buffered()
            } catch (e: Exception) {
                null
            }
            if (input == null) {
                status("Could not open local file (permission revoked or file moved?)")
                return false
            }
            c = SlingboxClient(s.host, s.port, s.password, log = { status(it) })
            isSolo = false
            start = try {
                c.openLocalFileStream(input)
            } catch (e: Exception) {
                c.closeStream()
                status("Local file is not a valid ASF stream: $e")
                return false
            }
        } else {
            isSolo = SlingboxType.isSolo(s.slingboxType)
            var reused: SlingboxClient.StreamStart? = null
            if (reuseClient != null) {
                try {
                    status("Reconnecting stream...")
                    reuseClient.closeStream()
                    reused = reuseClient.openStream(s.resolution, isSolo)
                } catch (e: Exception) {
                    // See this function's own reuseClient doc -- falling
                    // back to a fresh login below is the expected,
                    // unexceptional outcome whenever the box didn't
                    // actually keep the control session alive, not a bug.
                    android.util.Log.d("SlingboxPlayer", "Stream-only reconnect failed, falling back to fresh login: $e")
                    try { reuseClient.closeControl() } catch (_: Exception) {}
                    // Not worth trying to reuse again on a further attempt.
                    client = null
                }
            }
            if (reused != null) {
                c = reuseClient!!
                start = reused
            } else {
                status("Connecting...")
                val fresh = SlingboxClient(s.host, s.port, s.password, log = { status(it) })
                // Without this, a login whose stream then didn't open would
                // leave a session open on the box, and sockets open here.
                fun abandonFresh() {
                    fresh.closeStream()
                    // Bounded wait, same as releaseSessionResources(): on a
                    // dead connection logout() blocks until its read times out.
                    val teardown = Thread {
                        fresh.logout()
                        fresh.closeControl()
                    }
                    teardown.start()
                    try {
                        teardown.join(3000)
                    } catch (_: InterruptedException) {
                    }
                }
                try {
                    val ok = fresh.startSession(s.videoSource, s.resolution, s.frameRate, s.videoBandwidth, s.videoSmoothness, s.iframeRate, s.audioBitRate)
                    if (!ok) {
                        val message = "Session setup failed, stat=0x${fresh.stat.toString(16)}"
                        // 0x2 (wrong password) and 0x2b (bricked, see
                        // startSession()) won't get better by retrying.
                        if (fresh.stat == 0x2 || fresh.stat == 0x2b) {
                            abandonFresh()
                            status(message)
                            return false
                        }
                        throw java.io.IOException(message)
                    }
                    start = fresh.openStream(s.resolution, isSolo)
                } catch (e: Exception) {
                    abandonFresh()
                    throw e
                }
                c = fresh
            }
        }
        if (!isCurrentPlayThread()) {
            // Stopped while still connecting: stopPlayback() had no client
            // to log out yet, so that's left to do here.
            c.closeStream()
            c.logout()
            c.closeControl()
            return false
        }
        client = c
        val info = AsfHeader.parse(start.streamHeader)
        // var, not val: a PARAMS_CHANGED Settings-resume (see
        // resumeVideoForSettings) updates these to the newly-selected
        // resolution's real pixel dimensions before the next
        // initVideoCodecFromFirstFrame call -- left as the stale
        // session-start values, the decoder would get configured for the
        // old resolution regardless of what the box is now actually
        // sending (confirmed in practice: video kept playing at the old
        // resolution, including the debug readout, after a resolution
        // change in Settings).
        var vWidth = if (info.videoWidth > 0) info.videoWidth else 640
        var vHeight = if (info.videoHeight > 0) info.videoHeight else 480
        val aRate = if (info.audioSampleRate > 0) info.audioSampleRate else 32000
        val aChannels = if (info.audioChannels > 0) info.audioChannels else 2
        lastVideoWidth = vWidth
        lastVideoHeight = vHeight

        val videoDesc = if (info.videoStreamNumber in 1..127) "video#${info.videoStreamNumber} ${vWidth}x${vHeight}" else "no video"
        status("$videoDesc  audio#${info.audioStreamNumber} ${aRate}Hz x${aChannels}ch")

        // Video codec setup is deferred until the first key frame arrives -- see
        // initVideoCodecFromFirstFrame below for why (SPS/PPS need to come from real
        // stream data, rather than being left inline).
        setupAudioCodec(aRate, aChannels)
        audioCodec!!.start()

        // Named (not an inline lambda at the MediaPacer construction site
        // below) so submitAudioFrame's own direct-feed path (controlModeActive
        // / pacing off -- see its own comment) can call the exact same
        // cap-and-trim logic MediaPacer's dispatch thread uses for every
        // ordinary paced item, instead of handing audioPump raw frames with
        // no cap at all. Confirmed in practice (logcat26.txt) as a real gap:
        // a tap's resync burst-drains the pacer's backlog through this same
        // function (see MediaPacer.drainAndDispatchNow()), correctly capped
        // as it went -- but a few more chunks that arrived live in the
        // following moments, while controlModeActive was still routing
        // straight to audioPump?.submit() with no cap at all, slipped in
        // uncapped on top, landing pendingCount a little above the cap
        // instead of pinned at it.
        fun submitAudioToCodec(bytes: ByteArray) {
            val pump = audioPump
            pump?.submit(PendingFrame(bytes))
            // See CodecInputPump.dropOldestIfExceeding()'s own comment
            // for why this exists only for audio, not video. Chunk
            // count is only an estimate -- AAC-LC's standard 1024-
            // sample frame size, divided into this session's own
            // sample rate -- but a real AAC frame size can vary and
            // this is a safety valve against a multi-second
            // measurement spiral, not a timing-critical figure, so
            // "roughly AUDIO_PENDING_DROP_TARGET_SEC" is close enough.
            val rate = audioSampleRateForTimestamp
            val cap = if (rate > 0) {
                // coerceAtLeast floor is AUDIO_PUMP_STUCK_THRESHOLD-based,
                // not a small fixed number -- found via a comment audit,
                // then confirmed as a real bug, not just stale prose:
                // dropOldestIfExceeding(cap) runs on every single audio
                // submission regardless of decoder health, trimming
                // pendingCount back down to at most `cap` every time --
                // so pendingCount can *never* exceed cap by any real
                // margin. At AUDIO_PENDING_DROP_TARGET_SEC=0.5, 32kHz
                // (a real sample rate seen in practice) computes cap=15,
                // *below* AUDIO_PUMP_STUCK_THRESHOLD's 20 -- meaning that
                // watchdog became unreachable at that rate the moment
                // this cap was lowered: a genuinely wedged decoder would
                // just have its backlog continuously trimmed (silently
                // losing audio) forever, never once seen sitting above
                // 20 long enough to trigger restartAudioCodec(). Margin
                // of +5 keeps the two mechanisms clearly separated the
                // way AUDIO_PUMP_STUCK_THRESHOLD's own comment describes,
                // at the cost of this specific safety valve engaging a
                // little later than a pure 0.5s computation would at low
                // sample rates -- a materially better trade than the
                // watchdog going silently unreachable.
                (AUDIO_PENDING_DROP_TARGET_SEC * rate / 1024.0).toInt()
                    .coerceAtLeast(AUDIO_PUMP_STUCK_THRESHOLD + 5)
            } else {
                80
            }
            val dropped = pump?.dropOldestIfExceeding(cap) ?: 0
            // Keeps audioPtsMatcher in step with what dropOldestIfExceeding()
            // just discarded -- same pairing doResync() already relies on
            // elsewhere (see PtsMatcher.dropOldest()'s own comment): this
            // pump's own oldest entries are exactly audioPtsMatcher's
            // oldest entries too, both built from submission order.
            if (dropped > 0) {
                audioPtsMatcher.dropOldest(dropped)
                // Was silent before -- see AUDIO_PENDING_DROP_TARGET_SEC's
                // own comment for why this needed to actually start
                // firing; logging it now so it's visible whether/how
                // often it does. Gated: a real, if minor, audible effect
                // each time (see dropOldestIfExceeding()'s own comment),
                // but routine enough under a deep cushion to not belong in
                // the always-on set.
                if (detailedLogsEnabled) {
                    android.util.Log.d("SlingboxPlayer", "[audio] dropped $dropped oldest pending chunk(s), cap=$cap")
                }
            }
        }

        val frameIntervalUs = 1_000_000L / s.frameRate.coerceAtLeast(1)
        // Both audio and video pace through this one shared queue, against
        // the box's own real timestamps and one shared wall-clock anchor --
        // see MediaPacer's own class doc for why (in short: a buffer
        // cushion applied to only one of the two streams delays that stream
        // relative to the other, which is exactly backwards for something
        // that's supposed to just absorb jitter). cushionUs is expressed as
        // a frame count in the Settings UI (bufferFrames) purely because
        // that's a more intuitive unit for users already thinking in frame
        // rates; it's just a plain duration from here on.
        val cushionUs = s.bufferFrames.coerceAtLeast(0) * frameIntervalUs
        // Shared (not created inside MediaPacer itself) so the direct-feed
        // helpers just below -- defined before MediaPacer even exists yet,
        // since its own constructor needs to close over them -- can join
        // the exact same lock passed into it a few lines down. See its
        // param doc on MediaPacer's constructor for why all three
        // dispatchers into videoPump/audioPump need one shared lock.
        val dispatchLock = Any()
        // Cross-path dispatch-order check, shared by three separate
        // dispatchers into videoPump/audioPump that can all run on
        // different threads (or, for the first two, be mid-flight at the
        // same moment on different threads): the pacer's own dispatch
        // thread, drainAndDispatchNow() (called from doResync(), on the
        // demux thread), and this -- submitVideoFrame/submitAudioFrame's
        // own direct-feed branch, also on the demux thread, taken while
        // controlModeActive bypasses the pacer entirely. dispatchLock's own
        // comment already covered the first two; confirmed in practice
        // (logcat29.txt, corruption still present after that alone) that
        // this third path was the missing piece -- it was never
        // synchronized with the other two at all, despite feeding the
        // exact same pumps. Compares boxTimeMs (the one value directly
        // available, and comparable, from every one of the three call
        // sites without needing to know which path produced it) against
        // the last one fed, regardless of which path either came through.
        var lastFedVideoBoxTimeMs: Long? = null
        // Which of the three dispatchers fed the previous item -- see its
        // own use in feedVideoToPump()/feedAudioToPump() just below for
        // why. "dispatch-thread" (MediaPacer's own background thread),
        // "drain-now" (drainAndDispatchNow(), on the demux thread), or
        // "direct-feed" (this function's own caller, also on the demux
        // thread). Added specifically because a plain thread ID can't
        // distinguish "drain-now" from "direct-feed" -- both run on the
        // same (demux) thread -- so a cross-path violation's own log line
        // couldn't previously say which two of the three paths actually
        // raced, only that *some* pair did.
        var lastFedVideoSource: String? = null
        fun feedVideoToPump(bytes: ByteArray, boxTimeMs: Long, source: String) {
            synchronized(dispatchLock) {
                val last = lastFedVideoBoxTimeMs
                if (last != null && boxTimeMs < last) {
                    android.util.Log.w(
                        "SlingboxPlayer",
                        "[pacer] cross-path video order violation: boxTimeMs=$boxTimeMs < previous=$last (this fed by $source, previous fed by $lastFedVideoSource)"
                    )
                }
                lastFedVideoBoxTimeMs = boxTimeMs
                lastFedVideoSource = source
                videoPump?.let {
                    if (videoFramesSinceOutput.getAndIncrement() == 0) {
                        firstUnansweredVideoFrameAtMs = System.currentTimeMillis()
                    }
                    it.submit(PendingFrame(bytes))
                }
            }
        }
        var lastFedAudioBoxTimeMs: Long? = null
        // See lastFedVideoSource's own comment just above.
        var lastFedAudioSource: String? = null
        fun feedAudioToPump(bytes: ByteArray, boxTimeMs: Long, source: String) {
            synchronized(dispatchLock) {
                val last = lastFedAudioBoxTimeMs
                if (last != null && boxTimeMs < last) {
                    android.util.Log.w(
                        "SlingboxPlayer",
                        "[pacer] cross-path audio order violation: boxTimeMs=$boxTimeMs < previous=$last (this fed by $source, previous fed by $lastFedAudioSource)"
                    )
                }
                lastFedAudioBoxTimeMs = boxTimeMs
                lastFedAudioSource = source
                submitAudioToCodec(bytes)
            }
        }

        val pacer = MediaPacer(cushionUs, onBacklogExceeded = {
            // Automatic, not user-initiated like enterOrExtendControlMode()'s
            // own resyncRequested=true (which must stay instant for repeated
            // IR presses), so there's no reason it needs to react faster
            // than the same 3s cooldown debugTick's own triggers already
            // use -- this just requests the same doResync() a tap would,
            // gated by the shared cooldown so a backlog that takes more than
            // one resync's worth of recovery to actually clear can't
            // retrigger itself before that recovery finishes.
            val accepted = System.currentTimeMillis() - lastResyncAtMs > 3000
            if (accepted) resyncRequested = true
            accepted
        },
            onVideoSubmit = { bytes, boxTimeMs, source -> feedVideoToPump(bytes, boxTimeMs, source) },
            onAudioSubmit = { bytes, boxTimeMs, source -> feedAudioToPump(bytes, boxTimeMs, source) },
            dispatchLock = dispatchLock
        )
        pacer.detailedLogsEnabled = detailedLogsEnabled
        mediaPacer = pacer

        keepAliveThread = Thread {
            try {
                while (running) {
                    Thread.sleep(10_000)
                    if (running) c.keepAlive()
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                // Any uncaught exception on a background thread kills the whole
                // process, not just this thread -- confirmed the hard way via a
                // SocketTimeoutException escaping a similar bare thread elsewhere.
                // keepAlive() itself is exception-safe now, but this stays broad
                // as a backstop rather than narrowly matching just what's known
                // to throw today.
                android.util.Log.e("SlingboxPlayer", "keepAlive thread error", e)
            }
        }.also { it.isDaemon = true; it.start() }

        val videoAccum = ByteArrayOutputStream()
        val audioAccum = ByteArrayOutputStream()
        // The box's own real presentation time (ms) for whatever chunk is
        // currently accumulating in videoAccum/audioAccum -- see their
        // capture points below (mediaObjectOffset == 0) and MediaPacer.submit().
        var videoFrameTimeMs = -1L
        var audioFrameTimeMs = -1L
        // Captured at the exact same moment as videoFrameTimeMs/
        // audioFrameTimeMs just above (a chunk's own first fragment), for
        // the exact same reason, one level further: packetControlModeActive
        // itself is only refreshed once per *packet*, but a single video
        // frame's own reassembly (videoAccum) can span many packets/loop
        // iterations for a large key frame -- confirmed in practice
        // (logcat32.txt, one cross-path order violation still getting
        // through even with packetControlModeActive in place) as a real,
        // if much rarer, further case of the same underlying problem:
        // packetControlModeActive could still flip true *while* a frame
        // that started accumulating beforehand was still mid-reassembly,
        // so by the time that frame actually finished and reached
        // submitVideoFrame, the flag it read there no longer matched the
        // one in effect when the frame (genuinely older content) started.
        // Freezing the decision at frame-start, the same way boxTimeMs
        // itself already is, closes that regardless of how many packets a
        // single frame's own reassembly takes.
        var videoFrameControlModeActive = false
        var audioFrameControlModeActive = false
        // Snapshotted once per main-loop iteration (right after doResync()
        // has had its chance to run for this iteration, just below), rather
        // than submitVideoFrame/submitAudioFrame reading the live
        // controlModeActive field directly on every call. Confirmed in
        // practice (logcat30.txt, the new cross-path order check actually
        // firing) as closing a real, remaining gap: readAndDemuxPacket()'s
        // own socket read can block for the length of one whole packet, so
        // controlModeActive could flip true *mid-read* -- after
        // resyncRequested was already checked (false) for this same
        // iteration, so doResync() won't run again until the *next* one.
        // Entries from the packet that was already mid-flight when that
        // happened would then see controlModeActive=true and go straight to
        // the direct-feed path (now, this instant), while the pacer's own
        // backlog from *before* the tap -- genuinely older, lower boxTimeMs
        // content -- doesn't get drained until doResync() finally runs on
        // the *next* iteration, landing in videoPump/audioPump *after*
        // something newer already got there first. Freezing this flag for
        // the whole iteration means a packet that was already in flight
        // when the tap happened keeps going through the pacer, same as
        // everything already queued before it, and only packets read
        // *after* doResync() has run (so the backlog is already drained)
        // start using the new value -- the same ordering doResync() itself
        // already relies on for its own drain to be safe.
        var packetControlModeActive = controlModeActive
        var videoStarted = false
        var requireKeyFrameToStart = true
        var videoCodecReady = false
        // Diagnostic only -- see resumeVideoForSettings()'s own entry log.
        var resumeVideoForSettingsCallCount = 0
        // True once a key frame has been fed to the *current* codec instance
        // since it was last (re)started -- i.e. since the decoder last had a
        // guaranteed-valid reference picture to decode against. Starts true
        // because the ordinary cold-start/doResync() paths both already
        // require a real key frame before ever calling submitVideoFrame at
        // all (see handleCompleteVideoFrame's own videoCodecReady gate and
        // dropToLatestKeyFrameIfBuffered()), so there's nothing to guard
        // there. Set false only by resumeVideoForSettings()'s FAST path, and
        // only when it has no cached key frame to feed first: it then feeds
        // whatever arrives next -- delta frame or key frame alike -- with no
        // reference of its own yet (see its own comment). Confirmed in
        // practice (logcat50/51/52.txt) as more than
        // just "visibly corrupted for a few frames" on at least one real
        // device: a delta frame decoded with no reference there produces NO
        // output callback AT ALL, not a corrupted one, for as long as it
        // takes a genuine key frame to arrive (observed once: 11 real
        // seconds) -- yet submitVideoFrame()'s own videoPtsMatcher.push()
        // still runs unconditionally for every one of those frames, so by
        // the time a real output finally does arrive, the matcher is
        // carrying a long backlog of pushes with no matching pops. Its pop()
        // then keeps handing out that backlog's own stale, real (not
        // fabricated) entries one at a time for every subsequent genuinely-
        // current frame, for as long as it takes to drain -- which is
        // exactly the "visually/audibly in sync, but avOffsetSec reads a
        // huge, slowly-recovering number" report this field exists to fix.
        // See submitVideoFrame()'s own use of this flag for the fix itself.
        var sawDecodableReferenceSinceCodecStart = true
        // True for the whole window between pauseVideoForSettings() and
        // resumeVideoForSettings() -- distinct from videoCodecReady/
        // requireKeyFrameToStart, which a real keyframe arriving during
        // that window could otherwise satisfy on their own (requireKeyFrameToStart
        // may well already be false, left over from before the pause),
        // triggering initVideoCodecFromFirstFrame to configure a codec
        // against whatever the surface reference happens to be *right
        // then* -- which, while Settings is still open, is either stale or
        // invalid. Checked first thing in the video branch below to skip
        // all video handling entirely until resumeVideoForSettings()
        // explicitly says otherwise.
        //
        // Starts true if Settings is open already, i.e. this is a reconnect
        // that happened behind it, with no surface to show video on.
        var videoSettingsPaused = settingsPending
        // Set when a change of settings needs a new stream connection, checked
        // in the main loop.
        var streamReopenNeeded = false
        // codec.start() succeeding (see initVideoCodecFromFirstFrame) doesn't
        // guarantee it ever actually decodes anything -- e.g. if SPS/PPS
        // extraction from the first key frame failed below, some decoders
        // never produce a single output frame from the in-band parameter
        // sets alone. The test card has to stay up until a frame is really
        // rendered (setupVideoCodec's onOutputBufferAvailable), not just
        // until the codec is technically running -- reset per session since
        // it's a class field, not a local.
        firstVideoFrameRendered = false
        // One-shot, early-session re-anchor -- see MediaPacer.rebaseOffset()'s
        // own comment for the evidence (logcat.txt, logcat1.txt) that the
        // anchor established from whichever item happens to submit first in
        // a session can bake in a one-time bias large enough to pin the
        // slow corrector at its own cap for 20+ seconds, that a later
        // resync (a tap, confirmed in practice as reliably producing a much
        // smaller residual) then fixes just by re-anchoring. 4s is a guess
        // at "comfortably after the first real frame has rendered and
        // basic startup dynamics have begun, but before the corrector's own
        // climb (seen taking ~6-10s to reach its cap) gets very far" --
        // captures `pacer` directly (not mediaPacer?), so a stale callback
        // left over from a session that already ended/restarted just
        // no-ops against the old, by-then-irrelevant instance.
        //
        // The 4s delay used to be measured from pacer construction (a few
        // lines up) instead of from the actual event its own reasoning
        // describes ("after the first real frame has rendered") --
        // confirmed in practice (logcat18.txt) as a real bug: whenever
        // LOGIN/key-exchange/stream-open negotiation alone takes longer
        // than 4s (observed: ~7.6s in that capture), this fired into a
        // still-empty pacer (offsetUs already null, so rebaseOffset() was
        // a pure no-op) well before anything had even established the
        // one-time-biased anchor this exists to fix -- leaving that
        // session's real bias never corrected for its entire run
        // (avOffsetSec pinned ~0.5-0.7s, corr pinned at its own +600ms
        // cap, for 30+ seconds straight with no tap to fix it). Polling
        // for firstVideoFrameRendered first (reset just above, so this
        // genuinely reflects *this* session, not a stale value from the
        // last one), bounded so an audio-only session (which never sets
        // it) doesn't poll forever, ties the 4s delay to the event it was
        // always meant to follow instead of to session setup's own,
        // highly variable duration.
        var rebaseWaitedMs = 0
        fun scheduleRebaseAfterFirstFrame() {
            if (firstVideoFrameRendered) {
                uiHandler.postDelayed({ pacer.rebaseOffset() }, 4000)
            } else if (rebaseWaitedMs < 15000) {
                rebaseWaitedMs += 250
                uiHandler.postDelayed({ scheduleRebaseAfterFirstFrame() }, 250)
            }
            // Past 15s with no video at all (audio-only session, or video
            // that genuinely never started) -- give up silently. The bias
            // this targets is specifically video's own first-frame
            // reassembly cost, so there's nothing to fix if that never
            // happened.
        }
        scheduleRebaseAfterFirstFrame()
        bytesReceivedTotal = 0L
        lastRateSampleAt = 0L
        lastRateSampleBytes = 0L
        lastDisplayedRateKbps = 0.0
        videoFramesReceivedTotal = 0L
        lastRateSampleVideoFrames = 0L
        lastDisplayedVideoFps = 0.0
        audioBytesReceivedTotal = 0L
        lastRateSampleAudioBytes = 0L
        lastDisplayedAudioRateKbps = 0.0
        videoPtsMatcher.clear()
        audioPtsMatcher.clear()
        audioPositionTracker.reset()
        lastRenderedVideoPtsMs = -1L
        // A fresh session always has a valid, just-created surface to
        // render to by now (PlayerActivity's own SurfaceView, laid out
        // well before any network data arrives) -- reset here regardless
        // of how this got left from whatever the previous session (if
        // any) was doing, same reasoning as the other sessions-start
        // resets just above.
        videoSurfaceGone = false
        // Wall-clock time a video frame last genuinely started
        // (mediaObjectOffset == 0 on the video stream) -- not updated by a
        // lone continuation fragment that never completes into a real
        // frame, so a stray/incomplete fragment can't silently suppress
        // "No video" on its own. Covers both "never had video this
        // session" (starts at session start, so a long-enough gap before
        // the very first frame already counts) and "video stopped
        // partway through" (e.g. the source device was powered off via
        // IR, confirmed in practice -- audio keeps flowing, video just
        // stops) with the same one check, rather than treating the two as
        // separate cases.
        var lastVideoPacketAt = System.currentTimeMillis()
        // A short grace period (rather than reacting the instant a video
        // frame is late) avoids flapping the test card on ordinary jitter
        // between frames, or on normal startup latency before the very
        // first key frame arrives.
        val videoStallTimeoutMs = 2000L
        var noVideoShown = false

        // Two reasons pacing can be bypassed, frames going straight to the
        // codec as soon as they're reassembled: "Controlling mode" set to
        // Always, or controlModeActive (a temporary, automatic one -- see its own
        // field comment). Takes controlModeActiveAtStart as a parameter,
        // not read from packetControlModeActive/controlModeActive directly
        // -- see videoFrameControlModeActive's own field comment for why a
        // frame's own reassembly can span long enough that even the
        // per-packet snapshot isn't late enough to catch every case.
        fun submitVideoFrame(bytes: ByteArray, isKeyFrame: Boolean, boxTimeMs: Long, controlModeActiveAtStart: Boolean) {
            // See sawDecodableReferenceSinceCodecStart's own field comment.
            // Every frame fed to the decoder before this one was fed with no
            // guaranteed reference picture, so on a device where that
            // produces no output callback at all (confirmed in practice),
            // none of their own videoPtsMatcher pushes below will ever be
            // popped -- left in place, this frame's (the first genuinely
            // decodable one's) own eventual real output would instead pop
            // whichever of those stale entries happens to be oldest, not its
            // own. Dropping them now, right before this frame's own push,
            // is safe here specifically because nothing pushed so far has
            // been popped yet either (that's the whole problem) -- there's
            // no in-flight, already-dispatched item this could get out of
            // step with the way a mid-backlog clear elsewhere in this file
            // could. On a device where delta-without-reference decoding
            // instead produces the "visibly corrupted output for a few
            // frames" this app's other comments anticipated, this clears an
            // already near-empty (or empty) queue -- a one-time, bounded,
            // self-correcting misattribution of at most those few frames,
            // not a lasting regression.
            if (isKeyFrame && !sawDecodableReferenceSinceCodecStart) {
                videoPtsMatcher.clear()
                sawDecodableReferenceSinceCodecStart = true
            }
            // Pushed regardless of pacing, so videoPtsMatcher stays correct
            // either way -- see debugTick's measured A/V offset.
            videoPtsMatcher.push(boxTimeMs)
            if (activePacingEnabled && !controlModeActiveAtStart) {
                pacer.submitVideo(bytes, isKeyFrame, boxTimeMs)
            } else {
                // See feedVideoToPump()'s own comment -- this direct-feed
                // branch is the third of three dispatchers into videoPump
                // that all need to stay mutually exclusive and order-
                // checked against each other, not just a plain submit().
                feedVideoToPump(bytes, boxTimeMs, "direct-feed")
            }
        }

        // Audio side of the same escape hatch -- symmetric with
        // submitVideoFrame, since audio now paces through the same shared
        // queue rather than going straight to the decoder unpaced.
        fun submitAudioFrame(bytes: ByteArray, boxTimeMs: Long, controlModeActiveAtStart: Boolean) {
            audioPtsMatcher.push(boxTimeMs)
            if (activePacingEnabled && !controlModeActiveAtStart) {
                pacer.submitAudio(bytes, boxTimeMs)
            } else {
                // See feedAudioToPump()'s own comment -- same reasoning as
                // submitVideoFrame's identical branch just above, plus it
                // still gets submitAudioToCodec()'s own cap-and-trim
                // (logcat26.txt) either way.
                feedAudioToPump(bytes, boxTimeMs, "direct-feed")
            }
        }

        // The box repeats SPS/PPS inline before every key frame. Extracting them once
        // and stripping the repeated copies out of every later frame avoids the
        // decoder ever seeing a parameter set appear mid-stream. SPS/PPS are
        // submitted as an explicit input buffer flagged BUFFER_FLAG_CODEC_CONFIG
        // through the same FIFO queue the first real frame goes through right
        // after, rather than via MediaFormat's csd-0/csd-1 (which didn't reliably
        // win the ordering race against the first real frame in async callback
        // mode on at least one real device).
        //
        // Returns whether the codec actually got started. A key frame without
        // usable SPS/PPS (seen in practice: the box's own placeholder frame
        // before a source is powered on, under some decoders -- confirmed on
        // Waydroid, not reproduced on real hardware) used to still start the
        // codec and feed it that frame raw as a fallback; some decoders then
        // never produce output again even once a later, well-formed key frame
        // with real SPS/PPS arrives, permanently wedging the session (visible
        // as an endless reconnect loop, since every retry hits the exact same
        // first-frame-has-no-SPS/PPS situation and wedges the exact same way).
        // Not committing to starting the codec at all until a key frame with
        // genuine SPS/PPS shows up avoids that -- see handleCompleteVideoFrame.
        fun initVideoCodecFromFirstFrame(frameBytes: ByteArray): Boolean {
            val nals = splitAnnexBNals(frameBytes)
            val boxSps = nals.firstOrNull { it.first == 7 }?.second
            val pps = nals.firstOrNull { it.first == 8 }?.second
            if (boxSps == null || pps == null) {
                status("Key frame has no SPS/PPS yet; waiting for a usable one")
                return false
            }
            // Also used for a later FAST Settings-resume, through cachedSps.
            val spsResult = H264Sps.withoutReordering(boxSps)
            val sps = spsResult.sps
            android.util.Log.d("SlingboxPlayer", "[video] ${spsResult.note}")
            // The size stated in the video itself is the real one, whatever
            // the ASF header or our own settings say.
            if (spsResult.width > 0 && spsResult.height > 0) {
                vWidth = spsResult.width
                vHeight = spsResult.height
                lastVideoWidth = vWidth
                lastVideoHeight = vHeight
            }
            // Cached for a possible FAST Settings-resume later (see
            // resumeVideoForSettings) -- not cleared here even though this
            // function can run again later in the session (a key frame's
            // SPS/PPS don't normally change without a stream-parameter
            // change, which goes through the PARAMS_CHANGED path instead).
            cachedSps = sps
            cachedPps = pps
            // Reloaded, not taken from the session-start snapshot: this also
            // runs on return from Settings, where either may have changed.
            val fresh = AppSettings.load(this)
            setupVideoCodec(vWidth, vHeight, fresh.videoDecoder, fresh.lowLatencyHint, "initVideoCodecFromFirstFrame")
            videoCodec!!.start()
            videoCodecReady = true
            // Not "noVideoImage.visibility = GONE" here -- codec.start()
            // succeeding doesn't mean it will actually decode anything (see
            // setupVideoCodec's own onOutputBufferAvailable, which is where
            // the test card really gets hidden, on the first frame actually
            // rendered).
            if (noVideoShown) status("Video signal resumed.")
            val csd = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps
            videoPump?.submit(PendingFrame(csd, MediaCodec.BUFFER_FLAG_CODEC_CONFIG))
            return true
        }

        fun handleCompleteVideoFrame(frameBytes: ByteArray, boxTimeMs: Long, controlModeActiveAtStart: Boolean) {
            val splitNals = splitAnnexBNals(frameBytes)
            val isKeyFrame = splitNals.any { it.first == 5 }
            // Diagnostic (logcat50.txt): avOffsetSec's own two inputs were
            // already shown (via onOutputBufferAvailable's own "recovered"
            // log) to genuinely disagree by ~9s at the source the moment
            // video next renders after a FAST Settings relaunch -- so the
            // open question moved one level up the pipe: is a complete
            // video frame (this function) simply not reaching here at all
            // during that gap (a reassembly/arrival problem), or is it
            // arriving fine here but getting stuck somewhere further down
            // (pacer scheduling, CodecInputPump)? Logging every call while
            // still waiting for that first post-gap render (the same
            // lastRenderedVideoPtsMs<0 condition the other diagnostic
            // watches) answers that directly, self-limiting to exactly the
            // window in question. Gated: per-frame, so firing constantly
            // whenever lastRenderedVideoPtsMs is invalid for any length of
            // time (not just during the specific gap it was added for).
            if (detailedLogsEnabled && lastRenderedVideoPtsMs < 0) {
                android.util.Log.d(
                    "SlingboxPlayer",
                    "[video] handleCompleteVideoFrame: boxTimeMs=%d isKeyFrame=%b size=%dB videoCodecReady=%b".format(
                        boxTimeMs, isKeyFrame, frameBytes.size, videoCodecReady
                    )
                )
            }
            if (!videoCodecReady) {
                // Only an actual key frame can carry SPS/PPS at all (that's
                // an H.264 structural fact, not a quirk of this box) -- a
                // delta frame arriving before the codec is up can't help,
                // so just drop it and wait for the next key frame instead
                // of attempting (and failing) extraction on it.
                if (!isKeyFrame || !initVideoCodecFromFirstFrame(frameBytes)) return
            }
            // Always stripped now: the codec is never started without
            // confirmed SPS/PPS (see above), so every frame reaching here
            // has already had its own inline copies extracted and sent once
            // as BUFFER_FLAG_CODEC_CONFIG -- feeding them again inline would
            // be the exact "parameter set appears mid-stream" case the
            // stripping exists to avoid.
            val toSend = buildAnnexB(splitNals, excludeTypes = setOf(7, 8))
            // See cachedKeyFrameBytes's own field comment. Refreshed here,
            // not just once at cold start like cachedSps/cachedPps -- the
            // whole point is feeding resumeVideoForSettings() the *most
            // recent* reference available, not the session's first one.
            if (isKeyFrame && toSend.isNotEmpty()) cachedKeyFrameBytes = toSend
            if (toSend.isNotEmpty()) submitVideoFrame(toSend, isKeyFrame, boxTimeMs, controlModeActiveAtStart)
        }

        // Tap-to-resync: jump to the latest key frame already sitting in the
        // pacer's backlog (common when pacing has let the network run ahead of
        // real-time playback), if there is one. If there isn't, do nothing at
        // all -- previously this always fell back to dropping everything and
        // waiting for a fresh key frame from the network, which could take up
        // to a full key-frame interval and was needless disruption for a tap
        // that has nothing to actually jump to.
        fun doResync() {
            lastResyncAtMs = System.currentTimeMillis()
            // See their own field comments -- a resync is exactly the kind
            // of event that can legitimately flip which direction corr
            // needs to move next, and/or genuinely need full strength right
            // away, so the reversal-damping in debugTick shouldn't treat
            // that flip as overshoot from its own momentum, nor stay
            // damped down from whatever happened before this resync.
            lastRawCorrectionStepSign = 0
            correctionDampingFactor = 1.0
            if (!activePacingEnabled && !controlModeActive) {
                // Pacing is off and control mode isn't active either --
                // frames already bypass MediaPacer entirely (see
                // submitVideoFrame/submitAudioFrame above), so its own
                // queue is guaranteed to always be empty; there's nothing
                // in it to jump to or hand off. Only the pumps' own
                // already-dispatched backlog and the AudioTrack hardware
                // buffer can still hold anything worth clearing here.
                // controlModeActive's own bypass is temporary, not
                // permanent like this one -- it gets its own handling
                // further down instead, since whatever was already queued
                // in the pacer from *before* control mode started doesn't
                // just disappear the way it does here.
                lastResyncKind = "drop backlog"
                videoAccum.reset()
                audioAccum.reset()
                pacer.reset()
                // See restartVideoForFormatChange()/pauseVideoForSettings()'s
                // own identical pairing with reset() -- a whole-queue
                // discard removes the *newest* matcher entries (anything
                // older has already been dispatched and popped by the
                // decoder's own output callback), unlike
                // dropToLatestKeyFrameIfBuffered()'s own partial discard
                // just below (dropOldest(), for the prefix it drops).
                videoPtsMatcher.dropNewest(pacer.lastDroppedVideoCount)
                audioPtsMatcher.dropNewest(pacer.lastDroppedAudioCount)
                // Dropped frames here were already pushed to these matchers
                // (submitVideoFrame/submitAudioFrame run before the pump
                // ever sees them) but will now never reach the matching
                // onOutputBufferAvailable to be popped -- left uncleared,
                // every later pop would return a stale entry forever, not
                // just until the next one arrives. dropNewest() with the
                // pump's own reported count removes exactly those and
                // leaves any already-in-flight (mid-decode) entries alone
                // -- see PtsMatcher.dropNewest()'s own comment for why
                // that direction matters.
                videoPtsMatcher.dropNewest(videoPump?.clear() ?: 0)
                audioPtsMatcher.dropNewest(audioPump?.clear() ?: 0)
                try {
                    audioTrack?.flush()
                } catch (_: Exception) {
                }
                // audioPositionTracker is deliberately NOT reset here --
                // see its own call site comment a few branches down for
                // why that would be actively wrong, not just unnecessary.
                videoStarted = false
                requireKeyFrameToStart = true
                status("Resynced: dropped backlog.")
                return
            }
            // Either pacing is genuinely on, or controlModeActive is
            // bypassing it temporarily (see its own field comment) -- in
            // both cases the pacer's queue can genuinely hold something
            // worth jumping to right now (controlModeActive doesn't
            // retroactively empty whatever was already queued from
            // *before* it started), so always check for a buffered key
            // frame first regardless of which one brought us here.
            if (!pacer.dropToLatestKeyFrameIfBuffered()) {
                // Nothing to jump to in the pacer's own queue -- still
                // worth draining the deliberate buffer cushion (see
                // MediaPacer's cushionUs) quickly rather than doing
                // nothing, so a tap/keypress resync recovers that added
                // latency even without a key frame to jump ahead to.
                lastResyncKind = "draining"
                // This branch previously logged nothing at all -- it's the
                // overwhelmingly common one (see below), so every episode of
                // it was invisible in logcat even though the UI showed
                // "draining" constantly. See debugTick's own [tick] log for
                // what avOffsetSec/backlog looked like right before this.
                android.util.Log.d("SlingboxPlayer", "[resync] draining (no keyframe buffered)")
                // fastDrainBuffer(), not reset() -- switched back per the
                // user's explicit request: reset() drops the backlog
                // outright, and every dropped video frame is a forced
                // decoder restart with no reference picture -- visibly
                // corrupted/glitchy output, not just a brief pause, which
                // turned out to be more disruptive in practice than the
                // thing it was trying to avoid. fastDrainBuffer() instead
                // dispatches whatever's queued back-to-back, unpaced --
                // nothing is dropped, so no data loss and no forced-restart
                // glitching, at the cost of asking the decoder to get
                // through that backlog faster than real time for a moment.
                // (fastDrainBuffer() was swapped OUT for reset() earlier
                // this project specifically because it seemed to "never
                // actually resolve" -- confirmed firing dozens of times
                // back-to-back in one short clip -- but that was before
                // the dispatch thread's own head-of-line-blocking bug was
                // found and fixed (see DISPATCH_SLICE_MS's own comment):
                // a thread stuck asleep for an unrelated item's wait would
                // produce exactly that "keeps re-tripping" symptom on its
                // own, with or without fastDrainBuffer() in the picture, so
                // that old evidence may not actually indict this choice.
                // Worth watching whether it still happens now that that's
                // fixed; a less disruptive, more selective/less frequent
                // form of dropping is still worth revisiting later if it
                // does.
                //
                // rebaseOffsetOnceDrained() (not reset()'s own immediate
                // offsetUs=null) keeps the useful half of what reset() did
                // -- re-anchoring the clock so a genuine source-side stall
                // doesn't leave later items measured against a permanently
                // stale anchor -- without also clearing the backlog, AND
                // without the video-jumps-back-and-forth bug an immediate
                // rebaseOffset() caused here specifically (see its own
                // comment for why the timing matters when it's paired with
                // fastDrainBuffer() like this).
                //
                // Deferred to just below the vPendingBeforeClear check now
                // (see its own comment for why), not run here immediately --
                // this used to run first, which while controlModeActive (see
                // the branch below) meant pendingCount was then measured
                // *after* this had already dumped the pacer's whole backlog
                // into videoPump -- a burst this resync itself just caused,
                // not a pre-existing bottleneck, but indistinguishable from
                // one by that check, which then "cleared" it right back out
                // again. Confirmed in practice (logcat25.txt) as a real
                // decode-corruption source: whatever just got fed in was
                // mid-GOP, so wiping it out broke the reference chain for
                // the next delta frame the same way the comment just below
                // already warns dropping anything here normally would.
                // A decode-side bottleneck (see debugTick's own
                // avOffsetSec-driven trigger) backs up *here* -- in
                // videoPump's own pending-frame queue, not in the pacer's
                // queue at all, since the pacer dispatches its own items
                // on schedule regardless of whether the decoder can
                // actually keep up with them afterward. Audio is
                // deliberately untouched here, unlike the other two
                // branches -- this bottleneck is specifically a
                // video-decode one.
                //
                // Only actually dropped if pendingCount already looks like
                // a genuine bottleneck (double digits), not unconditionally
                // on every resync through this branch -- this branch is the
                // overwhelmingly common one a plain tap hits, where
                // pendingCount is normally 0-a-few (ordinary async pipeline
                // depth, not a backlog), and dropping even a couple of
                // undecoded delta frames out of a GOP sequence breaks the
                // reference-frame chain for whatever gets fed next, which
                // is visible corruption, not a quiet no-op -- confirmed in
                // practice as a real, avoidable source of the video
                // glitches seen on tap. A genuine bottleneck (the case this
                // was actually written for) still gets caught and cleared.
                val vPendingBeforeClear = videoPump?.pendingCount ?: 0
                //
                // requireKeyFrameToStart is explicitly set false here, not
                // left alone -- it starts true for the whole session (see
                // its own declaration) and nothing in the normal "a real
                // key frame arrived, playback started" path ever clears
                // it, since videoStarted being true already skips past
                // the check that reads it. So on a fresh session (no
                // Settings round-trip or resync yet), it's still sitting
                // at that initial true, and merely resetting videoStarted
                // to false here (without also clearing this) silently
                // re-arms exactly the "wait for a guaranteed-clean key
                // frame" gate this comment is about avoiding. Confirmed in
                // practice as a real regression from leaving this alone:
                // an ordinary tap/resync (control mode's own trigger --
                // see enterOrExtendControlMode()) has nothing buffered
                // here the overwhelming majority of the time regardless
                // of any real backlog, so re-arming that gate froze video
                // on every tap until the box's own next key frame arrived
                // (which is also why it stopped happening after a Settings
                // round-trip -- that path's own resume logic happens to
                // clear this flag as a side effect). Accepting whatever
                // comes in next immediately, delta frame or key frame
                // alike, is NOT the same "no reference picture" tolerance
                // "Fast video relaunch" needs elsewhere (this comment used
                // to claim it was, incorrectly) -- that path actually tears
                // down and recreates the decoder, so a delta frame genuinely
                // has no reference yet there. Here, the decoder itself is
                // never touched: this branch doesn't drop anything from the
                // pacer (fastDrainBuffer()) or, in the ordinary case,
                // videoPump either (see pendingCount's own gating a few
                // lines up), so every frame this decoder has ever been fed
                // is still exactly the sequence it expects -- the next
                // delta frame's reference is intact. requireKeyFrameToStart
                // =false here is just correct, not a tolerated glitch.
                //
                // videoAccum.reset()/videoStarted=false used to run
                // unconditionally here, discarding whatever NAL fragments
                // were mid-accumulation for the one frame arriving at the
                // exact moment the tap landed, with no way to resume a
                // partial frame afterward -- reasoned at the time as "a
                // small, likely-unavoidable drop" since a later frame
                // referencing that specific discarded one would glitch.
                // Confirmed in practice (logcat21.txt) as actually
                // avoidable, not unavoidable, once the bigger drops above
                // (dispatch-order violations, duplicate-queue items) were
                // fixed: with those gone, this was the one thing left
                // turning *every* tap into a glitch, even though this
                // branch's own reasoning a few lines up already argues
                // nothing about the decode pipeline needs resetting in the
                // common case ("every frame this decoder has ever been fed
                // is still exactly the sequence it expects") -- dropping
                // the in-flight fragment here contradicted that. Now gated
                // on the exact same vPendingBeforeClear>10 condition as
                // the videoPump-clear just below: a genuine backlog means
                // the reference chain for whatever gets fed next may not
                // be trustworthy anyway, so discarding the in-flight
                // fragment too costs nothing extra there -- but the
                // overwhelming majority of taps have no such backlog, and
                // for those, the fragment just keeps assembling normally,
                // completing at its own next natural frame boundary
                // exactly as if this resync never happened.
                //
                // dropNewest(), not clear() -- see PtsMatcher.dropNewest()'s
                // own comment. Confirmed in practice as a real, compounding
                // bug when this used a wholesale clear() instead: this
                // branch is the overwhelmingly common one control mode's
                // frequent resyncs hit (see its own comment above), so
                // every IR press nudged the measured A/V offset a little
                // further off, compounding into several seconds of drift
                // over a session with heavy use -- even though real
                // playback stayed close to correct the whole time.
                // Was silent before -- see this branch's own comment a few
                // lines up for why this is the one remaining place here
                // that can still genuinely break the reference chain
                // (requireKeyFrameToStart stays false right after this
                // regardless). Logging it (added earlier) is what caught
                // the real mechanism: confirmed in practice (logcat31.txt)
                // that this fires not because the decoder is genuinely
                // stuck, but because of this exact branch's own doing a
                // moment earlier -- two taps close together both take this
                // "draining" path, and the first one's own drainAndDispatchNow()
                // burst (see controlModeActive's own branch below) hadn't
                // finished feeding videoPump by the time the second tap's
                // own vPendingBeforeClear got measured, reading a pendingCount
                // that was only ever transiently high from that burst, not
                // from a genuine decode-throughput shortfall. Clearing it
                // then discarded a real, mid-GOP chunk of exactly the
                // backlog this resync itself just went to the trouble of
                // delivering -- the actual cause of the "rare now, but
                // still there" corruption report. Gated on !controlModeActive
                // now: this check's own "genuine bottleneck" premise only
                // holds for the ordinary, non-control-mode case it was
                // originally written for (ordinary paced playback falling
                // behind over real time, not a single tap's own deliberate,
                // self-resolving burst) -- during control mode, a transient
                // pendingCount spike right after a drain is expected, not a
                // fault, and naturally drains back down on its own with
                // nothing more being added to videoPump beyond real-time
                // pace from here on.
                if (!controlModeActive && vPendingBeforeClear > 10) {
                    android.util.Log.w("SlingboxPlayer", "[resync] draining: genuine video backlog ($vPendingBeforeClear pending), clearing videoPump")
                    videoAccum.reset()
                    videoPtsMatcher.dropNewest(videoPump?.clear() ?: 0)
                    videoStarted = false
                }
                // Unconditional whenever controlModeActive is the reason
                // we're here (unlike the vPendingBeforeClear-gated clear
                // just above, a separate, decoder-input-level concern) --
                // confirmed in practice (logcat33.txt) as a real, remaining
                // gap in videoFrameControlModeActive/audioFrameControlModeActive's
                // own fix: a frame whose reassembly started *before* this
                // tap correctly keeps going through the pacer (that fix's
                // whole point), but if it's still mid-reassembly right now,
                // it won't actually reach pacer.submit() until however many
                // more packets later it finally completes -- by then,
                // drainAndDispatchNow() below has already drained and
                // handed off everything that *was* sitting in the pacer,
                // and newer, direct-fed content is already flowing past it.
                // This now-late straggler then lands in the pacer's queue
                // behind nothing, gets dispatched on its own normal
                // schedule by this class's own dispatch thread, and reaches
                // videoPump/audioPump *after* that already-newer content --
                // the exact cross-path reordering this whole mechanism
                // exists to prevent, just moved one step later instead of
                // actually closed. Discarding it here (same as the other
                // two resync branches already do unconditionally) means
                // there's nothing left to straggle: the decoder's own
                // reference chain is untouched either way, since it never
                // saw this fragment at all.
                if (controlModeActive) {
                    // Logged only when there's actually something to discard
                    // -- added to chase a user report of very minor, visual
                    // corruption (a frame or two) on keypresses, this being
                    // the one place in this branch that can silently drop a
                    // video frame. Confirmed in practice (logcat43.txt) as
                    // the actual cause, not just a suspect: this fires on
                    // nearly every single tap during active playback
                    // (independent of any cushion ramp or network stall --
                    // audio spd reads 100% just as often as it doesn't),
                    // each time discarding a real, substantial fragment
                    // (hundreds of bytes to several KB, not noise). How
                    // often a tap actually lands mid-fragment, and how much
                    // of the frame is lost when it does, both scale with
                    // how many ~3000-byte wire fragments a single frame
                    // spans -- i.e. with bitrate at a fixed frame rate, not
                    // with anything resync- or ramp-related. Still the
                    // accepted trade-off from logcat33.txt (discarding here
                    // beats letting a late straggler reorder behind newer
                    // content), not something this logging changes -- it's
                    // diagnostic only, kept so the trade-off's own real cost
                    // stays visible rather than silent.
                    val discardedVideoBytes = videoAccum.size()
                    val discardedAudioBytes = audioAccum.size()
                    if (discardedVideoBytes > 0 || discardedAudioBytes > 0) {
                        android.util.Log.d(
                            "SlingboxPlayer",
                            "[resync] draining: discarding mid-reassembly fragment (video=%dB, audio=%dB), audio spd=%d%%".format(
                                discardedVideoBytes, discardedAudioBytes, currentAudioPlaybackSpeedPercent
                            )
                        )
                    }
                    videoAccum.reset()
                    audioAccum.reset()
                    videoStarted = false
                }
                // Only now, with any genuine pre-existing bottleneck already
                // measured and cleared above, is it safe to actually deliver
                // this resync's own catch-up batch -- see this block's own
                // comment further up for why the order matters.
                if (controlModeActive) {
                    pacer.drainAndDispatchNow()
                } else {
                    pacer.fastDrainBuffer()
                    pacer.rebaseOffsetOnceDrained()
                }
                requireKeyFrameToStart = false
                return
            }
            lastResyncKind = "skip to keyframe"
            videoAccum.reset()
            audioAccum.reset()
            // Separate from (and in addition to) whatever
            // dropToLatestKeyFrameIfBuffered() just discarded from the
            // pacer's own queue just above -- these pumps can independently
            // hold stale, already-dispatched-by-the-pacer frames from
            // *before* the backlog that triggered this resync even built
            // up. Counts captured here, used below.
            val videoPumpCleared = videoPump?.clear() ?: 0
            val audioPumpCleared = audioPump?.clear() ?: 0
            // Discards whatever already-decoded audio is still sitting in
            // the AudioTrack's own hardware buffer from before the jump --
            // a separate, later stage than audioPump?.clear() above (which
            // only discards not-yet-decoded input). This pacer doesn't
            // schedule against AudioTrack's playback position at all (see
            // MediaPacer's own class doc for why), so flush()'s exact
            // position-tracking behavior across devices doesn't affect
            // pacing -- but audioPositionTracker (added later, for
            // debugTick's measured A/V offset) does read that position,
            // so it's NOT moot for that purpose -- see the comment just
            // below, where this bit it in practice.
            try {
                audioTrack?.flush()
            } catch (_: Exception) {
            }
            // Same reasoning as the pacing-off branch above -- everything
            // dropToLatestKeyFrameIfBuffered() just discarded from the
            // pacer's own queue was already pushed to these matchers too.
            // The exact counts are known here (the pacer just computed
            // them, splitting what it dropped by stream) and the *kept*
            // items (from the jumped-to key frame onward) were ALSO
            // already pushed -- a wholesale clear() would wrongly discard
            // those too, permanently desyncing every future pop.
            // dropOldest() removes precisely the pacer-discarded ones (the
            // oldest entries) and leaves the kept ones' entries in place.
            // dropNewest() then separately accounts for whatever was ALSO
            // just cleared from the pumps above. Strictly, those entries sit
            // *between* the ones in the decoder and the ones the pacer held,
            // not at the newest end, so the frames already in flight can get
            // slightly wrong timestamps here. The total count stays right,
            // so every frame submitted later is paired correctly again.
            videoPtsMatcher.dropOldest(pacer.lastDroppedVideoCount)
            audioPtsMatcher.dropOldest(pacer.lastDroppedAudioCount)
            videoPtsMatcher.dropNewest(videoPumpCleared)
            audioPtsMatcher.dropNewest(audioPumpCleared)
            // audioPositionTracker itself is deliberately NOT reset here,
            // unlike the matchers just above -- AudioTrack.flush() does
            // NOT reset the frame-position counter getTimestamp() (and
            // getPlaybackHeadPosition() before it) reports: per Android's
            // own documented semantics, that counter reflects cumulative
            // frames actually played since the track was created, and
            // flush() only discards queued-but-not-yet-played data -- it
            // keeps right on counting from its old value regardless.
            // Resetting THIS tracker's own framesWritten to 0 here while
            // the real device counter kept its true (large, however long
            // the track had already been running) value is exactly what
            // produced huge, bogus measured-offset jumps confirmed in
            // practice (+150s, +300s) -- every later estimatePtsAtFrame()
            // call matched the device's real, large framePosition against
            // entries that all started back near frame 0, extrapolating a
            // wildly inflated result. Leaving it alone here means it just
            // keeps tracking the same ongoing count the device itself
            // does, which stays correct across a flush() -- only a brand
            // new AudioTrack instance (runSession's own per-session reset)
            // actually starts a fresh count at 0.
            videoStarted = false
            // The jumped-to key frame is already queued and will display on its
            // own; the *live* network reception is wherever it happens to be, with
            // no guarantee that's a frame boundary. So even after a jump, still
            // wait for the next clean mediaObjectOffset==0 boundary before
            // resuming accumulation -- just without requiring it to be a key
            // frame specifically, since a good one is already in hand.
            requireKeyFrameToStart = false
            if (controlModeActive) {
                // Hand the just-kept tail to the pumps directly, right now,
                // instead of leaving it in the pacer's own queue for its
                // dispatch thread (which doesn't know or care about
                // controlModeActive at all) to send out later on its own
                // schedule -- that would race the direct-feed path
                // controlModeActive routes everything else through for the
                // rest of its duration (see controlModeActive's own field
                // comment). This used to instead discard the tail outright
                // and force a wait for a brand new key frame from the
                // network -- confirmed in practice (logcat23.txt) that
                // traded the original race (logcat22.txt, "huge video
                // glitches on every tap") for a worse regression: a
                // playback freeze on every single tap, since a fresh key
                // frame can take up to a full keyframe interval to arrive.
                // drainAndDispatchNow() dispatches items in the same
                // ascending-pts order poll() would have, through the exact
                // same onVideoSubmit/onAudioSubmit calls the dispatch
                // thread itself would have made -- see its own comment for
                // why going through those (rather than the pumps directly)
                // matters.
                pacer.drainAndDispatchNow()
            }
            status("Resynced: jumped to a buffered key frame.")
        }

        // Releases just the video decoder (codec/pump/callback thread),
        // leaving the control connection, audio decode/playback, and this
        // very demux loop completely untouched. Called from two places:
        // proactively, via videoTeardownRequested (checked in the main
        // loop below), triggered by the Settings button's own click
        // listener before SettingsActivity even starts -- the normal path
        // now, confirmed necessary since reacting afterward isn't fast
        // enough on at least one real device (see videoTeardownRequested's
        // own field comment); and defensively, at the top of
        // resumeVideoForSettings(), in case that proactive attempt's
        // bounded wait timed out before this got a chance to run. Runs
        // here either way, on this session's own thread, so it never races
        // the main thread's own use of these same fields.
        fun pauseVideoForSettings() {
            videoPump?.clear()
            videoPump = null
            // stop()/release() are posted onto videoCodecHandler itself --
            // the SAME thread that runs this codec's own onInputBuffer/
            // onOutputBufferAvailable callbacks -- rather than called
            // directly here on the session thread, and this call waits
            // (bounded) for that posted work to actually finish before
            // doing anything else below. MediaCodec is explicitly not
            // thread-safe for concurrent calls from two different threads,
            // and calling stop() here directly used to do exactly that:
            // confirmed via logcat as a real failure on at least one
            // device, where an onOutputBufferAvailable call already queued
            // on videoCodecHandler fired its own releaseOutputBuffer() at
            // the same moment this thread called stop(), corrupting the
            // hardware codec -- notably, before Settings' own window even
            // started covering anything, so not the surface-abandonment
            // race fixed earlier at all; a distinct, longer-standing bug
            // in this teardown path itself. Posting to videoCodecHandler
            // guarantees strict ordering: Handler processes one message at
            // a time, so this can never run while that thread is still
            // inside (or has yet to run) an already-queued callback for
            // the same codec instance.
            val codec = videoCodec
            val handler = videoCodecHandler
            if (codec != null && handler != null) {
                val latch = java.util.concurrent.CountDownLatch(1)
                handler.post {
                    try { codec.stop() } catch (_: Exception) {}
                    try { codec.release() } catch (_: Exception) {}
                    latch.countDown()
                }
                try {
                    latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                }
            }
            videoCodec = null
            videoCodecThread?.quitSafely()
            videoCodecThread = null
            videoCodecHandler = null
            videoCodecReady = false
            videoStarted = false
            videoAccum.reset()
            videoSettingsPaused = true
            // Exact here, unlike doResync()'s own clear() of the same
            // matcher: the whole codec and its callback thread are torn
            // down above, so there's no risk of an in-flight frame's output
            // firing late against entries pushed for whatever comes next.
            videoPtsMatcher.clear()
            // Same reasoning as restartVideoForFormatChange()'s own
            // identical call -- a PARAMS_CHANGED resume through this same
            // pause can change resolution too, and mediaPacer's own queue
            // needs purging for exactly the same reason (see its reset()'s
            // own comment), not just videoPump/videoPtsMatcher above.
            mediaPacer?.let { pacer ->
                pacer.reset()
                audioPtsMatcher.dropNewest(pacer.lastDroppedAudioCount)
            }
            // See restartVideoForFormatChange()'s own identical call for
            // why this is needed right alongside pacer.reset() above, not
            // just for a PARAMS_CHANGED resolution change specifically --
            // this runs on every Settings visit, FAST or not.
            audioAccum.reset()
            // Video genuinely stops rendering anything new for however
            // long Settings stays open, plus however long it then takes
            // to reach the next real key frame on return (longer still if
            // "Fast video relaunch" is off, the default -- see its own
            // Settings comment) -- audio keeps playing the whole time
            // completely undisturbed (see this function's own doc
            // comment). Left at its old value, debugTick's measured A/V
            // offset would -- correctly, but misleadingly -- report
            // however many real seconds passed as a lag, since that
            // old frame genuinely is that stale. Confirmed in practice as
            // actively harmful, not just a cosmetic display glitch: once
            // past the resync-trigger threshold, that stale reading
            // repeatedly fires the decode-lag resync (see debugTick's own
            // avOffsetSec check), and each one disrupts video just enough
            // to delay the next real frame from rendering -- which is the
            // one thing that would otherwise refresh this value and let
            // the reading recover on its own -- so it gets stuck
            // retriggering itself instead of settling, visibly jerkier
            // each time. -1 reads as NaN (unavailable) to every consumer
            // of this value until a real frame renders again and sets a
            // fresh one, rather than a real-but-stale number.
            lastRenderedVideoPtsMs = -1L
        }

        // Re-arms video after a pauseVideoForSettings(), on this same
        // thread, one of two ways depending on mode:
        // - FAST: Settings closed without changing anything stream-
        //   affecting. With "Fast video relaunch" on, reuses the cached
        //   SPS/PPS and last key frame to restart the decoder immediately,
        //   then feeds it whatever arrives next, key or delta frame alike.
        //   The frames between the cached key frame and the present are
        //   missing, so the picture can be corrupted until the next real key
        //   frame. With the setting off, or nothing cached, falls back to the
        //   same wait for a real key frame as PARAMS_CHANGED.
        // - PARAMS_CHANGED: Settings was saved with a different stream
        //   parameter -- sends a fresh SET_VIDEO_PARAMETERS over the
        //   still-alive control connection first (no relogin needed, see
        //   SlingboxClient.setVideoParameters), then falls back to the
        //   normal cold-start path: wait for the next real key frame and
        //   extract fresh SPS/PPS from it, exactly like a brand new
        //   session would, since the box may now be sending a different
        //   resolution.
        fun resumeVideoForSettings(mode: VideoResumeMode) {
            // Diagnostic (logcat49.txt): a real, non-audible, measurement-only
            // avOffsetSec blowup (growing past 10s while vPending/aPending
            // stayed near 0 and the user confirmed actual audible A/V sync
            // stayed within a second) was traced to starting right after a
            // "nothing changed" Settings round-trip on a third device --
            // distinct from both the already-documented "decoder gets stuck"
            // FAST-relaunch failure mode and the unrelated released-surface
            // race seen on a different device in the same logcat. Logging
            // this function's own entry (mode, and how many times it's
            // actually run this session) catches a repeat/overlapping call
            // outright; activeBufferFrames/the resulting cushion duration is
            // logged too, to settle by inspection whether a jump like
            // "10.6s" is simply this session's own configured buffer depth
            // (not a bug at all) or something else entirely.
            if (detailedLogsEnabled) {
                resumeVideoForSettingsCallCount++
                android.util.Log.d(
                    "SlingboxPlayer",
                    "[video] resumeVideoForSettings(#%d) called, mode=%s, activeBufferFrames=%d, activeFrameRate=%d (cushion~%.2fs)".format(
                        resumeVideoForSettingsCallCount, mode, activeBufferFrames, activeFrameRate,
                        activeBufferFrames.coerceAtLeast(0).toDouble() / activeFrameRate.coerceAtLeast(1)
                    )
                )
            }
            // Buffer size (bufferFrames) is a purely local/global setting,
            // never sent to the box, so it was never part of
            // onActivityResult's own "did anything stream-affecting
            // change" check (that's about resolution/frameRate/etc
            // specifically) -- needs its own, independent check here,
            // unconditionally regardless of mode/FAST-vs-PARAMS_CHANGED,
            // run first since it doesn't depend on anything else this
            // function does. activeFrameRate (not frameIntervalUs, a val
            // frozen from session start) so a frame-rate change in the
            // same Settings visit is reflected too, on a best-effort
            // basis -- if PARAMS_CHANGED hasn't updated it yet this exact
            // call (that update happens a few lines down), this uses
            // whatever was active before this round-trip and
            // self-corrects on the next one.
            val freshLocalSettings = AppSettings.load(this)
            if (freshLocalSettings.bufferFrames != activeBufferFrames) {
                activeBufferFrames = freshLocalSettings.bufferFrames
                val freshFrameIntervalUs = 1_000_000L / activeFrameRate.coerceAtLeast(1)
                pacer.updateCushion(activeBufferFrames.coerceAtLeast(0) * freshFrameIntervalUs)
                // updateCushion() alone changes nothing about to be
                // dispatched: cushionUs only ever feeds into offsetUs at
                // the moment that anchor gets established (see submit()'s
                // own "if (offset == null)" branch), and a plain buffer-
                // size change doesn't null it out on its own the way a
                // format restart/reset() does. Without this, the new value
                // sat completely unused until something else happened to
                // null offsetUs later (a resync, or a full reconnect) --
                // confirmed in practice as "buffer size seems to be ignored
                // until I press Relogin", a full reconnect being exactly
                // the path that always re-establishes offsetUs fresh.
                // rebaseOffset() (same call the pacing-toggle-back-on case
                // just below already makes, for the same reason) forces
                // that re-anchor now instead of leaving it to chance.
                pacer.rebaseOffset()
            }
            // "Controlling mode" is the same kind of local-only setting,
            // with the same gap (see activePacingEnabled's own field
            // comment) -- but unlike a plain cushion-size change, its
            // ALWAYS value switches submitVideoFrame/submitAudioFrame
            // between going through this queue at all or bypassing it
            // entirely, i.e. exactly the same situation
            // controlModeActive's own escape hatch creates. Handled the
            // same way on each transition: turning pacing OFF needs
            // pacer.reset() for the same reason doResync()'s own
            // controlModeActive branch does (anything still queued here
            // would otherwise keep getting dispatched by this class's own
            // dispatch thread -- which doesn't check this flag either --
            // racing against the newly-direct-fed content); turning it
            // back ON re-anchors fresh, since whatever offsetUs was
            // tracking is likely stale after however long pacing was off.
            // activeControllingMode itself (used by enterOrExtendControlMode()
            // to decide whether NEVER should suppress it) is refreshed
            // unconditionally, regardless of whether this flip actually
            // changed activePacingEnabled -- a plain ON_INTERACTION <->
            // NEVER change, for instance, never touches pacing at all.
            activeControllingMode = freshLocalSettings.controllingMode
            val freshActivePacing = freshLocalSettings.controllingMode != AppSettings.CONTROLLING_MODE_ALWAYS
            if (freshActivePacing != activePacingEnabled) {
                val wasEnabled = activePacingEnabled
                activePacingEnabled = freshActivePacing
                if (wasEnabled && !activePacingEnabled) {
                    pacer.reset()
                    videoPtsMatcher.dropNewest(pacer.lastDroppedVideoCount)
                    audioPtsMatcher.dropNewest(pacer.lastDroppedAudioCount)
                } else if (!wasEnabled && activePacingEnabled) {
                    pacer.rebaseOffset()
                }
            }
            // Defensive: don't assume pauseVideoForSettings() already ran --
            // its usual trigger (videoTeardownRequested, from the Settings
            // button's own click listener) waits for confirmation with a
            // bounded timeout, not an unbounded one, so it isn't guaranteed
            // to have actually finished by the time this runs on every
            // device/timing. Release whatever
            // video state is still there first, unconditionally, before
            // creating anything new. This matters: creating a second
            // hardware decoder instance while an old one is still alive can
            // throw on devices that only support one concurrent instance of
            // a given codec type, and since this whole function runs
            // directly in the main loop (not inside readAndDemuxPacket's own
            // try/catch), an uncaught exception here would propagate all the
            // way up through runSession() to playThread's top-level handler
            // and tear the whole session down -- a real, concrete way the
            // intermittent "disconnects on resume" seen in practice could
            // happen, independent of whether stream parameters changed.
            // The decoder may just have been changed, so it gets a fresh start.
            videoErrorRestarts = 0
            try {
                pauseVideoForSettings()
                // pauseVideoForSettings() just released whatever codec
                // existed -- nothing can fire a stale callback against the
                // old surface anymore, so it's safe to clear this now, well
                // before the new codec created below even exists yet.
                videoSurfaceGone = false
                // pauseVideoForSettings() just set this true -- clear it
                // right away, since this function's whole job from here on
                // is re-arming video, and every path below (including the
                // cold-start fallback) needs the demux loop's video branch
                // to actually let entries through again. Previously never
                // reset anywhere: once Settings was opened once, this stayed
                // true for the rest of the session, silently dropping every
                // later video entry at the gate below -- a permanent black
                // screen with audio still playing, confirmed in practice.
                videoSettingsPaused = false
                videoCodecThread = HandlerThread("video-codec-callbacks").also { it.start() }
                videoCodecHandler = Handler(videoCodecThread!!.looper)
                if (mode == VideoResumeMode.PARAMS_CHANGED) {
                    // They describe the old stream, so a later FAST resume
                    // must not combine them with the new dimensions.
                    cachedSps = null
                    cachedPps = null
                    cachedKeyFrameBytes = null
                    val box = AppSettings.activeBox(this)
                    if (box != null) {
                        c.setVideoParameters(box.resolution, box.frameRate, box.videoBandwidth, box.videoSmoothness, box.iframeRate, box.audioBitRate)
                        // "Audio only" (0) has its own packet size, and no
                        // video in its header: both are only read when a
                        // stream is opened.
                        if ((box.resolution == 0) != (activeResolution == 0) && !isSlingerServer && !isLocalFile) {
                            streamReopenNeeded = true
                        }
                        activeResolution = box.resolution
                        activeFrameRate = box.frameRate
                        activeVideoBandwidth = box.videoBandwidth
                        activeVideoSmoothness = box.videoSmoothness
                        activeIframeRate = box.iframeRate
                        activeAudioBitRate = box.audioBitRate
                        // If resolution itself changed, the next
                        // initVideoCodecFromFirstFrame call needs to
                        // configure the decoder for the *new* dimensions,
                        // not whatever was true at session start -- see
                        // vWidth/vHeight's own comment.
                        val opt = SlingboxResolution.OPTIONS.firstOrNull { it.value == box.resolution }
                        if (opt != null && opt.width > 0) {
                            vWidth = opt.width
                            vHeight = opt.height
                            lastVideoWidth = vWidth
                            lastVideoHeight = vHeight
                        }
                    }
                } else {
                    val sps = cachedSps
                    val pps = cachedPps
                    val fresh = AppSettings.load(this)
                    // "Fast video relaunch" (Settings, off by default): restart
                    // the decoder at once with the cached SPS/PPS and last key
                    // frame, then feed it whatever arrives next. Off means
                    // always falling through to the cold-start wait instead,
                    // same as if nothing were cached at all, at the cost of a
                    // few extra seconds of black screen. Optional because at
                    // least one real device's hardware decoder got stuck this
                    // way, leaving video frozen for the rest of the session;
                    // that was seen before the cached key frame was fed first
                    // (see AppSettings.Snapshot's own comment).
                    if (sps != null && pps != null && fresh.fastVideoRelaunchEnabled) {
                        setupVideoCodec(vWidth, vHeight, fresh.videoDecoder, fresh.lowLatencyHint, "resumeVideoForSettings(FAST)")
                        videoCodec!!.start()
                        videoCodecReady = true
                        val csd = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps
                        videoPump?.submit(PendingFrame(csd, MediaCodec.BUFFER_FLAG_CODEC_CONFIG))
                        // See cachedKeyFrameBytes's own field comment. Fed
                        // straight to videoPump, same as the CSD just above
                        // -- not through submitVideoFrame()/the pacer, since
                        // there's nothing to pace against yet and no real
                        // boxTimeMs of its own to anchor offsetUs with (see
                        // MediaPacer.submit()). videoPtsMatcher still gets a
                        // push for it, though, using PtsMatcher's -1
                        // sentinel rather than a real boxTimeMs -- this
                        // frame genuinely will produce a real output
                        // callback (it's a real, self-contained key frame,
                        // not config-only data like the CSD above, which
                        // normally produces none at all), and without a
                        // matching push here that output would instead pop
                        // whatever real entry the *next* (actually current)
                        // frame pushes, shifting every later pairing by one
                        // -- the exact bug this whole investigation just
                        // fixed, reintroduced by this new path if left out.
                        // onOutputBufferAvailable's own check for this
                        // sentinel is what keeps this one frame from
                        // manufacturing a bogus avOffsetSec reading of its
                        // own despite being real, decodable content.
                        val keyFrame = cachedKeyFrameBytes
                        if (keyFrame != null) {
                            videoPtsMatcher.push(-1L)
                            videoPump?.submit(PendingFrame(keyFrame))
                        }
                        // See sawDecodableReferenceSinceCodecStart's own
                        // field comment. A successfully-cached key frame
                        // just above gives this fresh codec instance a real
                        // reference picture immediately, same as any other
                        // key frame would -- no need to wait for one to
                        // arrive over the wire first. Without one cached
                        // (e.g. Settings opened before this session ever
                        // decoded a single key frame), falls back to the
                        // old "no reference yet" tolerance.
                        sawDecodableReferenceSinceCodecStart = keyFrame != null
                        // videoStarted deliberately left false here (was
                        // `true`) -- requireKeyFrameToStart=false already
                        // lets the very next genuine frame-start entry (the
                        // mediaObjectOffset==0 branch above the videoStarted
                        // check, in the demux callback) flip it on its own,
                        // same as every other "resume without a fresh key
                        // frame" path (doResync()'s draining branch, cold
                        // start) already does -- and that's not just
                        // cosmetic consistency: that branch is also the one
                        // place videoFrameTimeMs gets refreshed to the
                        // current, real packetTimeMs. Setting videoStarted
                        // true directly here, before any post-resume entry
                        // had actually arrived, let a stray CONTINUATION
                        // fragment (mediaObjectOffset != 0) of whatever
                        // frame was already in flight get appended to
                        // videoAccum under the OLD, pre-pause videoFrameTimeMs
                        // (pauseVideoForSettings() clears videoAccum but
                        // never touches this var) -- confirmed in practice
                        // as the likely cause of a huge, bogus avOffsetSec
                        // reading (-14s) immediately after a Settings
                        // round-trip, self-resolving once the next real
                        // frame-start entry refreshed the timestamp. Leaving
                        // this false means any such stray fragment is
                        // simply dropped (same as the cold-start path
                        // already does) instead of being attributed to a
                        // stale timestamp.
                        requireKeyFrameToStart = false
                        return
                    }
                    // No cached SPS/PPS (video never actually started this
                    // session, e.g. it was audio-only the whole time), or
                    // fast relaunch is off -- fall through to the normal
                    // cold-start wait below either way.
                }
                videoCodecReady = false
                videoStarted = false
                requireKeyFrameToStart = true
            } catch (e: Exception) {
                // Never let a resume failure kill the whole session (see
                // the comment above for why that was a real risk) -- fall
                // back to the safe cold-start wait instead of propagating.
                android.util.Log.e("SlingboxPlayer", "resumeVideoForSettings failed, falling back to cold start", e)
                videoSettingsPaused = false
                try { videoCodec?.release() } catch (_: Exception) {}
                videoCodec = null
                videoPump = null
                videoPtsMatcher.clear()
                // No live codec left either way after the release just
                // above -- safe to clear regardless of which branch threw.
                videoSurfaceGone = false
                videoCodecReady = false
                videoStarted = false
                requireKeyFrameToStart = true
            }
        }

        /**
         * Tears down and recreates the audio decoder + AudioTrack from
         * scratch, dropping whatever's currently accumulated or pending.
         *
         * Why this exists: logcat6.txt showed a real AudioFlinger "BUFFER
         * TIMEOUT" / AudioTrack "disabled due to previous underrun,
         * restarting" event, immediately followed by audioPump's own
         * pendingCount jumping up and *staying* there (38-44) for 20+
         * seconds, never draining. That "restarting" log line is Android's
         * own automatic, already-built-in AudioTrack recovery -- it
         * doesn't need any help from this app to happen, and it happened
         * immediately, not 20 seconds later. So the underrun itself wasn't
         * the thing that stayed broken; something upstream of it (most
         * likely the audio MediaCodec itself wedging -- stopping its own
         * onInputBufferAvailable/onOutputBufferAvailable callbacks
         * entirely, a known MediaCodec failure mode with no self-recovery)
         * is the better explanation for a backlog that climbs and then
         * simply never moves again, as opposed to one that's merely
         * running behind. No amount of pacing, resyncing, or correction
         * can fix a decoder that has stopped producing callbacks at all --
         * the only real fix is what any "the codec might be dead" situation
         * needs: stop it, release it, and stand up a fresh instance.
         */
        fun restartAudioCodec() {
            status("Restarting audio decoder (appeared stuck)")
            val oldCodec = audioCodec
            val handler = audioCodecHandler
            audioPump = null
            if (oldCodec != null && handler != null) {
                val latch = java.util.concurrent.CountDownLatch(1)
                handler.post {
                    try { oldCodec.stop() } catch (_: Exception) {}
                    try { oldCodec.release() } catch (_: Exception) {}
                    latch.countDown()
                }
                try {
                    latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                }
            }
            audioCodec = null
            try { audioTrack?.stop() } catch (_: Exception) {}
            try { audioTrack?.release() } catch (_: Exception) {}
            audioTrack = null
            // Wholesale clear(), not the careful dropOldest/dropNewest
            // pairing used elsewhere -- everything associated with the old
            // codec instance (and whatever was mid-accumulation for it) is
            // being discarded outright here, not selectively.
            audioPtsMatcher.clear()
            audioAccum.reset()
            audioFrameTimeMs = -1L
            // Mandatory per AudioPositionTracker's own doc: only ever reset
            // when a brand new AudioTrack instance is about to exist, which
            // is exactly what's happening here.
            audioPositionTracker.reset()
            setupAudioCodec(aRate, aChannels)
            audioCodec!!.start()
            // The clock anchor was being measured against a decoder that
            // (by this theory) had already stopped actually playing
            // anything for a while -- rebase it rather than resume against
            // a now-stale relationship. pacer.reset(), not the lighter
            // rebaseOffset() -- this function runs on the demux thread
            // (same as submit()), not rebaseOffset()'s own UI-thread caller
            // that's the one reason that lighter version can't also clear
            // the queue (see its own comment) -- so there's no reason to
            // settle for it here. Confirmed in practice (logcat37.txt) as
            // a real gap from using it anyway: this handler's own stop()/
            // release()/start() sequence blocks the demux thread for up to
            // 2 seconds (the latch await above), during which whatever was
            // already queued in the pacer -- anchored under the *old*
            // offsetUs -- just sits there untouched; rebaseOffset() then
            // nulled offsetUs immediately, so the very next submit()
            // re-anchors fresh while that stale backlog is still sitting
            // in the same queue, racing it exactly the way
            // rebaseOffsetOnceDrained()'s own comment describes for a
            // different caller -- observed as a sustained, self-sustaining
            // cycle of backlog-triggered resyncs and a climbing
            // audioScheduleCorrectionUs that never actually closed the gap,
            // not the brief one-off blip a clean restart should cause.
            // videoPtsMatcher needs the same per-stream drop pacer.reset()
            // itself can't do alone -- audioPtsMatcher was already cleared
            // wholesale just above, so nothing further is needed there.
            mediaPacer?.let { pacer ->
                pacer.reset()
                videoPtsMatcher.dropNewest(pacer.lastDroppedVideoCount)
            }
        }

        /**
         * Tears down just the video decoder (not its callback thread) and
         * resets state to wait for a fresh key frame -- called when the
         * Solo wire protocol's own in-band "format restart" marker is seen
         * (SlingboxClient.processSoloMsg's SoloResult.Restart, wired
         * through readAndDemuxPacket's onFormatRestart below).
         *
         * This alone doesn't fix byte-stream alignment -- readAndDemuxPacket
         * itself handles that (resyncToNextAsfBoundary first, a stream
         * reopen only as fallback; see its own comment). What this function
         * covers is just the local, immediate half: freeing the old decoder
         * right away rather than leaving it configured against SPS/PPS that
         * may no longer be valid, whether the stream ends up realigning in
         * place on this same connection or (the fallback case) this
         * runSession() call ends and the caller reopens the stream.
         *
         * Deliberately lighter than pauseVideoForSettings(): the codec's
         * callback thread itself stays alive (no reason to tear it down for
         * what should be a brief, automatic, in-stream event, unlike an
         * arbitrary Settings pause) -- normal cold-start (same connection,
         * next key frame) or a fresh runSession() call (fallback reconnect)
         * both create what they need on their own, same as any other
         * session start. Audio is deliberately untouched -- this is
         * specifically a video-format event.
         *
         * Doesn't touch vWidth/vHeight itself -- readAndDemuxPacket's own
         * onAsfResyncFound callback (right beside where this is called)
         * updates those from the box's own freshly-resynced ASF header,
         * once resyncToNextAsfBoundary finds one, so the next
         * initVideoCodecFromFirstFrame call (triggered by whatever key
         * frame arrives after this) configures the new decoder for
         * whatever the box's real new resolution actually is, not
         * whatever the session's very first connection happened to be.
         */
        fun restartVideoForFormatChange() {
            status("Video format restarted, waiting for a fresh key frame...")
            val codec = videoCodec
            val handler = videoCodecHandler
            videoPump?.clear()
            videoPump = null
            if (codec != null && handler != null) {
                val latch = java.util.concurrent.CountDownLatch(1)
                handler.post {
                    try { codec.stop() } catch (_: Exception) {}
                    try { codec.release() } catch (_: Exception) {}
                    latch.countDown()
                }
                try {
                    latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                }
            }
            videoCodec = null
            videoCodecReady = false
            videoStarted = false
            videoAccum.reset()
            // They describe the stream before the restart -- see the same
            // clearing in resumeVideoForSettings().
            cachedSps = null
            cachedPps = null
            cachedKeyFrameBytes = null
            // Same reasoning as pauseVideoForSettings()'s own identical
            // call -- the codec is gone, so there's no in-flight output
            // left to desync against.
            videoPtsMatcher.clear()
            // Also purge mediaPacer's own queue -- see its reset()'s own
            // comment. Without this, a video (or audio) item queued before
            // this restart but not yet dispatched could sit here for a long
            // time, then get "jumped to" by a since-unrelated doResync()
            // call and fed into the decoder this function just tore down
            // and is about to recreate for what may be a different
            // resolution -- confirmed in practice as the actual cause of
            // "video slightly dark, then blackout, then bluish" after a
            // resolution change, not a byte-alignment problem. Audio items
            // dropped here were never fed to audioPump (only sat in this
            // queue), so audioPtsMatcher needs the same per-stream drop
            // pacer.reset() itself can't do alone (video's own matcher
            // entries are already covered by the wholesale .clear() above).
            mediaPacer?.let { pacer ->
                pacer.reset()
                audioPtsMatcher.dropNewest(pacer.lastDroppedAudioCount)
            }
            // Also discard whatever audio frame was mid-accumulation,
            // rather than let the next mediaObjectOffset==0 flush it with
            // its own (now stale) audioFrameTimeMs -- confirmed in practice
            // (logcat10.txt) as a real bug: pacer.reset() just above nulls
            // offsetUs, so whichever item submits *next* re-anchors the
            // whole session's pacing against its own box timestamp. The
            // box's own pktt clock apparently resets to a new baseline
            // across exactly this kind of restart (same reasoning as
            // restartAudioCodec()'s own identical audioAccum.reset() +
            // pacer.reset() pairing elsewhere in this file) -- a leftover
            // pre-restart fragment's stale timestamp winning that race
            // anchors the *entire rest of the session* against the *old*
            // clock baseline, every later (correctly, newly-clocked) item
            // then computing as wildly "overdue" against it forever, since
            // nothing else ever re-anchors again. That's not just a
            // cosmetic log line: submit()'s own defensive clamp (see its
            // comment) papers over the ordering risk but, firing on nearly
            // every single item for the rest of the session, also means
            // real pacing is effectively disabled from this point on --
            // confirmed as the actual cause of a lingering, if milder,
            // audio distortion report even after that clamp was added.
            audioAccum.reset()
            // True, not false: unlike doResync()'s "draining" branch (which
            // has nothing better to go on), this event specifically means
            // SPS/PPS may no longer be valid, so a genuine key frame -- not
            // just any frame -- is required before resuming.
            requireKeyFrameToStart = true
            lastRenderedVideoPtsMs = -1L
        }

        var shouldRetry = false
        var realignmentFailed = false
        sessionEstablished = true
        if (reconnecting) {
            reconnecting = false
            toast("Reconnected")
        }
        try {
            while (running) {
                if (resyncRequested) {
                    resyncRequested = false
                    doResync()
                }
                // See packetControlModeActive's own field comment for why
                // this has to be refreshed right here -- after doResync()
                // just above has had its chance to drain anything older,
                // and before the socket read below, which is what can let
                // controlModeActive itself change again mid-packet.
                packetControlModeActive = controlModeActive
                if (audioRestartRequested) {
                    audioRestartRequested = false
                    try {
                        restartAudioCodec()
                    } catch (e: Exception) {
                        android.util.Log.e("SlingboxPlayer", "restartAudioCodec failed", e)
                    }
                }
                if (videoTeardownRequested) {
                    videoTeardownRequested = false
                    // Same reasoning as resumeVideoForSettings's own
                    // try/catch -- this runs directly in the main loop, not
                    // inside readAndDemuxPacket's own try/catch, so an
                    // uncaught exception here would otherwise tear the
                    // whole session down instead of just failing to pause
                    // video cleanly.
                    try {
                        pauseVideoForSettings()
                    } catch (e: Exception) {
                        android.util.Log.e("SlingboxPlayer", "pauseVideoForSettings (proactive) failed", e)
                    }
                    // Lets the click listener's bounded wait return early
                    // instead of always sitting out the full timeout.
                    videoTeardownLatch?.countDown()
                }
                val resumeMode = videoResumeMode
                if (resumeMode != VideoResumeMode.NONE) {
                    videoResumeMode = VideoResumeMode.NONE
                    resumeVideoForSettings(resumeMode)
                    if (streamReopenNeeded) {
                        shouldRetry = running
                        break
                    }
                }
                // A codec that reported an error, or hangs, isn't going to
                // produce anything again. Reopening the stream rather than
                // just creating a new codec: that normally delivers a key
                // frame at once, while waiting for the next one took 9-20s in
                // practice.
                val currentCodec = videoCodec
                val codecFailed = currentCodec != null && failedVideoCodec === currentCodec
                failedVideoCodec = null
                val codecHung = currentCodec != null &&
                    videoFramesSinceOutput.get() >= VIDEO_HANG_MIN_FRAMES &&
                    System.currentTimeMillis() - firstUnansweredVideoFrameAtMs > VIDEO_HANG_TIMEOUT_MS
                if (codecFailed || codecHung) {
                    val now = System.currentTimeMillis()
                    if (now - lastVideoErrorAtMs > VIDEO_ERROR_RESET_MS) videoErrorRestarts = 0
                    lastVideoErrorAtMs = now
                    android.util.Log.w(
                        "SlingboxPlayer",
                        "[video] decoder %s: %d frames without output, %d waiting, stream reopened %d of %d times".format(
                            if (codecFailed) "failed" else "hangs", videoFramesSinceOutput.get(),
                            videoPump?.pendingCount ?: 0, videoErrorRestarts, MAX_VIDEO_ERROR_RESTARTS
                        )
                    )
                    if (videoErrorRestarts < MAX_VIDEO_ERROR_RESTARTS) {
                        videoErrorRestarts++
                        shouldRetry = running
                        if (isCurrentPlayThread()) {
                            reconnecting = true
                            toast("Video decoder ${if (codecFailed) "error" else "stuck"}, restarting the stream...")
                        }
                        break
                    }
                    // Released, and video skipped from here on, until a
                    // return from Settings sets it up again: otherwise its
                    // unprocessed frames would pile up in memory.
                    try {
                        pauseVideoForSettings()
                    } catch (e: Exception) {
                        android.util.Log.e("SlingboxPlayer", "releasing the failed video decoder failed", e)
                    }
                    noVideoShown = true
                    runOnUiThread { noVideoImage.visibility = android.view.View.VISIBLE; syncStatusVisibility() }
                    status("Video decoder keeps failing, playing audio only")
                    toast("Video decoder keeps failing, try another one in Settings")
                }
                val more = c.readAndDemuxPacket(
                    start.packetSize, isSolo,
                    onFormatRestart = {
                        try {
                            restartVideoForFormatChange()
                        } catch (e: Exception) {
                            android.util.Log.e("SlingboxPlayer", "restartVideoForFormatChange failed", e)
                        }
                    },
                    onAsfResyncFound = { header ->
                        // Asked for explicitly: a toast on every occurrence,
                        // not just a log line, to get a feel for how often a
                        // format restart actually happens in practice.
                        toast("Video format restarted (resolution change?)")
                        // The box's own fresh Stream Properties Object --
                        // see onAsfResyncFound's own parameter comment for
                        // why this, not the session-start header, is what
                        // vWidth/vHeight should follow from here on. Best-
                        // effort: AsfHeader.parse() throws if this isn't a
                        // complete, well-formed header (e.g. the box sent
                        // something unexpected), and a header with no video
                        // Stream Properties Object at all (legitimately,
                        // e.g. the stream switched to audio-only) parses
                        // fine but leaves videoWidth/videoHeight at 0 --
                        // either way, just keep whatever vWidth/vHeight
                        // already were rather than apply a bogus update.
                        try {
                            val fresh = AsfHeader.parse(header)
                            if (fresh.videoWidth > 0 && fresh.videoHeight > 0) {
                                vWidth = fresh.videoWidth
                                vHeight = fresh.videoHeight
                                lastVideoWidth = vWidth
                                lastVideoHeight = vHeight
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("SlingboxPlayer", "Could not parse post-restart ASF header", e)
                        }
                    },
                    onAsfResyncFailed = {
                        realignmentFailed = true
                        toast("Video format restarted, stream realignment failed; reconnecting")
                    }
                ) { e ->
                    when (e.streamNumber) {
                        info.videoStreamNumber -> {
                            // Settings is open (or was, and resumeVideoForSettings()
                            // hasn't run yet this iteration) -- skip video
                            // entirely rather than risk a real key frame
                            // arriving during this window satisfying
                            // requireKeyFrameToStart/videoStarted on its own
                            // and triggering initVideoCodecFromFirstFrame
                            // against the surface's current (stale or
                            // invalid) state. videoAccum is already empty
                            // (pauseVideoForSettings() reset it) and stays
                            // that way the whole time this is true.
                            if (videoSettingsPaused) return@readAndDemuxPacket
                            // Sling's own fragmentation boundaries (mediaObjectOffset) are
                            // arbitrary ~3000-byte packet chops with no relationship to
                            // H.264 NAL unit boundaries -- a single NAL can span multiple
                            // fragments, confirmed against a real capture. Reassemble full
                            // access units before handing them to the pacer/codec.
                            if (e.mediaObjectOffset == 0) {
                                // A video frame is genuinely starting -- this, not a lone
                                // continuation fragment of one, is what counts as "there is
                                // video" for noVideoShown's purposes. A real but empty/blank
                                // frame from the box still lands here and correctly keeps
                                // the test card down; a stray fragment that never reaches a
                                // fresh mediaObjectOffset==0 doesn't get to fake that.
                                lastVideoPacketAt = System.currentTimeMillis()
                                if (videoAccum.size() > 0) {
                                    videoFramesReceivedTotal++
                                    handleCompleteVideoFrame(videoAccum.toByteArray(), videoFrameTimeMs, videoFrameControlModeActive)
                                    videoAccum.reset()
                                }
                                // Gated on videoCodecReady, not just on a frame having
                                // started: the box can keep emitting video-stream entries
                                // with no SPS/PPS (no working codec yet) while there's
                                // genuinely no source signal, right alongside audio that's
                                // flowing fine -- clearing the flag on every such entry
                                // caused the test card to blink on/off in lockstep with
                                // those frame-start/audio-fragment arrivals before the
                                // source device was ever powered on. Only an entry that
                                // actually got (or kept) the codec running counts as "there
                                // is video" here.
                                if (noVideoShown && videoCodecReady) {
                                    noVideoShown = false
                                    status("Video signal resumed.")
                                    runOnUiThread { noVideoImage.visibility = android.view.View.GONE; syncStatusVisibility() }
                                }
                                // The box's own timestamp for the frame that's about to
                                // start accumulating -- captured here (its first
                                // fragment), not when the frame completes, since the
                                // *next* mediaObjectOffset==0 entry is what signals
                                // completion of THIS one.
                                videoFrameTimeMs = e.packetTimeMs
                                videoFrameControlModeActive = packetControlModeActive
                                if (!videoStarted) {
                                    if (!requireKeyFrameToStart || e.keyFrame) {
                                        videoStarted = true
                                    } else {
                                        return@readAndDemuxPacket
                                    }
                                }
                            }
                            if (videoStarted) videoAccum.write(e.payload)
                        }
                        info.audioStreamNumber -> {
                            // The box sends no video frames at all (not even a blank one)
                            // when it detects no video signal on the selected input -- e.g.
                            // the downstream source is powered off -- audio keeps flowing
                            // normally the whole time. Two distinct cases, deliberately not
                            // collapsed into one check:
                            // - The codec has never actually started this session (still
                            //   waiting on a usable key frame, or never got one at all) --
                            //   show immediately, no delay. The box can apparently keep
                            //   sending video-stream entries that never amount to a working
                            //   codec (e.g. no SPS/PPS yet) while there's genuinely no
                            //   source signal, so gating on "a frame recently started"
                            //   here would never trip at all -- confirmed in practice (the
                            //   test card never showed before the source was powered on).
                            // - The codec already started successfully earlier -- gate on
                            //   an actual elapsed gap since the last genuine frame start
                            //   instead, so a lone stray/incomplete fragment that never
                            //   becomes a real frame can't keep silently resetting this.
                            if (!noVideoShown) {
                                val shouldShow = if (!videoCodecReady) true
                                    else System.currentTimeMillis() - lastVideoPacketAt > videoStallTimeoutMs
                                if (shouldShow) {
                                    noVideoShown = true
                                    status("No video")
                                    runOnUiThread { noVideoImage.visibility = android.view.View.VISIBLE; syncStatusVisibility() }
                                }
                            }
                            if (e.mediaObjectOffset == 0) {
                                if (audioAccum.size() > 0) {
                                    // See AacConfig.stripAdtsHeaderIfPresent's own
                                    // comment -- a no-op for a Solo/ProHD box's
                                    // already-bare frames, but necessary for a
                                    // 350/500/M1/M2 box (direct or via a Slinger
                                    // server) and a local-file capture of either.
                                    submitAudioFrame(AacConfig.stripAdtsHeaderIfPresent(audioAccum.toByteArray()), audioFrameTimeMs, audioFrameControlModeActive)
                                    audioAccum.reset()
                                }
                                // Same capture point as videoFrameTimeMs -- the box's own
                                // timestamp for the chunk about to start accumulating, not
                                // the one that just completed.
                                audioFrameTimeMs = e.packetTimeMs
                                audioFrameControlModeActive = packetControlModeActive
                            }
                            audioBytesReceivedTotal += e.payload.size
                            audioAccum.write(e.payload)
                        }
                    }
                }
                // Once per packet read, not per demuxed entry (the onEntry
                // lambda above can fire more than once per packet) -- raw
                // wire bytes, not just payload, so this reflects actual
                // incoming throughput including ASF/encryption overhead.
                bytesReceivedTotal += start.packetSize
                if (!more) {
                    status("Stream ended")
                    // An ordinary format-restart signal normally doesn't
                    // reach here -- readAndDemuxPacket realigns on the same
                    // connection and keeps returning true. It only ends up
                    // here if that realignment failed. Only worth
                    // retrying if we weren't already asked to stop -- e.g.
                    // a genuine connection failure, not the activity being
                    // backgrounded.
                    shouldRetry = running
                    // A local file just ended and starts over, nothing to
                    // announce.
                    if (isCurrentPlayThread() && !isLocalFile) {
                        reconnecting = true
                        // A failed realignment already showed its own toast.
                        if (!realignmentFailed) {
                            toast(if (c.streamTimedOut) "Connection timed out, reconnecting..." else "Connection dropped, reconnecting...")
                        }
                    }
                    break
                }
            }
        } finally {
            keepAliveThread?.interrupt()
            pacer.shutdown()
        }
        return shouldRetry
    }

    private fun setupVideoCodec(
        width: Int, height: Int, decoderMode: String, lowLatencyHint: Boolean, caller: String
    ) {
        // Diagnostic (logcat48.txt): a real, device-specific second video
        // codec teardown+reconfigure was confirmed (at the MediaCodec/ACodec
        // framework log level) to have happened mid-session on one
        // particular phone that apparently used to play fine on an older
        // version of this app -- but none of this app's own known,
        // explicitly-logged restart paths (Settings resume, format-restart,
        // audio-stuck watchdog) had fired, so there was no way to tell which
        // of the call sites (or the low-latency retry's own
        // recursive call) was actually responsible. Logging the caller right
        // at entry settles that the next time this recurs -- gated behind
        // "Detailed logcat logs" now that it's answered for the cases seen
        // so far, rather than left unconditional forever.
        if (detailedLogsEnabled) {
            android.util.Log.d("SlingboxPlayer", "[video] setupVideoCodec called by $caller (lowLatencyHint=$lowLatencyHint)")
        }
        val codec = createCodecFor(videoCodecHandler!!) { createVideoDecoder(decoderMode) }
        lastVideoDecoderName = codec.name
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        if (lowLatencyHint) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        // The real stream is confirmed (full bit-level SPS parse) to be High Profile,
        // Level 4.0. Declaring that upfront, before the decoder has seen any SPS/PPS at
        // all, is different from the last two attempts (which only changed *when*
        // SPS/PPS bytes were delivered): this avoids the decoder ever assuming some
        // default/baseline configuration and then needing to reconfigure once it learns
        // the real profile/level -- logcat showed reconfiguration events
        // (processCSDInfo/updateC2Config_StreamSize) right around every failure, so
        // skipping that reconfiguration entirely is worth ruling out.
        format.setInteger(MediaFormat.KEY_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
        format.setInteger(MediaFormat.KEY_LEVEL, android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel4)
        // SPS/PPS are NOT set here via csd-0/csd-1 (that was tried and didn't fix the
        // observed corruption -- see initVideoCodecFromFirstFrame for the explicit
        // BUFFER_FLAG_CODEC_CONFIG approach used instead, and why).
        // A theoretical mitigation tried while chasing an "I-frame has garbled
        // horizontal bands, P-frames gradually paper over it" corruption bug,
        // on the reasoning that a decoder's default input buffer size isn't
        // guaranteed to hold a full I-frame -- CodecInputPump would then be
        // forced to split one access unit across multiple queueInputBuffer
        // calls, which (at least on some decoders) could get treated as
        // multiple independent, each-incomplete access units. The actual,
        // confirmed (via logcat) root cause of that corruption turned out to
        // be unrelated: a decrypt carry-over bug in SlingboxClient's Solo
        // packet parsing, feeding a few bytes of raw TEA ciphertext into some
        // fragments instead of the decrypted payload (see emitGatedEntry's
        // own comment there). Left in regardless -- undersizing a decoder's
        // input buffer is a real, independently-worth-avoiding risk even
        // though it wasn't what was actually happening here -- so the pump's
        // splitting path (kept as a last-resort safety net) should never
        // actually need to trigger in practice.
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (width * height).coerceAtLeast(256 * 1024))
        val pump = CodecInputPump(codec)
        setCodecCallback(codec, videoCodecHandler!!, object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                pump.onInputBufferAvailable(index)
            }
            override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                videoFramesSinceOutput.set(0)
                // Popped before releasing, in decode order -- see
                // videoPtsMatcher's own field comment. Null is expected if
                // this output somehow doesn't correspond to a tracked
                // submission (shouldn't normally happen); just leaves
                // lastRenderedVideoPtsMs showing its previous value rather
                // than guessing. Also null, deliberately, for an empty
                // (info.size == 0) output -- some decoder implementations
                // can fire this callback with nothing actually decoded
                // (a known, device/decoder-dependent MediaCodec quirk, more
                // common on some hardware decoders than a software one);
                // popping the matcher for it anyway would permanently
                // offset it by one entry for the rest of the session,
                // attributing every later frame's box timestamp to the
                // wrong one -- invisible on screen (nothing new renders
                // either way), but exactly the shape of a user report:
                // a roughly constant, wrong, never-converging measured
                // avOffsetSec despite playback actually being in sync,
                // specific to switching to a hardware ("Auto") decoder on
                // one device and not reproducible on another.
                // Diagnostic (logcat51.txt): handleCompleteVideoFrame's own
                // log already proved real frames keep arriving and
                // submitting normally, with correct, current box
                // timestamps, throughout the exact window where
                // lastRenderedVideoPtsMs stays stuck invalid -- so the
                // remaining open question is specifically here: is this
                // callback not firing at all during that window (a decoder/
                // surface stall), firing but consistently empty (info.size
                // == 0, skipped by the guard just below -- in which case
                // videoPtsMatcher's pushes keep outpacing its pops, and the
                // eventual first non-empty output pops a stale backlog
                // entry rather than its own), or firing non-empty but still
                // somehow mismatched? Logging every call here, gated the
                // same way as that other diagnostic, distinguishes all
                // three directly. Gated, same reasoning as
                // handleCompleteVideoFrame's own identical guard above.
                if (detailedLogsEnabled && lastRenderedVideoPtsMs < 0) {
                    android.util.Log.d(
                        "SlingboxPlayer",
                        "[video] onOutputBufferAvailable: size=%dB willPop=%b".format(info.size, info.size > 0)
                    )
                }
                val ptsMs = if (info.size > 0) videoPtsMatcher.pop() else null
                try {
                    if (videoSurfaceGone) {
                        // See videoSurfaceGone's own field comment -- the
                        // surface this codec was configured against is
                        // already torn down (surfaceDestroyed() already
                        // fired, synchronously, on the main thread), so
                        // actually rendering (render=true) would push into
                        // an already-disconnected BufferQueue. render=false
                        // never touches it at all, just hands the buffer
                        // back to the codec -- safe regardless of the
                        // surface's state, confirmed the hard way that the
                        // alternative isn't on at least one device (see
                        // that comment for specifics).
                        mc.releaseOutputBuffer(index, false)
                    } else {
                        mc.releaseOutputBuffer(index, true)
                        // ptsMs == -1 (PtsMatcher's own sentinel, pushed
                        // only for resumeVideoForSettings()'s synthetic
                        // re-fed key frame -- see cachedKeyFrameBytes's own
                        // field comment) still releases/renders normally
                        // just above, but is deliberately excluded here: its
                        // real box timestamp is however stale this cached
                        // frame already was when Settings opened, not
                        // "right now", so treating it as a fresh
                        // lastRenderedVideoPtsMs reading would manufacture
                        // exactly the kind of bogus avOffsetSec blip this
                        // whole investigation was chasing -- for one frame
                        // instead of an 11-second backlog, but still wrong
                        // for no reason, when simply leaving
                        // lastRenderedVideoPtsMs at its prior value (same as
                        // the "doesn't correspond to a tracked submission"
                        // case below) costs nothing: the very next, genuine
                        // frame corrects it within one real frame interval
                        // either way.
                        if (ptsMs != null && ptsMs >= 0) {
                            // Diagnostic (logcat49.txt): logs the exact
                            // moment avOffsetSec's own videoPtsMs input
                            // recovers from "invalid" (-1, set whenever this
                            // is reset -- see lastRenderedVideoPtsMs's own
                            // field comment) back to a real value, alongside
                            // where audioPositionTracker says audio is RIGHT
                            // NOW -- the two numbers debugTick's own
                            // avOffsetSec subtracts moments later. Comparing
                            // them here, at the source, settles whether a
                            // bogus reading traces to this video timestamp
                            // itself already being wrong/stale at the moment
                            // it first becomes valid again, rather than to
                            // anything downstream. Gated -- also skips the
                            // audioTrack/estimatePtsAtFrame work below
                            // entirely when disabled, not just the log call.
                            if (detailedLogsEnabled && lastRenderedVideoPtsMs < 0) {
                                val track = audioTrack
                                val rate = audioSampleRateForTimestamp
                                val audioNowMs: Double? = if (track != null && rate > 0) {
                                    val ts = android.media.AudioTimestamp()
                                    if (track.getTimestamp(ts)) {
                                        val est = audioPositionTracker.estimatePtsAtFrame(ts.framePosition, rate)
                                        est?.plus((System.nanoTime() - ts.nanoTime) / 1_000_000.0)
                                    } else null
                                } else null
                                android.util.Log.d(
                                    "SlingboxPlayer",
                                    "[video] lastRenderedVideoPtsMs recovered: videoPtsMs=%d audioNowMs=%s".format(
                                        ptsMs, audioNowMs?.let { "%.1f".format(it) } ?: "n/a"
                                    )
                                )
                            }
                            lastRenderedVideoPtsMs = ptsMs
                        }
                        if (!firstVideoFrameRendered) {
                            firstVideoFrameRendered = true
                            runOnUiThread { noVideoImage.visibility = android.view.View.GONE; syncStatusVisibility() }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SlingboxPlayer", "[video] releaseOutputBuffer failed", e)
                }
            }
            override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                val errorCode = if (Build.VERSION.SDK_INT >= 23) e.errorCode.toString() else "n/a"
                android.util.Log.e("SlingboxPlayer", "[video] codec error: errorCode=$errorCode diagnosticInfo=${e.diagnosticInfo}", e)
                status("Video codec error: $e")
                failedVideoCodec = mc
            }
            override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {}
        })
        try {
            codec.configure(format, surfaceView.holder.surface, null, 0)
        } catch (e: Exception) {
            try { codec.release() } catch (_: Exception) {}
            // A released surface (confirmed in practice via logcat49.txt --
            // "IllegalArgumentException: The surface has been released",
            // from resumeVideoForSettings' own FAST path racing a surface
            // that hadn't actually finished being recreated yet) fails
            // configure() regardless of the low-latency hint, so retrying
            // without it would just hit the exact same exception again --
            // and blaming "low-latency mode" for a surface problem is
            // actively misleading when read back later. Checked by message
            // content, not exception type, since IllegalArgumentException
            // alone is also what a genuinely unsupported MediaFormat key
            // throws.
            val surfaceGone = e is IllegalArgumentException &&
                e.message?.contains("surface", ignoreCase = true) == true
            if (lowLatencyHint && !surfaceGone) {
                // KEY_LOW_LATENCY is just a hint, but support for it is
                // decoder-dependent -- confirmed on Waydroid's software
                // OMX.google.h264.decoder, which rejects it outright with
                // ERROR_UNSUPPORTED during configure() rather than quietly
                // ignoring it, failing the whole session. Retry once without
                // it instead of requiring the user to find and disable the
                // setting manually; a real hardware decoder that does
                // support it is unaffected, since this path never runs then.
                status("Decoder rejected low-latency mode ($e); retrying without it")
                setupVideoCodec(width, height, decoderMode, false, "$caller (low-latency retry)")
                return
            }
            if (surfaceGone) {
                status("Video surface was released before the decoder could use it ($e)")
            }
            throw e
        }
        videoFramesSinceOutput.set(0)
        videoCodec = codec
        videoPump = pump
    }

    // MediaCodec.setCallback() can only be told which thread to call back on
    // since API 23. Before that it's whichever thread created the codec (the
    // main one, if that thread has no looper), so there the codec has to be
    // created on [handler]'s own thread. These two belong together.
    private fun createCodecFor(handler: Handler, create: () -> MediaCodec): MediaCodec {
        if (Build.VERSION.SDK_INT >= 23) return create()
        val task = java.util.concurrent.FutureTask { create() }
        check(handler.post(task)) { "Codec callback thread is gone" }
        try {
            return task.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Exception ?: e)
        }
    }

    private fun setCodecCallback(codec: MediaCodec, handler: Handler, callback: MediaCodec.Callback) {
        if (Build.VERSION.SDK_INT >= 23) codec.setCallback(callback, handler) else codec.setCallback(callback)
    }

    /**
     * "auto" leaves it to the platform's own default (createDecoderByType, which
     * on most devices prefers a hardware decoder when one exists). "hardware" and
     * "software" search MediaCodecList for a matching AVC decoder by name/type,
     * falling back to the platform default if none is found. "legacy" forces the
     * pre-Codec2 OMX HAL path directly by name, bypassing the Codec2 component --
     * useful on devices whose Codec2 AVC decoder has its own quirks.
     */
    private fun createVideoDecoder(mode: String): MediaCodec {
        if (mode == "legacy") {
            try {
                return MediaCodec.createByCodecName("OMX.Exynos.avc.dec")
            } catch (e: Exception) {
                status("Legacy OMX decoder unavailable ($e), falling back to platform default")
            }
        }
        if (mode != "hardware" && mode != "software") {
            return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        val wantHardware = mode == "hardware"
        val list = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            if (info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
            if (isHardwareDecoder(info) != wantHardware) continue
            try {
                return MediaCodec.createByCodecName(info.name)
            } catch (_: Exception) {
                // this one didn't work out; keep looking
            }
        }
        status("No ${if (wantHardware) "hardware" else "software"} AVC decoder found, using platform default")
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    }

    private fun isHardwareDecoder(info: android.media.MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated
        }
        // Pre-API29 heuristic: Google's own reference software decoders consistently
        // use these name prefixes; anything else is a vendor (hardware) implementation.
        val name = info.name.lowercase()
        return !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("c2.google."))
    }

    private fun setupAudioCodec(sampleRate: Int, channels: Int) {
        val codec = createCodecFor(audioCodecHandler!!) {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
        val asc = AacConfig.buildAacLcAsc(sampleRate, channels)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(asc))

        val channelMask = if (channels <= 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val bufferSizeInBytes = maxOf(minBuf * 2, 4096)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val audioFormat = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        // AudioTrack.Builder() itself needs API 23 -- below that (down to the
        // API 21 floor), the equivalent direct constructor taking the same
        // AudioAttributes/AudioFormat objects is used instead. The one thing
        // it can't do is PERFORMANCE_MODE_LOW_LATENCY (Builder-only, API 26+
        // regardless), so that's skipped entirely below 23 rather than only
        // below 26.
        val track = if (Build.VERSION.SDK_INT >= 23) {
            val trackBuilder = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSizeInBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            trackBuilder.build()
        } else {
            AudioTrack(
                attributes, audioFormat, bufferSizeInBytes, AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )
        }
        track.play()
        audioTrack = track
        // So debugTick (outside this function) can turn
        // AudioTrack.getTimestamp()'s frame-position counter back into
        // milliseconds -- see audioPositionTracker's own field comment.
        audioSampleRateForTimestamp = sampleRate
        val bytesPerFrame = channels * 2 // ENCODING_PCM_16BIT

        val pump = CodecInputPump(codec)
        setCodecCallback(codec, audioCodecHandler!!, object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                pump.onInputBufferAvailable(index)
            }
            override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                // Popped in decode order, same as video -- see
                // videoPtsMatcher/audioPtsMatcher's shared field comment,
                // and (for why info.size == 0 is excluded here too) video's
                // own onOutputBufferAvailable comment just above.
                val ptsMs = if (info.size > 0) audioPtsMatcher.pop() else null
                try {
                    val buf = mc.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        val pcm = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(pcm, 0, info.size)
                        val written = track.write(pcm, 0, pcm.size)
                        if (ptsMs != null && written > 0) {
                            audioPositionTracker.recordChunk(written / bytesPerFrame, ptsMs)
                        }
                    }
                    mc.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                }
            }
            override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                status("Audio codec error: $e")
            }
            override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {}
        })
        codec.configure(format, null, null, 0)
        audioCodec = codec
        audioPump = pump
    }

    private fun stopPlayback() {
        if (!running && client == null && videoCodec == null) return
        running = false
        client?.stopRequested = true
        client?.closeStream()
        // Interrupt in case the thread is between reconnect attempts (in its
        // 1s retry sleep) rather than blocked on the stream socket read that
        // closeStream() just unblocked -- either way, join should now return
        // promptly instead of waiting out the full retry delay.
        playThread?.interrupt()
        try {
            playThread?.join(2000)
        } catch (_: InterruptedException) {
        }
        // logout() does blocking socket I/O (write + read). Calling it directly
        // here (the main thread, since every caller of stopPlayback() -- onPause,
        // surfaceDestroyed, onDestroy -- runs there) throws
        // NetworkOnMainThreadException, which used to get silently swallowed by
        // logout()'s own try/catch: the logout command never actually reached the
        // box, leaving a stale session server-side. releaseSessionResources()
        // already runs it on a background thread with a bounded join for exactly
        // this reason.
        releaseSessionResources()
        toast("Logged out of Slingbox")
        playThread = null
    }
}

/**
 * Minimal Annex-B H.264 NAL unit splitter. Scans for 3-byte start codes (`00 00 01`);
 * a preceding 4-byte start code's extra leading zero is trimmed off the end of the
 * previous NAL. Returns (nalType, nalBytes) pairs with the start code stripped off,
 * in stream order.
 */
private fun splitAnnexBNals(data: ByteArray): List<Pair<Int, ByteArray>> {
    val starts = ArrayList<Int>()
    var i = 0
    while (i + 2 < data.size) {
        if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
            starts.add(i + 3)
            i += 3
        } else {
            i++
        }
    }
    val result = ArrayList<Pair<Int, ByteArray>>()
    for (idx in starts.indices) {
        val nalStart = starts[idx]
        if (nalStart >= data.size) continue
        val nalType = data[nalStart].toInt() and 0x1F
        var nalEnd = if (idx + 1 < starts.size) starts[idx + 1] - 3 else data.size
        while (nalEnd > nalStart && data[nalEnd - 1] == 0.toByte()) nalEnd--
        if (nalEnd > nalStart) {
            result.add(nalType to data.copyOfRange(nalStart, nalEnd))
        }
    }
    return result
}

/** Rebuilds Annex-B bytes (4-byte start codes) from (type, bytes) pairs, dropping [excludeTypes]. */
private fun buildAnnexB(nals: List<Pair<Int, ByteArray>>, excludeTypes: Set<Int>): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    for ((type, bytes) in nals) {
        if (type in excludeTypes) continue
        out.write(byteArrayOf(0, 0, 0, 1))
        out.write(bytes)
    }
    return out.toByteArray()
}

/**
 * How to resume video after a Settings-triggered pause -- see
 * PlayerActivity.resumeVideoForSettings().
 */
private enum class VideoResumeMode {
    NONE,
    // Settings closed without changing anything stream-affecting --
    // restart the decoder (a new hardware instance) immediately with the
    // cached SPS/PPS and last key frame, then feed it whatever arrives next
    // (only if "Fast video relaunch" is on). Recreating the
    // decoder here is fine -- confirmed by PARAMS_CHANGED below already
    // doing exactly that uneventfully -- as long as the *previous*
    // instance was already stopped and released before Settings ever
    // started covering the screen (see videoTeardownRequested's own field
    // comment for why that timing specifically matters, confirmed via
    // logcat on a real device).
    FAST,
    // Settings closed with a changed stream parameter -- a fresh
    // SET_VIDEO_PARAMETERS is needed, and the box may now be sending a
    // different resolution, so fall back to the normal cold-start wait for
    // a fresh key frame with its own SPS/PPS.
    PARAMS_CHANGED
}

/**
 * Recovers a codec output's original box timestamp, in decode order -- see
 * PlayerActivity's own videoPtsMatcher/audioPtsMatcher field comment for
 * why this is tracked independently of MediaCodec's own presentationTimeUs
 * (never set to anything meaningful here, see CodecInputPump.pump()) rather
 * than through it. A plain FIFO, since decode output order matches
 * submission order 1:1 for both streams in this app.
 */
private class PtsMatcher {
    // A Deque, not a plain Queue, specifically so dropNewest() below can
    // pollLast() -- see its own comment for why that direction matters.
    private val queue = java.util.concurrent.ConcurrentLinkedDeque<Long>()
    fun push(boxTimeMs: Long) = queue.addLast(boxTimeMs)
    fun pop(): Long? = queue.pollFirst()
    fun clear() = queue.clear()
    /** Drops exactly the [n] oldest (earliest-pushed) entries, leaving the rest untouched. */
    fun dropOldest(n: Int) { repeat(n) { queue.pollFirst() } }
    /**
     * Drops exactly the [n] newest (most-recently-pushed) entries, leaving
     * the rest untouched. For whatever a CodecInputPump.clear() call just
     * discarded from its own pendingFrames -- those are, by construction,
     * always the *most recently submitted* frames (pump() always feeds the
     * oldest-submitted one first, so whatever's still sitting in
     * pendingFrames at any moment is the tail of submission order), so
     * that's the end of this queue dropping them correctly has to come
     * from too. Using dropOldest() here by mistake would instead discard
     * the entries for frames that were already fed to the codec and are
     * mid-decode -- exactly backwards, and confirmed in practice as a
     * real, compounding bug: each resync that hit this case nudged
     * debugTick's measured A/V offset a little further off, accumulating
     * into a multi-second drift over a session with many resyncs (e.g.
     * control mode firing on frequent IR use), even though real playback
     * stayed close to correct the whole time.
     */
    fun dropNewest(n: Int) { repeat(n) { queue.pollLast() } }
}

/**
 * Maps AudioTrack.getTimestamp()'s raw frame-position counter back to the
 * box's own timestamp for whatever's actually audible at that frame.
 * Remembers, for each chunk written to the track, how many frames had
 * already been written before it (since the last reset()) alongside its
 * own box timestamp -- then, given a frame position, finds the chunk that
 * position falls within and interpolates linearly from there using the
 * track's sample rate. Entries are trimmed to a small bounded window: the
 * frame actually audible can only ever be a buffer's depth behind the most
 * recently *written* chunk, never seconds, so there's no need to keep more
 * than a couple of seconds of chunks around.
 *
 * reset() must only ever be called when a brand new AudioTrack instance is
 * about to exist (PlayerActivity's own per-session reset) -- never merely
 * because the existing track was flush()'d. AudioTrack.flush() does not
 * reset the frame-position counter getTimestamp() reports (nor
 * getPlaybackHeadPosition() before it): per Android's own documented
 * semantics, that counter is cumulative frames actually played since the
 * track was created, and flush() only discards queued-but-unplayed data --
 * it keeps counting from wherever it already was regardless. Resetting
 * this tracker's own bookkeeping to 0 on a flush() while the real counter
 * keeps its true, large value produces exactly the huge, bogus offset
 * jumps confirmed in practice (+150s, +300s): every later
 * estimatePtsAtFrame() call matches the device's real position against
 * entries that all start back near frame 0, extrapolating a wildly
 * inflated result.
 */
private class AudioPositionTracker {
    private class Entry(val frameStart: Long, val ptsStartMs: Long)
    private val entries = java.util.ArrayDeque<Entry>()
    private var framesWritten = 0L
    private val lock = Object()

    fun recordChunk(frameCount: Int, ptsMs: Long) {
        if (frameCount <= 0) return
        synchronized(lock) {
            entries.addLast(Entry(framesWritten, ptsMs))
            framesWritten += frameCount
            while (entries.size > 300) entries.removeFirst()
        }
    }

    fun reset() {
        synchronized(lock) {
            entries.clear()
            framesWritten = 0L
        }
    }

    /** Estimated box timestamp (ms) of whatever's at [framePosition], or null if nothing recorded yet reaches back that far. */
    fun estimatePtsAtFrame(framePosition: Long, sampleRate: Int): Double? {
        synchronized(lock) {
            val it = entries.descendingIterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.frameStart <= framePosition) {
                    return e.ptsStartMs + (framePosition - e.frameStart) * 1000.0 / sampleRate
                }
            }
            return null
        }
    }
}

/**
 * One frame of elementary-stream data waiting to be fed to a [MediaCodec]. Tracks
 * how much of itself has already been handed to the codec, since a single frame
 * (e.g. an H.264 I-frame with inline SPS/PPS) can exceed one input buffer's
 * capacity and need to be split across several `queueInputBuffer` calls.
 */
private class PendingFrame(val data: ByteArray, val flags: Int = 0) {
    var offset = 0
}

/**
 * Pairs a MediaCodec's asynchronously-offered free input buffers with frame data
 * that arrives from the network on a different thread -- the standard pattern for
 * driving MediaCodec in async/callback mode when input doesn't arrive in lockstep
 * with the codec's buffer offers.
 *
 * Never truncates a frame that doesn't fit in one input buffer -- it splits it
 * across as many consecutive buffer offers as needed.
 */
private class CodecInputPump(private val codec: MediaCodec) {
    private val freeInputBuffers = LinkedBlockingDeque<Int>()
    private val pendingFrames = LinkedBlockingDeque<PendingFrame>()

    // How many frames are sitting here, already handed off by MediaPacer,
    // waiting for a free input buffer -- i.e. frames the decoder itself
    // hasn't been able to accept yet. This is the one place a genuine
    // decode-throughput shortfall actually shows up: MediaPacer's own
    // queue/backlog checks are blind to it entirely (see debugTick's own
    // avOffsetSec comment -- "piles up invisibly inside CodecInputPump's
    // own pending-frame queue instead, somewhere this class has no
    // visibility into"), since pacing dispatches items on schedule
    // regardless of whether the decoder can actually keep up with them
    // afterward. A small, bounded size here (even nonzero) is normal --
    // onInputBufferAvailable() just hasn't fired for the newest one yet.
    // One that climbs and *stays* elevated over real time, rather than
    // draining back down, is the direct signal: the codec's own
    // consumption rate is below the submission rate, not just a brief
    // pacing/network artifact upstream of this class.
    val pendingCount: Int get() = pendingFrames.size

    fun onInputBufferAvailable(index: Int) {
        freeInputBuffers.addLast(index)
        pump()
    }

    fun submit(frame: PendingFrame) {
        pendingFrames.addLast(frame)
        pump()
    }

    /**
     * Drops whatever's queued but not yet fed to the codec (used on
     * resync), returning how many frames that actually was -- callers
     * match this against their own PtsMatcher.dropNewest() (see its own
     * comment for why that, not dropOldest(), is the one that corresponds
     * to what's dropped here).
     */
    @Synchronized
    fun clear(): Int {
        val n = pendingFrames.size
        pendingFrames.clear()
        return n
    }

    /**
     * Drops the oldest pending frames (the ones that have been sitting here
     * longest -- pump() always feeds the oldest-submitted one first, so the
     * front of this deque is genuinely the stalest content) until at most
     * [maxPending] remain, returning how many were dropped. Meant only for
     * the audio pump, called from PlayerActivity's own onAudioSubmit: audio
     * is the one stream where a deep pending backlog is a real, distinct
     * problem, not just a cosmetic number -- AudioTrack.write() (called
     * from this codec's own output callback) can only drain real audio
     * content in real time, so a backlog of N seconds takes N real seconds
     * to work through no matter how fast it's fed in, and until it does,
     * every avOffsetSec reading is measuring how stale that backlog is,
     * not any real A/V timing problem (confirmed in practice via
     * logcat3.txt: a 200-frame cushion's worth of audio, flushed in one
     * fastDrainBuffer() burst, pinned aPending near 200 and avOffsetSec at
     * several real seconds negative for the better part of a minute).
     * Video has no such floor -- its own backlog drains as fast as the
     * decoder can actually decode, which is normally much faster than
     * real time, so this is never called for video's pump. Dropping from
     * the front instead of just refusing new arrivals is deliberate: the
     * goal is to catch audio's *played* position back up to the present,
     * which means skipping over stale backlog, not merely capping how much
     * more of it can build up.
     *
     * At the price of an audible discontinuity (a skip, not corruption --
     * unlike dropping a video frame, there's no reference-picture state to
     * break) -- accepted deliberately, per the user's own ask, as the
     * lesser evil against a multi-second measurement spiral that doesn't
     * self-heal on its own.
     */
    @Synchronized
    fun dropOldestIfExceeding(maxPending: Int): Int {
        var dropped = 0
        while (pendingFrames.size > maxPending) {
            pendingFrames.pollFirst() ?: break
            dropped++
        }
        return dropped
    }

    @Synchronized
    private fun pump() {
        while (true) {
            val index = freeInputBuffers.pollFirst() ?: return
            val frame = pendingFrames.peekFirst()
            if (frame == null) {
                freeInputBuffers.addFirst(index)
                return
            }
            try {
                val buf = codec.getInputBuffer(index) ?: continue
                buf.clear()
                val remaining = frame.data.size - frame.offset
                val n = minOf(remaining, buf.remaining())
                if (n < remaining) {
                    // This condition (splitting one access unit across multiple
                    // queueInputBuffer calls, which the decoder might not understand
                    // as continued) could in theory silently corrupt I-frames, though
                    // it wasn't actually confirmed to be happening here -- see
                    // KEY_MAX_INPUT_SIZE's own comment, which should make this not
                    // happen in practice regardless. Logging it so it's visible in
                    // logcat if it ever does.
                    android.util.Log.w(
                        "SlingboxPlayer",
                        "Video frame (${frame.data.size} bytes) exceeds input buffer " +
                            "capacity (${buf.remaining()} bytes at offset ${frame.offset}); " +
                            "splitting across multiple queueInputBuffer calls."
                    )
                }
                buf.put(frame.data, frame.offset, n)
                frame.offset += n
                val pts = System.nanoTime() / 1000
                codec.queueInputBuffer(index, 0, n, pts, frame.flags)
                if (frame.offset >= frame.data.size) {
                    pendingFrames.pollFirst()
                }
            } catch (_: Exception) {
                pendingFrames.pollFirst()
            }
        }
    }
}

/**
 * Paces BOTH audio and video through one shared FIFO queue against one
 * shared wall-clock anchor, instead of the earlier design where only video
 * was paced (against the audio hardware's own live playback position) and
 * audio was written to its decoder completely unpaced. That asymmetry
 * turned out to be a real bug, not just an implementation detail: applying
 * a deliberate buffer cushion to only one of the two streams delays that
 * stream relative to the other -- exactly backwards for something that's
 * supposed to only absorb jitter, confirmed in practice as audio ending up
 * consistently ahead of video by roughly the cushion's own size. Pacing
 * both through the same queue against the same anchor means the cushion
 * can only ever delay both streams by the same amount (a uniform
 * startup/jitter-absorption delay, same as any streaming player's initial
 * buffering), never skew them apart from each other.
 *
 * Each item's target time is derived from the box's own real presentation
 * timestamp ([StreamEntry.packetTimeMs], confirmed millisecond-accurate
 * against a real capture), translated once into this device's own
 * monotonic clock ([nowUs], System.nanoTime()-based) -- not into the audio
 * hardware's playback position, which this version deliberately avoids
 * depending on at all. An earlier version of this class scheduled video
 * against AudioTrack.getPlaybackHeadPosition() instead, and went badly out
 * of sync after every resync; that got attributed to the position API not
 * continuing cleanly across flush() on some devices, but on reflection
 * that's not the only explanation and arguably not even the likeliest one --
 * resyncs happened to coincide with exactly the kind of post-stall audio
 * backlog described below, which produces the same "goes wrong right after
 * a resync" symptom with no API involved at all, and the cushion-asymmetry
 * bug right above was *also* live at the time, as an independently
 * confirmed source of drift. Never re-isolated which of the three actually
 * caused it. Doesn't matter in practice -- System.nanoTime() sidesteps the
 * question either way -- but the API itself shouldn't be taken as guilty
 * on this project's say-so alone.
 *
 * This still doesn't cover an actual network stall: during a stall neither
 * stream gets new data, so there's no backlog building up yet to correct.
 * Once the stall clears and a burst of backlog arrives, pacing it out at
 * the normal rate would just make the resulting extra latency permanent.
 * [onBacklogExceeded] is invoked (until it returns true, on the submitting
 * thread) when the queued backlog exceeds [AUTO_CATCHUP_THRESHOLD_US] --
 * the caller is expected to trigger the same resync a tap would, which
 * either jumps to a buffered key frame if one's available (see
 * [dropToLatestKeyFrameIfBuffered], dropping the stale backlog before it,
 * both streams together since they share one queue) or, the more common
 * case, calls [fastDrainBuffer] instead: nothing is dropped there, it's
 * just no longer paced, which recovers the extra latency without the
 * decoder-restart/reference-chain glitching dropping was found to cause.
 * Either way the clock gets re-anchored too (see [rebaseOffset]) so later
 * items aren't measured against a now-stale anchor.
 *
 * [onVideoSubmit]/[onAudioSubmit] can be called either from this class's own
 * dispatch thread (the normal case) or from whatever thread calls
 * [drainAndDispatchNow] (the demux thread, via doResync()) -- [dispatchLock]
 * makes those two mutually exclusive with each other, but callers must still
 * be safe to run on a thread other than the one that calls
 * [submitVideo]/[submitAudio].
 */
private class MediaPacer(
    // Deliberate playback cushion: re-anchoring (see submit()) targets this
    // far *ahead* of the live wall clock instead of "due immediately", so a
    // little content is normally sitting queued ahead of its dispatch
    // deadline. That absorbs small arrival-timing jitter (network/decode
    // variance) instead of it directly perturbing playback cadence, at the
    // cost of this much fixed extra latency -- applied identically to both
    // streams, see the class doc for why that matters.
    //
    // var, not val: previously fixed for the whole session (set once from
    // the Settings "Buffer size" value at construction, confirmed in
    // practice to then just ignore any later change to that setting until
    // the next full reconnect) -- see updateCushion()'s own comment.
    private var cushionUs: Long,
    // Returns whether a resync will follow. If not (too soon after the last
    // one), the backlog is reported again as long as it lasts, rather than
    // being forgotten until something else happens to cause a resync.
    private val onBacklogExceeded: () -> Boolean,
    // boxTimeMs (the box's own original timestamp, pre-any-pts-transform)
    // threaded through purely so the caller can run the same cross-path
    // dispatch-order check against a direct-fed item as against one that
    // came through this class -- see QueuedItem.boxTimeMs's own comment
    // and PlayerActivity's feedVideoToPump()/feedAudioToPump(). The third
    // (String) parameter identifies which of this class's own two call
    // sites fed this particular item ("dispatch-thread" or "drain-now")
    // -- see lastFedVideoSource's own comment in PlayerActivity for why.
    private val onVideoSubmit: (ByteArray, Long, String) -> Unit,
    private val onAudioSubmit: (ByteArray, Long, String) -> Unit,
    // Constructor-injected (not created here) so PlayerActivity's own
    // feedVideoToPump()/feedAudioToPump() -- the direct-feed path's own
    // dispatcher into videoPump/audioPump -- can be defined, and join this
    // same lock, *before* this class even gets constructed. See the lock's
    // own field comment (still named dispatchLock, just assigned from here
    // rather than self-initialized) for why all three dispatchers need it.
    val dispatchLock: Any
) {
    companion object {
        private const val AUTO_CATCHUP_THRESHOLD_US = 2_000_000L
        // How overdue a single item can be at the moment it's actually about
        // to be dispatched before that, on its own, counts as the same kind
        // of backlog AUTO_CATCHUP_THRESHOLD_US above catches -- except that
        // one only sees backlog still sitting *in this queue*, measured at
        // submit() time. Once an item is handed off (onVideoSubmit/
        // onAudioSubmit), it stops being visible to this class at all, but
        // video and audio don't fall behind the same way after that: video
        // catches up for free (the decoder/Surface only ever shows whatever
        // frame was decoded most recently, so a burst of stale backlog
        // frames can flash by in milliseconds), while every audio sample
        // still has to physically play out at the real sample-rate pace via
        // AudioTrack -- so a stall that resolves before the queue itself
        // ever grows past AUTO_CATCHUP_THRESHOLD_US can still leave audio
        // trailing the live edge by roughly however long the stall lasted,
        // invisible to every health metric this class exposes externally.
        // Checking lateness here too, right where it's unavoidably visible,
        // catches that case. Deliberately looser than AUTO_CATCHUP's 2s so
        // ordinary jitter/cushion delay can't trip it on its own.
        private const val DISPATCH_LATE_THRESHOLD_US = 700_000L
        // How far behind "now" a freshly-submitted item's own computed pts
        // can be before submit() clamps just that item's own pts forward
        // instead of trusting it -- see submit()'s own comment for why
        // this is needed, and why it deliberately only ever touches this
        // one item, never the shared offsetUs anchor. Well above ordinary
        // jitter/stall magnitudes (DISPATCH_LATE_THRESHOLD_US above), since
        // this is specifically catching a cached boxTimeMs field
        // (audioFrameTimeMs/videoFrameTimeMs in PlayerActivity) that went
        // stale across a long stall or restart, not everyday lateness.
        private const val STALE_SUBMIT_RESYNC_THRESHOLD_US = 3_000_000L
        // The opposite problem from AUTO_CATCHUP_THRESHOLD_US above: how far
        // beyond the deliberate cushion a newly-submitted item's own
        // schedule can sit before submit() itself starts throttling the
        // calling (demux) thread -- see its own use below for why this is
        // needed at all. Comfortably under AUTO_CATCHUP_THRESHOLD_US so this
        // throttle keeps the queue's span from ever actually reaching that
        // threshold in the first place, rather than racing it.
        private const val MAX_SCHEDULE_AHEAD_US = 1_000_000L
        // Upper bound on any single uninterrupted sleep the dispatch thread
        // (below) commits to before re-checking the queue's head -- see its
        // own comment for the real bug this fixes: committing to one long
        // sleep for whatever item queue.take() happened to remove (e.g. a
        // video item pushed far into the future by a large negative
        // audioScheduleCorrectionUs) blocks dispatch of everything,
        // including audio arriving in the meantime at its own, much
        // sooner, due time. Confirmed in practice via logcat2.txt: audio
        // items up to 1245ms overdue, with the dispatch call itself taking
        // only 3ms -- the thread was simply asleep for an unrelated item's
        // wait the whole time. Short enough to make that invisible in
        // practice, long enough not to turn this into a busy-loop.
        private const val DISPATCH_SLICE_MS = 50L
        // Upper bound on how much a catching-up video item's own wait gets
        // shortened (divided by up to this). The wait used to be skipped
        // outright; in logcat54.txt that produced a steady ~1s limit cycle, with
        // avOffsetSec flipping sign on nearly every tick for 20+ seconds:
        // catch-up jumped video from "behind" to "ahead", dropped out, and
        // re-engaged.
        //
        // Note what this does and doesn't do: only the wait still remaining when
        // the item reaches the head of the queue is shortened, so in practice
        // each frame goes out a few to a few tens of ms early. It is not a 2x
        // drain of the backlog, and is a much weaker catch-up than before.
        //
        // The cause of that cycle isn't confirmed. The likely one is catch-up
        // working against the slow corrector: corr sat around -460ms there, i.e.
        // video was being delayed on purpose, and skipping the wait undid
        // exactly that delay.
        private const val VIDEO_CATCH_UP_MAX_SPEED_MULTIPLIER = 2.0
        // The measured offset at which the speed multiplier above reaches its
        // cap: it scales linearly with videoCatchUpOffsetSec, from 1x at zero
        // offset (so slightly above 1x at the engage threshold), rather than
        // applying the full 2x to a small, just-over-threshold offset. A plain
        // per-call calculation from the current offset, not anything accumulated
        // across calls, since (unlike audioScheduleCorrectionUs) there's
        // no direction here to overshoot and reverse away from.
        private const val VIDEO_CATCH_UP_SPEED_RAMP_SEC = 1.0
        // How long the *second* phase of startCushionRamp()'s deliberate-
        // delay reduction (the final few frames' worth, after the flat
        // RAMP_PHASE1_SPEED phase below has closed most of the deficit --
        // see startCushionRamp()'s own comment for why there are two
        // phases) takes to decay back to zero (full cushion restored).
        // Not private: controlModeExpireRunnable (same file) also needs
        // this exact duration to time its own matching audio slowdown --
        // see its own comment.
        const val CUSHION_RAMP_DURATION_US = 3_000_000L
        // The flat speed held for however long startCushionRamp()'s first
        // phase takes to close most of the cushion deficit -- see its own
        // comment. Not private: controlModeExpireRunnable needs this exact
        // value to apply the matching real AudioTrack slowdown; defined
        // here, not there, so the two can never drift out of sync with
        // each other the way a separately-chosen floor constant could.
        // 0.9f rather than lower: confirmed in practice that slower was
        // itself noticeably disturbing (see applyAudioCushionRampSlowdown()'s
        // own history of this value).
        const val RAMP_PHASE1_SPEED = 0.9f
    }

    // seq is a tiebreaker for items with equal ptsUs (see queue's own
    // comment for why that happens routinely, not just in rare edge cases)
    // -- PriorityBlockingQueue doesn't guarantee stable ordering among
    // equal-priority elements on its own.
    // rawPtsUs is ptsUs *before* audioScheduleCorrectionUs is applied --
    // i.e. on the one basis audio and video always share. ptsUs itself
    // can't be reused for backlog bookkeeping once a per-stream correction
    // exists: see excessBacklogUs's own comment in submit().
    private class QueuedItem(
        val ptsUs: Long, val rawPtsUs: Long, val seq: Long, val isVideo: Boolean, val isKeyFrame: Boolean, val data: ByteArray,
        // Carried through purely for the cross-path dispatch-order check in
        // PlayerActivity's feedVideoToPump()/feedAudioToPump() -- see their
        // own comment. Not used anywhere inside this class itself (ptsUs/
        // rawPtsUs already cover everything this class needs boxTimeMs
        // for), but the one thing a direct-fed item (which never reaches
        // this class at all) and a pacer-queued item can be compared by on
        // equal terms without either side needing to know the other's own
        // pts transform.
        val boxTimeMs: Long
    )

    // Only ever touched from submit(), which is only ever called from one
    // thread (the demux loop) -- a plain Long is fine, no atomics needed.
    private var nextSeq = 0L

    // Monotonic floor on each stream's own final pts, enforced at the very
    // end of submit() just below -- see that enforcement's own comment for
    // why this exists at all (confirmed in practice, logcat17.txt: the slow
    // corrector's own per-tick step genuinely inverting two same-stream
    // items' dispatch order, not a stale-timestamp or anchor bug like the
    // ones already fixed). Long.MIN_VALUE so the very first item of each
    // stream is never clamped against anything.
    //
    // Only ever touched from submit() and dropToLatestKeyFrameIfBuffered()
    // (via raiseSubmitFloor()), both demux-thread-only like nextSeq above
    // -- a plain Long is fine, no atomics/volatility needed. Deliberately
    // NOT also reset by rebaseOffset()/the dispatch thread's own
    // rebaseOnDrainRequested handling -- an earlier version did reset it
    // from both, which raced a concurrent submit() on the demux thread and
    // reintroduced the exact same-stream swap this floor exists to prevent
    // (confirmed in practice, logcat20.txt: still violations after
    // dropToLatestKeyFrameIfBuffered()'s own fix). See rebaseOffset()'s
    // own comment for the full reasoning.
    private var lastSubmittedAudioPtsUs = Long.MIN_VALUE
    private var lastSubmittedVideoPtsUs = Long.MIN_VALUE

    // Ordered by ptsUs, NOT submission order -- submission order alone
    // isn't reliable here: an audio chunk usually completes (and reaches
    // submit()) in a single packet, while a video frame -- especially a key
    // frame, 10KB+ -- can take several packets to fully reassemble first.
    // That means a video frame with an *earlier* ptsUs can genuinely arrive
    // at this queue *after* audio chunks with later ptsUs values that
    // simply finished assembling faster. A plain FIFO would queue those
    // audio chunks ahead of it and pace them out first, so by the time the
    // video frame (which should have played before all of them) finally
    // arrives, real time has already passed its due point -- dispatching
    // immediately, but late by roughly however long reassembly took.
    // Confirmed as the actual mechanism behind video consistently lagging
    // audio, scaling with frame size (worse for key frames) rather than
    // being a fixed bias. A priority queue sidesteps this entirely: dispatch
    // order is always by ptsUs regardless of what order items were handed
    // to submit() in.
    //
    // ptsUs alone isn't a sufficient sort key, though: the box's timestamp
    // (StreamEntry.packetTimeMs) is a *packet-level* field, shared by every
    // entry a given wire packet carries. Audio chunks are small enough that
    // several consecutive ones routinely land in the same packet and so get
    // the exact same ptsUs -- PriorityBlockingQueue breaks ties between
    // equal-priority elements arbitrarily, not by insertion order, so
    // same-timestamp audio chunks could come out of their true sequence.
    // Confirmed in practice as a small, audible "burbling"/after-echo
    // effect: brief local reordering of consecutive audio, present
    // regardless of buffer size or low-latency setting (consistent with a
    // tie-breaking issue, not a timing/latency one). seq as a secondary key
    // restores a stable, submission-order tiebreak for equal timestamps.
    private val queue = PriorityBlockingQueue<QueuedItem>(11, compareBy({ it.ptsUs }, { it.seq }))
    // dispatchLock (constructor param, see its own doc) guards the actual
    // "take the next item off the queue and hand it to onVideoSubmit/
    // onAudioSubmit" step, wherever that happens -- this class's own
    // dispatch thread run() loop below, and drainAndDispatchNow(). A third
    // dispatcher outside this class entirely -- PlayerActivity's
    // feedVideoToPump()/feedAudioToPump(), the direct-feed path used while
    // control mode bypasses this class -- synchronizes on this same lock
    // instance too; see its own comment at that call site for why.
    val queueSize: Int get() = queue.size
    // Real queued size in bytes (sum of each buffered item's actual size),
    // rather than just a count, for a backlog figure that means something
    // in KB regardless of resolution/bitrate.
    val queueBytes: Long get() = queue.sumOf { it.data.size.toLong() }
    @Volatile private var running = true
    @Volatile private var backlogSignaled = false
    // Translates the box's own relative clock (StreamEntry.packetTimeMs,
    // milliseconds since the box's stream start -- not wall-clock/epoch)
    // into this device's own monotonic clock (nowUs()'s timeline). Set from
    // whichever stream (audio or video) submits first after being null --
    // at session start, or after anything nulls it again (reset(), or the
    // more commonly-reached rebaseOffset()) -- then reused for every later
    // item from both streams until the next one does, see submit().
    @Volatile private var offsetUs: Long? = null
    // Slow drift correction, signed: positive means video has been
    // measured running behind audio, negative means the opposite. On top
    // of the shared offsetUs both streams otherwise use identically.
    // Applied in submit() as a pure *delay* on whichever of the two
    // streams is currently ahead -- never as an advance on the lagging
    // one, and never split or applied to both at once. Two earlier
    // versions got this wrong in each direction: nudging video to catch
    // up to audio (advancing video) asks the video decode pipeline to run
    // ahead of its own natural real-time pace -- fine with throughput to
    // spare, but on a device running close to its ceiling that quietly
    // built a real decode backlog over a few seconds until it resurfaced
    // as the exact lag this was meant to fix, triggering a resync, and
    // repeating (confirmed in practice: choppy again a few seconds into
    // every attempt to close the gap that way). Switching to always
    // advancing audio instead fixed that, but broke the opposite sign: a
    // test file with video consistently *ahead* of audio needed audio
    // advanced to catch up, which eats into audio's own lead time over
    // "now" the same way, and got stuck at a nonzero residual once the
    // correction approached that margin, instead of ever reaching zero
    // (confirmed in practice: stuck at -0.22s, not slowly converging).
    // Delaying has no such ceiling on the *video* side: nothing drains
    // on its own without a frame being fed to it, so withholding one
    // costs nothing but a bit more buffering. Audio is NOT the same --
    // AudioTrack's hardware buffer keeps draining in real time whether
    // or not this class writes to it, so delaying audio by withholding
    // dispatch for longer than that buffer already holds doesn't gently
    // add latency, it starves it: a real underrun (confirmed in
    // practice via logcat -- AudioFlinger "BUFFER TIMEOUT" / AudioTrack
    // "disabled due to previous underrun, restarting" -- on hardware
    // with no decode-throughput concerns at all, i.e. not the decode-
    // backlog failure mode this comment used to assume was the only
    // risk). That's why the positive (audio-delay) side of this value used
    // to be capped much lower than video's. History: disabled entirely
    // (coerceIn(..., 0L)) for a spell while a separate, now-resolved
    // choppy/resync issue was chased; 150ms, then 300ms as a deliberate
    // experiment against the device's own measured buffer size (~160ms,
    // from the AUDIO_OUTPUT_FLAG_FAST-denied frameCount=5152 @ 32kHz
    // logcat line); raised again to 600ms after confirming (logcat5.txt)
    // the corrector genuinely pins at whatever this cap is for 20+ seconds
    // at some bitrates, not blocked by anything else. Now raised once more,
    // to 1.5s -- matching PlayerActivity's own hard avOffsetSec trigger
    // exactly (coerceIn(-1_500_000L, 1_500_000L), both sides now equal) --
    // confirmed in practice (logcat35.txt) as needed to close a real dead
    // zone the asymmetric 600ms cap left open: a persistent bias between
    // 600ms and the 1.5s hard-trigger threshold is too big for this
    // corrector to ever close on its own (climbs straight to whatever its
    // cap is and stops there) but too small to trip the hard trigger, so
    // it would just sit there, unrecovered, until something else (in
    // practice, a tap) happened to interrupt it. Matching the two
    // thresholds exactly means whatever this corrector still can't close
    // is, by definition, already at or past what the hard trigger reacts
    // to instead -- no gap between them for a bias to get stuck in. Still
    // not a value confirmed safe against underruns at this size -- the
    // same risk above applies at any cap, more so the higher it goes. This class
    // never writes its own field (see below), so that cap -- lives in
    // PlayerActivity's debugTick instead, at every
    // assignment. Owned and nudged from outside
    // this class (PlayerActivity's
    // debugTick, which already has the real measured A/V offset -- see its
    // own comment) rather than computed in here, since this class
    // deliberately has no idea AudioTrack or its getTimestamp() exist at
    // all (see this class's own doc). A plain var, not private: the only
    // synchronization this needs is the same "eventually visible to the
    // one thread that reads it in submit()" guarantee @Volatile already
    // gives every other cross-thread field here.
    @Volatile var audioScheduleCorrectionUs: Long = 0
    // Set by fastDrainBuffer() (see doResync()) to dispatch every currently-
    // queued item back-to-back, skipping the normal pacing wait, until the
    // queue empties -- recovers the buffer cushion's added latency quickly
    // on a keypress/tap resync that has no key frame to jump to instead.
    // Nothing is dropped, it's just not paced.
    @Volatile private var fastDrain = false
    // Set by rebaseOffsetOnceDrained() -- see its own comment. Checked
    // (and acted on) in the dispatch loop at the exact same spot fastDrain
    // itself gets cleared, i.e. only once the queue is actually empty.
    @Volatile private var rebaseOnDrainRequested = false
    // Set continuously from PlayerActivity's debugTick based on the
    // measured avOffsetSec (positive = video behind -- see
    // audioScheduleCorrectionUs's own comment for the sign convention),
    // not a one-shot trigger like fastDrain above and deliberately with no
    // matching self-clear: while true, every *video* item -- never audio,
    // see the dispatch loop below -- gets its own remaining wait shortened
    // by a bounded, offset-proportional factor. See
    // VIDEO_CATCH_UP_MAX_SPEED_MULTIPLIER's own comment for why it's no
    // longer skipped outright, and for what isn't known yet.
    //
    // Safe in a way advancing video's own schedule (see
    // audioScheduleCorrectionUs's own comment) wasn't: this only ever
    // rushes items that are *already* sitting in the queue, i.e. already
    // arrived and already decided safe to send -- it never asks for data
    // that hasn't arrived yet, and never demands the decoder exceed its
    // own sustainable throughput beyond whatever backlog already exists.
    // It can never dispatch faster than real content actually arrives.
    @Volatile var videoCatchUpActive = false
    // The raw avOffsetSec reading that set videoCatchUpActive above, on
    // the same tick -- see VIDEO_CATCH_UP_SPEED_RAMP_SEC's own comment for
    // why the dispatch loop needs the actual magnitude, not just the
    // on/off boolean, to pick how fast "catching up" should actually run.
    // Written unconditionally alongside videoCatchUpActive every tick
    // (not just while it's true), but only ever read by the dispatch loop
    // while that flag is also true, so a stale value sitting here the
    // rest of the time is never actually acted on.
    @Volatile var videoCatchUpOffsetSec = 0.0
    // Mirrors PlayerActivity's own detailedLogsEnabled (see its field
    // comment) -- set from outside right after construction and whenever
    // that setting changes, the same way videoCatchUpActive above is kept
    // in step from outside rather than this class reading AppSettings
    // itself.
    @Volatile var detailedLogsEnabled = false
    // Set by startCushionRamp(), nulled again once the ramp completes --
    // see that method's own comment. Read in submit() to compute how much
    // of the deliberate cushion delay to withhold from *both* streams
    // equally right now: withholding the full amount captured in
    // cushionRampCushionAtStartUs down to cushionRampTailUs during the
    // flat-speed first phase (cushionRampPhase1DurationUs long), then the
    // rest, down to 0 (full cushion), during the second phase
    // (CUSHION_RAMP_DURATION_US long).
    @Volatile private var cushionRampStartUs: Long? = null
    // cushionUs's own value at the moment startCushionRamp() was called --
    // captured once rather than read live, so a mid-ramp updateCushion()
    // call (the buffer-size setting changing) can't retroactively change
    // how much this ramp itself still has left to close.
    @Volatile private var cushionRampCushionAtStartUs: Long = 0L
    // How much of the deficit is left to close during the ramp's second
    // phase -- see startCushionRamp()'s own comment for why this is
    // deliberately small (a few frames' worth) rather than the whole
    // cushion.
    @Volatile private var cushionRampTailUs: Long = 0L
    // How long the first (flat RAMP_PHASE1_SPEED) phase lasts, derived
    // once at startCushionRamp() time from how much deficit it alone needs
    // to close -- see that method's own comment for the math.
    @Volatile private var cushionRampPhase1DurationUs: Long = 0L

    private fun nowUs(): Long = System.nanoTime() / 1000

    // Set before the call, not after: the resync it causes, on another
    // thread, clears the flag again and may already be done when it returns.
    private fun signalBacklog(): Boolean {
        backlogSignaled = true
        val accepted = onBacklogExceeded()
        if (!accepted) backlogSignaled = false
        return accepted
    }

    // Diagnostic only -- how long onVideoSubmit/onAudioSubmit itself took on
    // the *previous* iteration, measured around the dispatch call below.
    // This class deliberately runs both streams through this one thread
    // (see class doc for why), which means a slow call on one stream's side
    // -- e.g. a MediaCodec call that blocks while that codec's own pipeline
    // is backed up -- delays the other stream's next dispatch by exactly
    // that long too, with nothing here to show it. Logging it directly
    // distinguishes that ("this thread itself stalled") from "this item's
    // own schedule legitimately put it this far out", which looks identical
    // from DISPATCH_LATE_THRESHOLD_US's own check below.
    @Volatile private var lastDispatchCallUs = 0L
    // Dispatch-thread-only (like nextSeq in submit()'s own comment, just
    // the mirror side of it) -- the pts and seq of the last item of each
    // stream actually handed to onVideoSubmit/onAudioSubmit. Verifies what's
    // fed toward each decoder is both monotonically non-decreasing by pts
    // AND never the exact same item (same seq) twice.
    //
    // The ordering half has genuinely tripped, confirmed in practice three
    // separate times, each a different root cause, all now fixed: the slow
    // corrector's own per-tick step inverting two same-stream items'
    // relative pts (logcat17.txt, fixed by submit()'s own monotonic floor,
    // see lastSubmittedAudioPtsUs/lastSubmittedVideoPtsUs); dropToLatest-
    // KeyFrameIfBuffered() re-queuing older items without ever informing
    // that floor about them, letting a fresh submission land behind one of
    // them despite passing its own floor check (logcat19.txt, fixed by
    // raiseSubmitFloor()); and a race between submit() (demux thread) and
    // that same floor being reset from two other threads -- rebaseOffset()
    // (the UI thread's one-shot timer) and the dispatch thread's own
    // deferred rebase -- erasing a concurrent update before a later
    // submission's floor check ran (logcat20.txt, fixed by no longer
    // resetting the floor from either of those). So whether this can trip
    // kept needing actual measurement to answer correctly, not reasoning
    // about the queue's own contract -- this check is what caught all
    // three. The same-item-twice half, by contrast, has never actually
    // fired in any capture seen so far.
    //
    // Deliberately only a *decrease* in pts (strict <), not merely a tie
    // (<=, an earlier version of this check): an exact pts tie between two
    // *different* items (different seq) is normal and expected, not a
    // bug -- the box's own wire-protocol timestamp (pktt) is packet-level,
    // coarser than individual audio-chunk granularity, so several distinct
    // chunks legitimately sharing one pts is routine (confirmed in
    // practice, logcat15.txt: ~3000 same-timestamp ties in one session,
    // every single one a different, correctly-sequential seq, zero actual
    // decreases and zero same-seq repeats) -- that's exactly the case seq
    // as a tiebreaker exists to resolve correctly, not something to warn
    // about. A same-seq repeat is checked and reported separately below,
    // regardless of its pts (which, being the same item, will of course
    // match too).
    private var lastDispatchedAudioPtsUs: Long? = null
    private var lastDispatchedVideoPtsUs: Long? = null
    private var lastDispatchedAudioSeq: Long? = null
    private var lastDispatchedVideoSeq: Long? = null
    private val thread: Thread = Thread {
        try {
            while (running) {
                // Peek, not take() -- see DISPATCH_SLICE_MS's own comment
                // for why removing an item before confirming it's actually
                // time to dispatch it is the root problem. An empty queue
                // just sleeps one slice and rechecks; nothing can be
                // "missed" by not blocking on take() here, since there's
                // nothing yet to dispatch either way.
                val item = queue.peek()
                if (item == null) {
                    try {
                        Thread.sleep(DISPATCH_SLICE_MS)
                    } catch (_: InterruptedException) {
                        if (!running) break
                    }
                    continue
                }
                // videoCatchUpActive only ever shortens the wait for a
                // video item -- an audio item popped here (even while it's
                // true) still goes through the normal wait/backlog-check
                // path below completely untouched, exactly like the
                // "don't touch audio" ask above. Since the queue always
                // returns the single globally-earliest-pts item across
                // both streams, shortening this video item's own wait can
                // never dispatch it ahead of some other, still-queued item
                // with an even earlier pts -- nothing smaller than it is
                // left in the queue to jump ahead of.
                val videoCatchingUp = item.isVideo && videoCatchUpActive
                val skipWait = fastDrain
                if (!skipWait) {
                    val rawWaitUs = item.ptsUs - nowUs()
                    // See VIDEO_CATCH_UP_MAX_SPEED_MULTIPLIER's own comment --
                    // shortens (never zeroes) a catching-up video item's own
                    // remaining wait. Recomputed every loop iteration, so it
                    // follows videoCatchUpOffsetSec as debugTick updates it.
                    val waitUs = if (videoCatchingUp && rawWaitUs > 0) {
                        val speed = (1.0 + videoCatchUpOffsetSec / VIDEO_CATCH_UP_SPEED_RAMP_SEC *
                            (VIDEO_CATCH_UP_MAX_SPEED_MULTIPLIER - 1.0)).coerceIn(1.0, VIDEO_CATCH_UP_MAX_SPEED_MULTIPLIER)
                        (rawWaitUs / speed).toLong()
                    } else {
                        rawWaitUs
                    }
                    // Skipped during fastDrain/videoCatchingUp itself (see
                    // `skipWait`/`videoCatchingUp` just above) -- that's
                    // already an active catch-up in progress, so checking
                    // here too would just retrigger a fresh resync
                    // mid-drain.
                    if (!backlogSignaled && !videoCatchingUp && waitUs < -DISPATCH_LATE_THRESHOLD_US) {
                        if (signalBacklog()) {
                            android.util.Log.d(
                                "SlingboxPlayer",
                                "[resync] late dispatch: %s item %dms overdue, last onXSubmit call took %dms".format(
                                    if (item.isVideo) "video" else "audio", -waitUs / 1000, lastDispatchCallUs / 1000
                                )
                            )
                        }
                    }
                    if (waitUs > DISPATCH_SLICE_MS * 1000) {
                        // Not due for a while yet -- sleep one bounded
                        // slice and recheck the head, rather than
                        // committing to this item's full remaining wait.
                        // A new, more urgent item (e.g. audio arriving at
                        // ~real time while this head is a video item
                        // pushed far into the future by a large negative
                        // audioScheduleCorrectionUs) could be submitted
                        // before this one's own time comes, and since
                        // nothing has been removed from the queue yet,
                        // the next loop iteration's peek() will correctly
                        // pick that up as the new head instead.
                        try {
                            Thread.sleep(DISPATCH_SLICE_MS)
                        } catch (_: InterruptedException) {
                            if (!running) break
                        }
                        continue
                    }
                    if (waitUs > 0) {
                        try {
                            Thread.sleep(waitUs / 1000, ((waitUs % 1000) * 1000).toInt())
                        } catch (_: InterruptedException) {
                            if (!running) break
                        }
                    }
                }
                // Actually due now (or skipWait, i.e. fastDrain) -- remove and dispatch it.
                // Re-polling rather than reusing `item` by reference: the
                // queue is a PriorityBlockingQueue, so this poll() is always
                // safe regardless of what else touched the queue between
                // the peek() above and here. That isn't purely academic:
                // dropToLatestKeyFrameIfBuffered() (via doResync(), on the
                // demux thread) *can* drain and re-populate this same queue
                // concurrently with this loop -- it only ever recycles
                // items it finds still sitting here (never one already
                // dispatched, so this can't itself cause a duplicate -- see
                // lastDispatchedAudioSeq/lastDispatchedVideoSeq's own
                // comment), but it does mean `taken` here is not guaranteed
                // to be the exact same item `item` referred to above; its
                // own waitUs was never rechecked against whatever the head
                // actually is by the time this runs. A harmless staleness
                // in the worst case (the priority queue still guarantees
                // whatever's returned is the smallest available right now),
                // not the "nothing else can have changed" guarantee this
                // comment used to claim.
                // See dispatchLock's own field comment for why this whole
                // take-and-dispatch step, not just the queue.poll() itself,
                // needs to be exclusive with drainAndDispatchNow(). Guards
                // a polled-but-null `taken` with an if rather than
                // `?: continue` -- a non-local continue out of this
                // synchronized block's own (inline, but still a lambda)
                // body needs an experimental compiler flag this project
                // doesn't otherwise enable; falling through to the bottom
                // of the while loop's own body (a no-op iteration) reaches
                // exactly the same `while (running)` recheck a continue
                // would have, just without jumping there directly.
                synchronized(dispatchLock) {
                val taken = queue.poll()
                if (taken != null) {
                // See lastDispatchedAudioPtsUs/lastDispatchedVideoPtsUs's
                // own field comment -- checked right here, before handing
                // off, since this is the one place both streams' pts are
                // still available (onVideoSubmit/onAudioSubmit only get
                // the raw bytes, nothing to check against downstream).
                if (taken.isVideo) {
                    val last = lastDispatchedVideoPtsUs
                    val lastSeq = lastDispatchedVideoSeq
                    if (last != null && taken.seq == lastSeq) {
                        android.util.Log.w(
                            "SlingboxPlayer",
                            "[pacer] video dispatch DUPLICATE (same item twice): pts %dus (rawPts=%d, seq=%d)".format(
                                taken.ptsUs, taken.rawPtsUs, taken.seq
                            )
                        )
                    } else if (last != null && taken.ptsUs < last) {
                        android.util.Log.w(
                            "SlingboxPlayer",
                            "[pacer] video dispatch order violation: pts %dus < previous %dus (rawPts=%d, seq=%d, prevSeq=%d)".format(
                                taken.ptsUs, last, taken.rawPtsUs, taken.seq, lastSeq ?: -1
                            )
                        )
                    }
                    lastDispatchedVideoPtsUs = taken.ptsUs
                    lastDispatchedVideoSeq = taken.seq
                } else {
                    val last = lastDispatchedAudioPtsUs
                    val lastSeq = lastDispatchedAudioSeq
                    if (last != null && taken.seq == lastSeq) {
                        android.util.Log.w(
                            "SlingboxPlayer",
                            "[pacer] audio dispatch DUPLICATE (same item twice): pts %dus (rawPts=%d, seq=%d)".format(
                                taken.ptsUs, taken.rawPtsUs, taken.seq
                            )
                        )
                    } else if (last != null && taken.ptsUs < last) {
                        android.util.Log.w(
                            "SlingboxPlayer",
                            "[pacer] audio dispatch order violation: pts %dus < previous %dus (rawPts=%d, seq=%d, prevSeq=%d)".format(
                                taken.ptsUs, last, taken.rawPtsUs, taken.seq, lastSeq ?: -1
                            )
                        )
                    }
                    lastDispatchedAudioPtsUs = taken.ptsUs
                    lastDispatchedAudioSeq = taken.seq
                }
                val callStartUs = nowUs()
                if (taken.isVideo) onVideoSubmit(taken.data, taken.boxTimeMs, "dispatch-thread") else onAudioSubmit(taken.data, taken.boxTimeMs, "dispatch-thread")
                lastDispatchCallUs = nowUs() - callStartUs
                // Logged directly (not just via the late-dispatch check
                // above) so a stall shows up even if the cushion absorbed
                // it without ever crossing DISPATCH_LATE_THRESHOLD_US --
                // 50ms is already far more than a plain queueInputBuffer()
                // call should ever take.
                if (lastDispatchCallUs > 50_000L) {
                    android.util.Log.d(
                        "SlingboxPlayer",
                        "[resync] onXSubmit stalled: %s call took %dms".format(
                            if (taken.isVideo) "video" else "audio", lastDispatchCallUs / 1000
                        )
                    )
                }
                } // if (taken != null)
                } // synchronized(dispatchLock)
                // Once drained to empty, normal paced dispatch resumes --
                // offsetUs is not force-reprimed here (that would
                // reintroduce the cushion's latency right after a resync
                // whose whole point was to reduce it), *unless*
                // rebaseOffsetOnceDrained() asked for exactly that -- see
                // its own comment for why it has to wait for this exact
                // moment (genuinely empty) rather than running immediately
                // like rebaseOffset() does.
                if (queue.isEmpty()) {
                    if (fastDrain) fastDrain = false
                    if (rebaseOnDrainRequested) {
                        offsetUs = null
                        // Deliberately does NOT also reset the submit
                        // floors here -- see rebaseOffset()'s own comment
                        // for the race this would reintroduce: this check
                        // (and the reset just above) run on the dispatch
                        // thread, while submit() (the demux thread) can be
                        // concurrently adding a new item right as this
                        // fires -- queue.isEmpty() being true the instant
                        // this was checked doesn't mean it still is by the
                        // time a floor reset here would run.
                        rebaseOnDrainRequested = false
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            // onVideoSubmit()/onAudioSubmit() touch the codecs, which
            // stopPlayback() can release concurrently from the main thread --
            // an uncaught exception here would kill the whole process, not
            // just this thread (confirmed the hard way elsewhere already).
            android.util.Log.e("SlingboxPlayer", "MediaPacer thread error", e)
        }
    }.also { it.isDaemon = true; it.start() }

    fun submitVideo(data: ByteArray, isKeyFrame: Boolean, boxTimeMs: Long) = submit(data, isVideo = true, isKeyFrame = isKeyFrame, boxTimeMs = boxTimeMs)
    fun submitAudio(data: ByteArray, boxTimeMs: Long) = submit(data, isVideo = false, isKeyFrame = false, boxTimeMs = boxTimeMs)

    /**
     * Assigns the next item (audio or video) a steady target time and
     * enqueues it for pacing. boxTimeMs is the box's own real presentation
     * time for this item (see StreamEntry.packetTimeMs) -- on the very
     * first call ever (or the first after reset()), it anchors offsetUs so
     * this item lands exactly cushionUs ahead of the live wall clock; every
     * call after that, from either stream, just reuses that same offset, so
     * the box's own timestamps (not arrival timing, not a synthesized
     * schedule) are what determine pacing for both streams from then on.
     */
    private fun submit(data: ByteArray, isVideo: Boolean, isKeyFrame: Boolean, boxTimeMs: Long) {
        // Only expected to be unavailable if a future stream type doesn't
        // carry this field -- falls back to "due immediately", rather than
        // crashing or silently misbehaving, since it shouldn't happen on
        // either path this app actually demuxes today.
        val seq = nextSeq++
        if (boxTimeMs < 0) {
            val n = nowUs()
            queue.add(QueuedItem(n, n, seq, isVideo, isKeyFrame, data, boxTimeMs))
            return
        }
        var offset = offsetUs
        if (offset == null) {
            offset = nowUs() + cushionUs - boxTimeMs * 1000
            offsetUs = offset
            // Diagnostic (logcat49.txt): a measurement-only avOffsetSec
            // blowup (growing past 10s with no real backlog -- vPending/
            // aPending both near 0 the whole time -- and confirmed by the
            // user as NOT audible) was seen starting right after a Settings
            // round-trip on one device. Whichever stream happens to submit
            // first after any reset/rebase is the one that anchors this
            // offset for BOTH streams from here on -- logging which one it
            // was, and its own boxTimeMs, settles whether that anchor choice
            // itself is where the two streams' measured positions actually
            // diverge.
            if (detailedLogsEnabled) {
                android.util.Log.d(
                    "SlingboxPlayer",
                    "[pacer] offsetUs anchored fresh by %s: boxTimeMs=%d cushionUs=%d -> offset=%d".format(
                        if (isVideo) "video" else "audio", boxTimeMs, cushionUs, offset
                    )
                )
            }
        }
        var rawPts = boxTimeMs * 1000 + offset
        // Defensive clamp: an item landing already wildly overdue under the
        // existing (otherwise still-correct) anchor means whichever cached
        // box-time field fed it (audioFrameTimeMs/videoFrameTimeMs in
        // PlayerActivity) is stale -- confirmed in practice, twice: once as
        // a 60+s-old item still sitting in this queue from well before a
        // restart (fixed by reset() being called on restart/Settings-
        // resolution-change), and again as a 26s-"overdue" item appearing
        // moments *after* that same reset() -- a fresh submit() whose own
        // boxTimeMs just happened to be older than whatever item had set
        // the post-reset anchor a moment earlier, with the anchor itself
        // perfectly correct both times. Clamping only *this* item's own
        // rawPts, not touching offsetUs, is deliberate: an earlier version
        // of this fix re-anchored offsetUs itself on this condition, which
        // -- being shared between both streams -- could shift the anchor
        // *out from under* the other stream's own still-queued, not-yet-
        // dispatched items, giving them a pts the dispatch thread's
        // priority queue would then place *after* this newer item despite
        // having been submitted first. Confirmed in practice as the actual
        // cause of a real, if mild, audio reordering/"blurby" regression
        // from that version. Clamping in place here instead only ever
        // affects this one item -- never retroactively invalidates the
        // ordering of anything already queued, from either stream.
        if (nowUs() - rawPts > STALE_SUBMIT_RESYNC_THRESHOLD_US) {
            android.util.Log.d(
                "SlingboxPlayer",
                "[pacer] stale submit clamped: %s item was %dms overdue".format(
                    if (isVideo) "video" else "audio", (nowUs() - rawPts) / 1000
                )
            )
            rawPts = nowUs() + cushionUs
        }
        // audioScheduleCorrectionUs's sign says which side is ahead (see
        // its own field comment), but only ever used here to *delay* --
        // never advance -- whichever stream that is: delaying costs
        // nothing (it's just more buffering), while advancing eats into
        // that stream's own lead time over "now", and once the needed
        // correction approaches the cushion it had, that stream starts
        // arriving at its dispatch point barely before (or after) it's
        // actually due. Confirmed in practice: this test file's video
        // consistently runs *ahead* of audio (the opposite direction from
        // every live box seen so far), and advancing audio to chase it
        // got stuck at a nonzero residual instead of reaching zero --
        // exactly that ceiling, not just slow convergence. Delaying
        // video instead, for that direction, has no such ceiling.
        val videoDelayUs = if (audioScheduleCorrectionUs < 0) -audioScheduleCorrectionUs else 0L
        val audioDelayUs = if (audioScheduleCorrectionUs > 0) audioScheduleCorrectionUs else 0L
        // See startCushionRamp()'s own comment. Computed fresh per submit()
        // call (not cached), so it keeps shrinking smoothly as real time
        // passes across many calls from both streams; self-clearing once
        // the ramp (both phases) has elapsed so this becomes a no-op again
        // without PlayerActivity needing to track or cancel it.
        val rampDeficitUs = cushionRampStartUs?.let { start ->
            val elapsed = nowUs() - start
            val phase1DurationUs = cushionRampPhase1DurationUs
            val tailUs = cushionRampTailUs
            when {
                elapsed < phase1DurationUs ->
                    // Flat RAMP_PHASE1_SPEED the whole time here, so the
                    // deficit closes at that constant, exactly-matching
                    // rate -- see startCushionRamp()'s own comment.
                    cushionRampCushionAtStartUs - ((1.0 - RAMP_PHASE1_SPEED) * elapsed).toLong()
                elapsed < phase1DurationUs + CUSHION_RAMP_DURATION_US -> {
                    val phase2Elapsed = elapsed - phase1DurationUs
                    tailUs - (tailUs * phase2Elapsed / CUSHION_RAMP_DURATION_US)
                }
                else -> {
                    cushionRampStartUs = null
                    0L
                }
            }
        } ?: 0L
        // How much of the ramp has actually completed so far -- 0.0 right
        // at the start (rampDeficitUs == the full cushion), 1.0 once it's
        // finished (rampDeficitUs == 0, or no ramp running at all right
        // now). videoDelayUs/audioDelayUs are scaled by this before being
        // added to pts below, for the same reason rampDeficitUs itself
        // exists: audioScheduleCorrectionUs keeps being computed and
        // potentially growing *during* control mode too (it's a
        // PlayerActivity-side field this class has no say over), even
        // though control mode's own direct-feed bypass means it has zero
        // effect on anything while that's active -- entirely dormant, not
        // suspended. The moment the ramp starts and submit() starts being
        // called again, that dormant correction would otherwise apply at
        // its full, current (possibly large) value immediately, on the
        // very first item -- stacking an un-ramped delay on top of a
        // cushion that's deliberately starting near zero. Confirmed in
        // practice (logcat43.txt) as a real, multi-second video freeze
        // right after control mode ended: corr had drifted to -1.23s
        // beforehand (dormant the whole time control mode was active), and
        // that full 1.23s of extra video delay landed on the very first
        // post-ramp item regardless of rampDeficitUs correctly starting
        // near zero. Scaling both delays by the same progress fraction the
        // cushion itself uses means a large dormant correction gets
        // reintroduced gradually alongside the cushion, instead of
        // reappearing in full the instant pacing resumes.
        val rampProgress = if (cushionRampCushionAtStartUs > 0) {
            (1.0 - rampDeficitUs.toDouble() / cushionRampCushionAtStartUs).coerceIn(0.0, 1.0)
        } else {
            1.0
        }
        val pts = rawPts - rampDeficitUs +
            (if (isVideo) (videoDelayUs * rampProgress).toLong() else (audioDelayUs * rampProgress).toLong())
        // See MAX_SCHEDULE_AHEAD_US's own comment: a source that can
        // deliver data faster than real time (e.g. a static file served
        // over plain HTTP, unlike a live box, which can never outrun its
        // own encode rate) would otherwise have this queue's span balloon
        // almost instantly to the source's *entire* duration, tripping the
        // auto-catchup logic below -- which assumes a large span always
        // means "we fell behind", the opposite of what's actually
        // happening here, and responds by aggressively skipping ahead
        // instead of letting playback proceed at its own correct pace.
        // Confirmed in practice: an HTTP test stream got "downloaded"
        // (read off the socket) almost instantly and then played back
        // nowhere near its own natural pace. Throttling the *submitting*
        // thread here instead keeps the queue's span from ever growing
        // large enough to trip that check in the first place -- the
        // calling (demux) thread just blocks until there's genuinely
        // cushionUs + MAX_SCHEDULE_AHEAD_US worth of lead time queued,
        // same as it would naturally be blocked waiting on the socket if
        // the source were pacing itself to real time to begin with.
        //
        // Deliberately rawPts here, not pts -- this must only react to
        // the *source* delivering data too fast, never to the AV
        // correction's own deliberate delay above, which can legitimately
        // push pts an arbitrary amount further ahead on purpose and isn't
        // "too fast" at all. Using pts here made this throttle fire on a
        // live box too once its needed correction grew past roughly
        // MAX_SCHEDULE_AHEAD_US, sleeping this thread -- which also reads
        // the one live socket, for both streams -- for real, repeated
        // stretches. Confirmed in practice as a previously-fine box
        // (weaker hardware, evidently needing a larger correction) going
        // choppy and distorted under these changes specifically: not a
        // decode bottleneck at all, but this thread being starved of time
        // to read the socket, by its own doing.
        val aheadUs = rawPts - nowUs() - cushionUs
        if (aheadUs > MAX_SCHEDULE_AHEAD_US) {
            val sleepUs = aheadUs - MAX_SCHEDULE_AHEAD_US
            try {
                Thread.sleep(sleepUs / 1000, ((sleepUs % 1000) * 1000).toInt())
            } catch (_: InterruptedException) {
            }
        }
        // Monotonic floor, per stream, on the actual dispatch-ordering key
        // (pts, not rawPts -- this must never affect rawPts, the one basis
        // excessBacklogUs/MAX_SCHEDULE_AHEAD_US above both still need
        // correction-independent). Confirmed in practice (logcat17.txt) as
        // a real, if small (tens of ms), source of genuine same-stream
        // reordering distinct from every anchor/timestamp bug fixed so
        // far: audioScheduleCorrectionUs (read fresh, right above) can
        // change by up to STEP_CAP_US between two submissions of the same
        // stream close enough together that their own natural pts gap is
        // smaller than that change -- observed as audio items landing a
        // few tens of ms *behind* the item submitted just before them,
        // which the dispatch thread's priority queue then (correctly, by
        // its own ordering contract) plays back-to-front relative to
        // submission order. Clamping up to the previous item's own pts
        // here (a tie, not a fabricated new value -- seq already breaks
        // ties correctly) prevents that regardless of which exact cause
        // produced the dip, the same way the stale-submit clamp above
        // already does for a different cause.
        val monotonicPts = if (isVideo) {
            val floor = lastSubmittedVideoPtsUs
            val p = if (pts < floor) floor else pts
            lastSubmittedVideoPtsUs = p
            p
        } else {
            val floor = lastSubmittedAudioPtsUs
            val p = if (pts < floor) floor else pts
            lastSubmittedAudioPtsUs = p
            p
        }
        queue.add(QueuedItem(monotonicPts, rawPts, seq, isVideo, isKeyFrame, data, boxTimeMs))
        val oldestQueuedRawPts = queue.peek()?.rawPtsUs
        // Subtracts the deliberate cushion before comparing to the
        // threshold -- without this, a larger cushion setting makes
        // ordinary, correctly-paced playback look like excess backlog all
        // by itself (the cushion IS queued depth, by design), triggering
        // this auto-catchup needlessly and more often the bigger the
        // buffer is -- confirmed in practice as A/V sync that got worse,
        // not better, at larger buffer sizes.
        //
        // Deliberately rawPtsUs on both sides, not ptsUs -- ptsUs has
        // audioScheduleCorrectionUs's delay baked into whichever stream
        // is currently ahead (video or audio -- see its own field
        // comment), so comparing a just-submitted item of one stream
        // (uncorrected) against an older item of the other (corrected,
        // pushed later) sitting at the queue's head inflates this span by
        // roughly the correction
        // amount itself, with no real backlog behind it at all -- the
        // bigger the correction, the more inflated. Confirmed in practice:
        // a live stream kept tripping this (and resyncing, and going
        // choppy) a few seconds after the slow drift corrector had ramped
        // up far enough, purely from this cross-stream artifact, not an
        // actual decode stall. rawPtsUs is the one basis both streams
        // always share regardless of correction, so this now measures the
        // real queued span only.
        //
        // audioScheduleCorrectionUs's own current magnitude is subtracted
        // too, same reasoning as cushionUs just above and not covered by
        // the rawPtsUs switch itself: whichever stream is being delayed
        // genuinely sits in this queue that much longer, by design -- a
        // real (not spurious) addition to the queued span, not a
        // measurement artifact, so rawPtsUs alone doesn't exclude it the
        // way it excludes the cross-stream inflation above. Confirmed in
        // practice (logcat34.txt): a sustained ~600ms correction, on top
        // of ordinary jitter, was enough on its own to push this over
        // AUTO_CATCHUP_THRESHOLD_US every 30-55s for several minutes
        // straight -- each resulting resync dumped a burst into audioPump,
        // whose own lingering elevated pendingCount then froze the slow
        // corrector via pumpsCalmEnough for a long stretch afterward,
        // compounding rather than resolving anything. abs() since either
        // direction (audio-delay or video-delay) adds the same kind of
        // real queued depth to whichever stream it applies to.
        //
        // Not granted at all while a cushion ramp is active, though --
        // PlayerActivity's own slow corrector is frozen for that whole
        // window (see its own avOffsetSec guard), so whatever
        // audioScheduleCorrectionUs happens to read here is just a stale
        // leftover from before the ramp started, not an actively-justified
        // ongoing need; subtracting it anyway grants a second, unrelated
        // allowance on top of the ramp's own target (which is already just
        // cushionUs, nothing more -- a well-behaved ramp's own span never
        // needs this at all). Confirmed in practice (logcat38.txt) as a
        // real, severe combination: with a large cushion and a correction
        // already near its own 1.5s cap when a ramp started, this
        // effectively disabled the one safety net that's supposed to work
        // regardless of avOffsetSec -- backlog grew unboundedly (into the
        // hundreds of KB, still climbing) for the ramp's entire length
        // with nothing to catch it, strictly worse than before either fix
        // existed.
        val correctionAllowanceUs = if (cushionRampStartUs != null) 0L else kotlin.math.abs(audioScheduleCorrectionUs)
        val excessBacklogUs = if (oldestQueuedRawPts != null)
            (rawPts - oldestQueuedRawPts) - cushionUs - correctionAllowanceUs
        else 0L
        if (!backlogSignaled && excessBacklogUs > AUTO_CATCHUP_THRESHOLD_US) {
            signalBacklog()
        }
    }

    /**
     * Drops whatever's queued and resets pacing state. doResync() uses it
     * only when pacing is off (otherwise it prefers draining, see
     * fastDrainBuffer(): dropping outright is visibly more disruptive for
     * an ordinary tap/offset resync). Also called from
     * restartAudioCodec(), resumeVideoForSettings() (when pacing gets turned
     * off), pauseVideoForSettings() and restartVideoForFormatChange():
     * confirmed in practice (the "late
     * dispatch: ... item 6xxxxms overdue" log lines) as the fix for a real
     * bug in the last two -- neither ever cleared this queue on its own, so a video
     * key frame queued *before* a resolution change (box-side restart or a
     * Settings round-trip) could sit here for a minute or more, then get
     * "jumped to" by a since-unrelated doResync() call and fed straight
     * into a decoder just reconfigured for the *new* resolution -- visibly
     * corrupted output (dark/blackout/color-shifted frames), not a clean
     * black screen, which is exactly what made it look like a resync bug
     * rather than a stale-backlog one.
     */
    fun reset() {
        // Counted (by stream) before clearing, same contract
        // dropToLatestKeyFrameIfBuffered() already establishes via these
        // same two fields -- callers that just orphaned a matcher entry
        // for every item sitting here (pushed back when each item was
        // first submitted, long before this queue itself saw it) need
        // these counts to drop exactly that many, or every later pop
        // returns a stale entry forever (see PtsMatcher.dropNewest()'s own
        // comment).
        lastDroppedVideoCount = queue.count { it.isVideo }
        lastDroppedAudioCount = queue.size - lastDroppedVideoCount
        queue.clear()
        backlogSignaled = false
        offsetUs = null
        // offsetUs is about to be re-anchored from scratch by whatever
        // submits next (fresh, small box-time-relative values) -- these
        // floors, from before this reset, would otherwise clamp every
        // later item up to a now-meaningless, much larger stale pts. Safe
        // to do unconditionally here, unlike rebaseOffset()/the dispatch
        // thread's own deferred rebase (see lastSubmittedAudioPtsUs's own
        // field comment for why those don't do this): every caller of
        // reset() is part of runSession() and runs on the demux thread, the
        // same single
        // thread submit() does, so there's no concurrent writer this could
        // race.
        lastSubmittedAudioPtsUs = Long.MIN_VALUE
        lastSubmittedVideoPtsUs = Long.MIN_VALUE
        // Also invalidates the *dispatch*-side comparison basis, not just
        // the submit-side floors just above -- confirmed in practice
        // (logcat44.txt) as a real, false-positive source otherwise: once
        // offsetUs gets a fresh anchor (and, if a cushion ramp happens to
        // already be running independently of this reset, its own
        // near-the-full-cushion rampDeficitUs on top), the first items
        // dispatched afterward legitimately land at a completely
        // different-scale pts than whatever was dispatched moments earlier
        // under the OLD anchor -- comparing against these stale values
        // (last updated before the reset) then reports a "dispatch order
        // violation" that isn't a real reordering at all, just two
        // incomparable eras of pts sitting next to each other. Synchronized
        // against dispatchLock since, unlike lastSubmittedXxxPtsUs just
        // above (read/written only by submit(), the same demux thread
        // reset() itself always runs on -- see its own comment), these are
        // also written by the dispatch thread's own take-and-dispatch step.
        synchronized(dispatchLock) {
            lastDispatchedAudioPtsUs = null
            lastDispatchedVideoPtsUs = null
            lastDispatchedAudioSeq = null
            lastDispatchedVideoSeq = null
        }
        // No longer zeroes audioScheduleCorrectionUs here (used to, on the
        // reasoning that a resync's own cause could be exactly what the
        // correction was reacting to, so it should start over cleanly
        // rather than carry a stale value forward). That reasoning doesn't
        // hold for a persistent, non-stall bias -- confirmed in practice
        // via logcat8.txt: a live bitrate change left a genuine ~1.7-2s
        // (once ~4.7s) lag that "draining" kept re-triggering every ~3s
        // (PlayerActivity's own hard avOffsetSec trigger, see its own
        // comment), and zeroing this right back down every single time
        // meant PlayerActivity's slow corrector could never accumulate
        // enough to make a dent in it -- the correction isn't actually
        // about *this* resync's cause at all, it's a property of the
        // device's own video/audio pipeline latency, which a resync
        // (backlog drop, clock re-anchor) doesn't change.
    }

    /**
     * Re-anchors offsetUs without touching the queue, backlog state, or
     * correction -- unlike reset(), this is meant to run proactively, once,
     * a few seconds into an ordinary session, not reactively on a resync.
     *
     * Why this needs to exist at all: confirmed in practice (logcat.txt,
     * logcat1.txt) that the anchor established from whichever item submits
     * *first* in a session can carry a large, one-time bias -- in one run,
     * avOffsetSec plateaued at 0.8-1.0s (corr pinned at its +300ms cap the
     * whole time, nowhere near enough to close that) for 22+ seconds
     * straight, and only improved once something later in the session
     * re-anchored things; in another, it plateaued at ~0.2s indefinitely,
     * same cap-pinned pattern. A user-initiated tap (which forces a real
     * resync) reliably produces a noticeably smaller residual than letting
     * a session just run from cold start -- the most likely explanation is
     * that the very first video key frame (uniquely larger/slower to
     * reassemble than any later frame, needed just to get the decoder
     * started at all) tends to be at or near whichever item actually
     * anchors offsetUs, baking its one-time-larger reassembly delay into
     * the anchor for the rest of the session, until something re-anchors
     * it. A later, ordinary frame doesn't carry that same one-time
     * penalty. PlayerActivity calls this once per session, a few seconds
     * after video first starts rendering, specifically so sessions get the
     * same benefit a tap already empirically provides, without requiring
     * one.
     */
    fun rebaseOffset() {
        offsetUs = null
        // Deliberately does NOT also reset lastSubmittedAudioPtsUs/
        // lastSubmittedVideoPtsUs here, unlike reset() -- an earlier
        // version did, which introduced a real race confirmed in practice
        // (logcat20.txt): this function is called from the UI thread (the
        // one-shot early-session timer) as well as the demux thread
        // (resumeVideoForSettings()), so resetting the floor here can race a
        // concurrent submit() call on the demux thread. If submit() reads
        // the still-live floor, clamps its item above it, and updates the
        // floor to that clamped value -- then this function's own reset
        // runs right after and wipes that update back to MIN_VALUE -- a
        // *later* submit() can then pass its own (now meaninglessly low)
        // floor check and land behind the earlier item still sitting in
        // the queue, which is exactly the swap this floor exists to
        // prevent. Leaving the floor untouched here means at worst the
        // next item or two gets clamped up to a now-stale pre-rebase
        // value -- a small, bounded, self-correcting latency blip, not a
        // reordering bug, and a clearly better trade than reintroducing
        // the race. reset() doesn't have this problem (queue.clear() and
        // its own floor reset there are provably demux-thread-only, the
        // same thread as submit(), so no concurrent writer can race it).
    }

    /**
     * Applies a new "Buffer size" setting live, without needing a full
     * reconnect. Confirmed in practice that this never happened on its
     * own: cushionUs used to be a plain constructor val, read fresh only
     * inside submit() -- the one caller, PlayerActivity's own
     * resumeVideoForSettings() (the Settings-closes-and-returns path),
     * runs on the same demux thread submit() does, so no synchronization
     * is needed here either. Deliberately doesn't touch anything else
     * (the queue, offsetUs, the submit floor) -- a buffer-size change on
     * its own doesn't invalidate any of that the way a format
     * restart/resolution change does; existing queued items just keep
     * using whatever cushion was in effect when they were submitted,
     * and only later ones see the new value.
     */
    fun updateCushion(newCushionUs: Long) {
        cushionUs = newCushionUs.coerceAtLeast(0)
    }

    /**
     * Like rebaseOffset(), but deferred until the queue has actually
     * drained to empty (see the dispatch loop's own check) -- the one
     * caller is doResync()'s "draining" branch, paired with
     * fastDrainBuffer(), and needs this specific timing instead of
     * rebaseOffset()'s immediate version.
     *
     * Why: fastDrainBuffer() only sets a flag -- the actual draining
     * happens asynchronously, over however long it takes, on this class's
     * own dispatch thread. Calling rebaseOffset() immediately (on the
     * caller's thread, not the dispatch thread) nulled offsetUs well
     * before that drain finished, so the very next item submitted (by the
     * demux thread, concurrently) re-anchored against the brand new
     * offset while a whole backlog of older items -- still anchored
     * against the *old* one -- was still sitting in the queue ahead of
     * it. If the new anchor shifted things earlier, that freshly-submitted
     * item could end up with a smaller pts than some of those older,
     * not-yet-dispatched ones -- and the dispatch thread's own priority
     * queue would then correctly, but unhelpfully, dispatch the newer one
     * first and the older ones right after: video visibly jumping forward
     * and then back to an earlier moment. Confirmed in practice as
     * matching exactly what was reported -- "video jumping momentarily
     * back and forth... only sometimes", specifically on tap/IR, which is
     * exactly what triggers this branch. Waiting for the queue to
     * genuinely empty out first (the same moment fastDrain's own flag
     * clears) means there's nothing old left for a newly-anchored item to
     * jump ahead of.
     */
    fun rebaseOffsetOnceDrained() {
        rebaseOnDrainRequested = true
    }

    /**
     * Starts a decaying reduction of the deliberate cushion delay for both
     * streams, shrinking from the full cushion (effectively ~0 added delay)
     * back to 0 (full cushion restored), in two phases -- see submit()'s
     * own use of cushionRampStartUs/cushionRampPhase1DurationUs/
     * cushionRampTailUs for the exact math:
     *
     * 1. A flat-speed phase, lasting however long it takes to close the
     *    deficit down to just [tailUs] left, holding the *same* constant
     *    rate the whole time (RAMP_PHASE1_SPEED -- see its own comment).
     *    Replaced an earlier version that instead picked a single speed to
     *    exactly cancel a *fixed*-duration ramp -- confirmed in practice as
     *    needing to floor that speed for any sufficiently large cushion
     *    (a slower speed would have been more disturbing than the
     *    crackling it was meant to avoid), which left the fixed duration
     *    unable to actually close the whole deficit in time, audibly
     *    crackling anyway for exactly that case. Letting the duration
     *    float instead (longer for a bigger cushion) while keeping the
     *    speed itself always exactly RAMP_PHASE1_SPEED removes the
     *    mismatch that caused that: this phase never needs flooring,
     *    because it never asks for anything other than the floor speed to
     *    begin with.
     * 2. A short tail, [tailUs] (a few frames' worth, deliberately small --
     *    see the caller) decaying to 0 over the fixed CUSHION_RAMP_DURATION_US,
     *    the same linear-decay shape phase 1 of the original single-phase
     *    version used, but now only ever asked to close a few frames'
     *    worth of deficit -- small enough that the speed *that* shape
     *    implies (CUSHION_RAMP_DURATION_US / (CUSHION_RAMP_DURATION_US +
     *    tailUs), computed in applyAudioCushionRampSlowdown()) comfortably
     *    stays above RAMP_PHASE1_SPEED on its own, with no flooring needed
     *    there either, regardless of how large the overall cushion is.
     *
     * Why this exists at all: PlayerActivity's control mode bypasses this class
     * entirely (frames go straight to the decoders, see its own field
     * comment), so the moment it ends, offsetUs is still whatever it was
     * before control mode started -- unaffected, since nothing was ever
     * submitted here to touch it. The box kept broadcasting in real time
     * the whole time control mode was active, so the very next item
     * submitted here computes to a rawPts of roughly "now + cushionUs",
     * exactly like any ordinary item always does -- meaning the dispatch
     * thread then has to wait out a full cushionUs before it can dispatch
     * that first item, even though there's no actual backlog behind it to
     * justify that wait (control mode never queued anything here to begin
     * with). The result, confirmed in practice as very visible with a
     * large cushion: a clean freeze lasting roughly one cushionUs, right
     * when control mode ends, before playback resumes normally.
     *
     * Safe in the same sense fastDrainBuffer()/videoCatchUpActive are safe,
     * just via a different route: this never asks for more than 1x
     * real-time decode throughput, because there's no backlog being
     * caught up on at all -- content keeps arriving at its own natural
     * real-time pace throughout and after control mode (nothing was ever
     * withheld), and this only ever changes how much of the deliberate
     * delay margin gets applied to that normally-paced content, not how
     * fast it needs to be decoded. Applied identically to both streams
     * (unlike audioScheduleCorrectionUs), so it can't skew them apart from
     * each other, same principle as cushionUs itself (see class doc).
     */
    fun startCushionRamp(tailUs: Long) {
        val cushionNow = cushionUs
        val tail = tailUs.coerceIn(0L, cushionNow)
        cushionRampCushionAtStartUs = cushionNow
        cushionRampTailUs = tail
        // How long phase 1 alone takes to close (cushionNow - tail) worth
        // of deficit at a flat RAMP_PHASE1_SPEED: that speed means content
        // consumes (1 - RAMP_PHASE1_SPEED) wall-time-seconds of deficit per
        // wall-time-second, so closing a given deficit takes
        // deficit / (1 - RAMP_PHASE1_SPEED).
        cushionRampPhase1DurationUs = ((cushionNow - tail).coerceAtLeast(0L) /
            (1.0 - RAMP_PHASE1_SPEED)).toLong()
        cushionRampStartUs = nowUs()
    }

    /**
     * Dispatches whatever's currently queued back-to-back instead of paced
     * one item at a time, draining the deliberate buffer cushion quickly.
     *
     * Back in use by doResync()'s "draining" branch (see its own comment)
     * -- was swapped out for reset() for a spell on the theory that any
     * genuine video backlog here demanded more decode throughput than the
     * device could supply, but dropping frames outright turned out to be
     * more visibly disruptive (forced decoder restarts, no reference
     * picture) than the burst-decode risk this was avoiding, so it's back
     * as the default. Nothing here is dropped, so audio/videoPtsMatcher
     * never need adjusting for anything this method itself does -- unlike
     * reset()/dropToLatestKeyFrameIfBuffered(), which do discard entries.
     */
    fun fastDrainBuffer() {
        fastDrain = true
    }

    // Raises the submit()-time floor (see lastSubmittedAudioPtsUs/
    // lastSubmittedVideoPtsUs's own comment) to at least this item's own
    // pts, without touching the item -- for an item re-entering the queue
    // through some path *other* than submit() itself (currently only
    // dropToLatestKeyFrameIfBuffered(), just below). Confirmed in practice
    // (logcat19.txt) as a real, remaining gap after submit()'s own floor
    // enforcement: that only keeps each stream's own successive submit()
    // calls in order, but has no way to know about an older item this
    // function just put back into the queue outside of submit() -- a
    // freshly-submitted item could pass its own (correctly-enforced)
    // floor check and still land, validly by that check, behind one of
    // these older re-queued items, reported as every single tap causing
    // a video glitch (the "skip to keyframe" branch below is exactly
    // doResync()'s tap-triggered path).
    private fun raiseSubmitFloor(item: QueuedItem) {
        if (item.isVideo) {
            if (item.ptsUs > lastSubmittedVideoPtsUs) lastSubmittedVideoPtsUs = item.ptsUs
        } else {
            if (item.ptsUs > lastSubmittedAudioPtsUs) lastSubmittedAudioPtsUs = item.ptsUs
        }
    }

    /**
     * On resync: if a video key frame is already sitting in the backlog
     * (common when pacing has let the network run ahead of real-time
     * playback), jump straight to it and keep playing from there, dropping
     * everything queued before it -- audio and video alike, since they
     * share this one queue, so a jump can never leave the two out of step
     * with each other. Returns true if it found and kept one -- the caller
     * should treat that as an already-complete resync.
     *
     * If there's no key frame to jump to, this is a true no-op: the queue is
     * left exactly as it was (drained-then-restored, not discarded), nothing
     * else changes, and the caller should not fall back to dropping anything
     * or waiting for a fresh key frame from the network -- a tap with nothing
     * to jump to should not disrupt ongoing playback at all. Always false
     * (and a no-op) when pacing is off, since items go straight to their
     * decoders in that mode and never accumulate here to begin with.
     */
    fun dropToLatestKeyFrameIfBuffered(): Boolean {
        // poll() always returns the smallest ptsUs first (see queue's own
        // comment), so drained comes out in ascending pts order regardless
        // of submission order -- indexOfLast below is therefore genuinely
        // "the key frame with the latest pts", not just "the last one that
        // happened to arrive".
        val drained = ArrayList<QueuedItem>(queue.size)
        while (true) {
            val f = queue.poll() ?: break
            drained.add(f)
        }
        val keyIdx = drained.indexOfLast { it.isVideo && it.isKeyFrame }
        backlogSignaled = false
        if (keyIdx < 0) {
            // Nothing to jump to -- put everything back exactly as it was.
            // This must be a true no-op on the queue, not a silent discard.
            for (f in drained) {
                queue.add(f)
                raiseSubmitFloor(f)
            }
            lastDroppedVideoCount = 0
            lastDroppedAudioCount = 0
            return false
        }
        for (i in keyIdx until drained.size) {
            queue.add(drained[i])
            raiseSubmitFloor(drained[i])
        }
        // What's actually being discarded here is drained[0 until keyIdx] --
        // the caller (doResync()) needs these exact counts, split by
        // stream, to keep PlayerActivity's own videoPtsMatcher/
        // audioPtsMatcher in step: those were already pushed to (at
        // submitVideoFrame/submitAudioFrame time, before this queue ever
        // saw them) for every item in `drained`, including the ones just
        // re-queued above -- dropping the wrong count, or from the wrong
        // end, would desync a debug display forever rather than just for
        // this one event.
        lastDroppedVideoCount = (0 until keyIdx).count { drained[it].isVideo }
        lastDroppedAudioCount = keyIdx - lastDroppedVideoCount
        return true
    }

    /**
     * Drains everything currently queued, in the exact order poll() would
     * have dispatched it (the queue's own (ptsUs, seq) ordering -- see its
     * own comment), and hands each item to onVideoSubmit/onAudioSubmit
     * *right now* instead of waiting on this pacer's own dispatch thread --
     * the exact same per-item call the dispatch thread itself would have
     * made (see its own call site), so this gets the same audio
     * backlog-capping (onAudioSubmit's own dropOldestIfExceeding() call)
     * that every ordinary dispatched item gets. Used by doResync() right
     * after dropToLatestKeyFrameIfBuffered() (or when nothing was even
     * buffered to jump to) while controlModeActive: that bypass only
     * applies to frames arriving *after* a tap, so whatever was still
     * sitting here from before needs to be handed off this way too, or the
     * dispatch thread would otherwise still send it out on its own
     * schedule, racing the direct-feed path control mode uses for
     * everything else (see controlModeActive's own field comment,
     * logcat22.txt / logcat23.txt).
     *
     * An earlier version of this handed items straight to videoPump/
     * audioPump itself (bypassing onVideoSubmit/onAudioSubmit, and so
     * bypassing the audio cap too) -- confirmed in practice (logcat24.txt)
     * as a real regression: a tap draining a multi-second buffer cushion's
     * worth of accumulated audio straight into the pump in one go, with
     * nothing capping it, reliably wedged the audio decoder (the "pump
     * stuck at N pending" watchdog firing repeatedly) and threw off a/v
     * convergence for a while after each one.
     */
    fun drainAndDispatchNow() {
        // See dispatchLock's own field comment -- this is the other side of
        // the exact race that comment describes: without this, the regular
        // dispatch thread's own loop could independently poll() and dispatch
        // an item from this same queue at the same moment this function is
        // draining and dispatching the rest of it from a different thread.
        synchronized(dispatchLock) {
            while (true) {
                val f = queue.poll() ?: break
                // Keeps these accurate for whatever the regular dispatch
                // thread checks its own next item against, same as it
                // updates them itself for each item it dispatches -- not
                // re-checked for a violation here too, since everything
                // handed off in this loop is already guaranteed correctly
                // ordered (one straight poll() loop over the same priority
                // queue), just not yet reflected in these fields.
                if (f.isVideo) {
                    lastDispatchedVideoPtsUs = f.ptsUs
                    lastDispatchedVideoSeq = f.seq
                } else {
                    lastDispatchedAudioPtsUs = f.ptsUs
                    lastDispatchedAudioSeq = f.seq
                }
                if (f.isVideo) onVideoSubmit(f.data, f.boxTimeMs, "drain-now") else onAudioSubmit(f.data, f.boxTimeMs, "drain-now")
            }
        }
    }

    // See dropToLatestKeyFrameIfBuffered()'s own comment just above.
    var lastDroppedVideoCount: Int = 0
        private set
    var lastDroppedAudioCount: Int = 0
        private set

    fun shutdown() {
        running = false
        queue.clear()
        thread.interrupt()
    }
}
