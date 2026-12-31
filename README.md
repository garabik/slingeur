# Slingeur

This is an alternate Android client for Slinger/slingbox. It can connect directly 
to a Slingbox, if reachable by an IP number (or DNS record); or to a
running Gerry Dazoo's [Slinger server](https://github.com/GerryDazoo/Slinger)
as an alternative to an existing Slinger player or `ffplay`.

Current package is here: https://github.com/garabik/slingeur/releases/download/v1.5/slingeur-1.5-debug.apk


*Warning*: this is vibe-coded, with the help of Claude Sonnet 5 and later Opus
5.6. Claude wrote all the code, based on Python implementation of Slinger
server, video stream capture analysis and a lot of debugging and error-hunting,
without access to an original client. It took about one week of intense
discussion and iterative extending and testing, on and off, and two months of
chasing disturbing playback bugs.

This has been tested only with Slingbox ProHD and 500.

Worth repeating for new users: if installing a Slingbox, make sure outgoing TCP
port 5678 is blocked (or the Slingbox cannot reach wide internet), otherwise it
will be intentionally bricked by Sling Media.


The primary motivation for the development was to have a reliable client for an
Android settop box (a cheap, unreliable and low powered one), that is,
working in landscape, controlled by a keyboard (or Android remote control) and
preferably with low latency playback. Something that my 
[web player](https://github.com/garabik/Slinger/tree/remux-video) definitely isn't.

But it has also some nice features for handheld devices with a touchscreen,
such as remote-on-tap, pinch-zoom&pan, volume control by sliding a finger on
the right border, brightness control by sliding a finger on the left border;
and some features for being used on Android TV (on-screen navigable virtual remote).

Native Android Slingbox client (Kotlin, direct `MediaCodec`, no ExoPlayer) —
talks to a Slingbox (Solo/Pro/ProHD, or 350/500/M1/M2/240) directly over its
own protocol, or to a `slingbox_server.py` instance over plain HTTP ("Slinger
server" mode).

The minimum required Android version is 5.0 (Lollipop, untested).

## License

To an extent anything produced by a LLM can be licensed, consider this
software to be under the [WTFPL](https://www.wtfpl.net/) version 2 license.

## Building

```
./gradlew assembleDebug
```

or open this folder in Android Studio and let it sync. Needs the Android
SDK (`sdk.dir` in `local.properties`, or `ANDROID_HOME`/`ANDROID_SDK_ROOT`
set) with `platform-tools`, `platforms;android-34`, and `build-tools;34.0.0`
installed (`compileSdk`/`targetSdk` 34; `minSdk` 21). No other dependencies
beyond the standard Android/Kotlin Gradle plugins — `org.json` (used for the
saved-boxes list) and `android.widget`/`android.media` are all part of the
platform SDK, nothing extra to fetch. Built APK ends up at
`app/build/outputs/apk/debug/slingeur-$VERSION-debug.apk`.

## Usage

1. **Add a Slingbox**: on the main screen, tap *Manage Slingboxes* and add
   one (name, host, port, password, video source, type). Multiple boxes can
   be saved; pick the active one with the radio list on the main screen.
   If connecting to a Slinger server, password and all other settings will
   be ignored, those in server's `config.ini` will be used. You can use
   `http://server:port/baseurl` in the host field, if it has the `port`, the value from
   the port field will be ignored.
2. **Play**: select a box and tap *Play*.
3. **While watching**:
   - Tap the video to show/hide the remote and top bar.
   - Drag the right edge of the screen for volume, the left edge for
     brightness.
   - Swipe (up/down or right/left) to change channel up/down.
   - Pinch to zoom (up to 4×); drag to pan while zoomed, double tap to
     return to normal size.
   - *Custom* on the remote opens a grid with all the raw IR codes (1 to 81).
4. **Settings** (on the remote, or `Tab`/`w`/long-press `Menu` on a keyboard):
   resolution/bitrate/etc. for the current box, plus shared player
   preferences (aspect ratio, decoder, controlling mode, buffer size,
   fullscreen, clock, debug line). Back cancels without saving.
5. **Manage Slingboxes**: add/remove boxes, edit connection details and
   per-box stream parameters.
6. **Manage remotes**: import, export or remove your own remotes, see
   [Custom remotes and keys](#custom-remotes-and-keys).

## Keyboard bindings

A physical/Bluetooth keyboard can drive the whole remote. This is modelled
after AB Cryptobox, but should be applicable to other remotes, with more or
less usability. Slinger custom remotes are not supported.

* 0–9:    Number keys
* Enter / Space / D-pad center:   OK
* Arrow keys: Left/Right/Up/Down (D-pad navigation on the remote; pans the
  picture instead while zoomed in)
* Page Up / Down: Page Up/Down
* m / M (shift):  Menu / Mute (remote)
* g / G (shift):  Guide / Green button (vmod)
* s:    Sat 
* f:    Favourite group
* i:    Info
* x:    Exit
* Del (either KEYCODE_DEL or KEYCODE_FORWARD_DEL, depending on the keyboard/remote):    Exit (same as x)
* l:    Last
* p:    Power
* R / Y / B / G (uppercase, with a shift): coloured buttons (find/txt/audio/vmod)
* Dedicated colour keys:    the same coloured buttons as above
* Channel Up / Channel Down: channel up/down (same as the on-screen up/down buttons)
* Media keys (Play / Pause / Play-Pause / Stop / Rewind / FF / Record): Media control
* Tab / w:   Open Settings
* long-press Menu / Settings key: Open Settings
* Menu:  Menu
* Zoom in / z: Cycle zoom: 2× → 3× → 4× → off
* Zoom out: Cycle zoom in reverse: 4× → 3× → 2× → off
* c:    Toggle onscreen remote (same as tapping the screen)
* long-press c:  Toggle onscreen remote, make it navigable
* long-press OK:    the same as long-press c
* teletext key:     the same as long-press c
* a / Captions: Cycle aspect ratio (4:3, 16:9, fit screen, zoom 4/3)

For limited physical remotes (such as those commonly used with Android TV), you
can long-press OK (or the TELETEXT key, if there is one) to bring the on-screen
remote up, and then use the D-pad keys and OK to navigate virtual remote
buttons. However, long-pressing the OK will also fire an extra OK remote event
(and long-pressing the Menu key will fire an extra Menu remote control event),
but it is still better than not being able to use the remote at all.

Unmapped keys (volume, back, etc.) pass through to normal Android handling.
Held keys don't flood the box with repeated IR sends, except panning, which
repeats smoothly.

Pressing a key, tapping or swiping the screen switches to a "Controlling" mode
(frames are played as soon as they arrive, the buffer is drained) to have the
lowest possible latency. This mode reverts to normal after 5 seconds of
inactivity. See *Controlling mode* below to change this.

All of this (except for Back, Home and the special meaning of the arrow keys and
OK described above) can be changed:

## Custom remotes and keys

What the on-screen buttons, keys and swipes do is described by a plain text file,
a *remote*. To make your own:

1. In *Manage remotes*, export the default one. It explains how it is written, and
   lists the names of all the buttons, keys and actions.
2. Edit a copy. It only needs the lines you want to change.
3. Import it in *Manage remotes*. Lines with mistakes are reported and skipped.
4. Choose it for your Slingbox in *Manage Slingboxes*. Each Slingbox can have a
   different one, since the IR codes depend on the receiver connected to it.

For example:

```ini
[buttons]
# another IR code, the label stays
mute = 20
# another label, the code stays
menu = "HOME"
# hide a button
green = none
# a new button, sending two codes
netflix = "NFLX" 33,42
# switch the receiver off, then quit
power = "OFF" 1,@quit

[keys]
N = netflix
shift+N = mute
long+I = settings
SWIPE_LEFT = last
```

To find out what a key is called, turn on *Show debug messages* in the settings
and press it in the player.

## Settings

Some of the settings explained:

* **Resolution**: 640×480 is the maximum supported on ProHD composite input; to go further, you need component or Slingbox 350 etc. (untested)
* **Frame rate**: asks Slingbox for this frame rate. Depends on the resolution. 30 or 25 is a good choice.
* **Aspect ratio**: use this aspect ratio for the video. Fit -- fits the screen; Zoom -- assumes 16/9 and zooms to 4/3 of the size (for letterboxed 16:9 within 4:3 broadcasting)
* **Video decoder**: use Auto or Hardware, unless you have problems
* **Buffer size**: size of playback buffer, in video frames. Set to 0 for low latency if you have very stable network connection; a small number (2 or 3) is recommended.
* **Controlling mode**: *Always* submits A/V frames to the decoder as soon as they arrive, ensuring the lowest possible latency for remote events (causes A/V desynchronization and stuttering); *On interaction* (default) changes to that mode for 5 seconds after a keypress, tap or swipe;  *Never* always plays through the buffer.
* **Low latency mode**: instruct Android decoder to use low-latency mode, if available. Keep On, unless you have audio/video sync or other problems.
* **Fast video relaunch**: if on, resume video immediately upon returning from the Settings, starting with the last received Key frame (can be glitched until the next one). Otherwise, keep playing just the audio until the next Key frame. Some cheap chipsets crash when checked; if this works for you, switch to On.

