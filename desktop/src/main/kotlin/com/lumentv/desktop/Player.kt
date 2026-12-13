package com.lumentv.desktop

import com.lumentv.core.asHttp
import com.lumentv.data.Segments
import com.lumentv.data.xtream.Presence
import com.lumentv.data.xtream.ScreenGuard
import com.lumentv.data.xtream.XtreamApi
import com.lumentv.data.xtream.XtreamCredentials
import com.sun.jna.NativeLibrary
import kotlinx.coroutines.runBlocking
import uk.co.caprica.vlcj.binding.support.runtime.RuntimeUtil
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.base.State
import uk.co.caprica.vlcj.player.component.EmbeddedMediaPlayerComponent
import uk.co.caprica.vlcj.player.embedded.fullscreen.adaptive.AdaptiveFullScreenStrategy
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import java.awt.Toolkit
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.AbstractAction
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.border.EmptyBorder

/** The embedded VLC engine (resources\windows\vlc), loaded once. */
object Vlc {
    val dir: File by lazy {
        val res = System.getProperty("compose.application.resources.dir")?.let { File(it, "vlc") }
        listOfNotNull(res, File("resources/windows/vlc"), File("desktop/resources/windows/vlc")).first { File(it, "libvlc.dll").exists() }
    }

    val factory: MediaPlayerFactory by lazy {
        NativeLibrary.addSearchPath(RuntimeUtil.getLibVlcCoreLibraryName(), dir.absolutePath)
        NativeLibrary.addSearchPath(RuntimeUtil.getLibVlcLibraryName(), dir.absolutePath)
        // Audio: DirectSound by default (WASAPI crackles with some sound cards / mixers such as the GoXLR) and the
        // high-quality resampler, which VLC also uses to follow the clock of live streams.
        MediaPlayerFactory("--no-video-title-show", "--quiet", "--network-caching=3000", "--live-caching=3000", "--no-snapshot-preview",
            "--avcodec-hw=any", "--aout=${System.getenv("LUMEN_AOUT") ?: Store.audioOut}", "--audio-resampler=samplerate")
            .also { f -> PlaybackLog.attach(f) }
    }
}

/**
 * What playback went through (starts, buffering, stalls, reconnections, VLC network warnings), in
 * %APPDATA%\LumenTV\lecture.log, at most 300 KB (then lecture.old.log). Addresses are removed: they hold the
 * subscription's login.
 */
object PlaybackLog {
    private val file = File(Store.dir, "lecture.log")
    private val time = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.FRANCE)
    private val url = Regex("[a-zA-Z][a-zA-Z0-9+.-]*://\\S+")
    // VLC's network side: what explains a stall (connection cut, slow server, end of data, reconnect).
    private val modules = setOf("http", "access", "tls", "stream", "cache_read", "prefetch", "main", "mkv", "mp4", "es", "ts", "adaptive")
    private val words = Regex("(?i)reconnect|connection|timeout|timed out|eof|end of|cannot|failed|error|refus|reset|buffer|too slow|seek")
    private var log: uk.co.caprica.vlcj.log.NativeLog? = null
    private var minute = 0L
    private var inMinute = 0

    /** At most 20 VLC lines a minute: some warnings repeat many times a second. */
    @Synchronized private fun allowed(): Boolean {
        val m = System.currentTimeMillis() / 60_000
        if (m != minute) { minute = m; inMinute = 0 }
        return ++inMinute <= 20
    }

    @Synchronized fun line(text: String) {
        runCatching {
            if (file.length() > 300_000) { File(Store.dir, "lecture.old.log").delete(); file.renameTo(File(Store.dir, "lecture.old.log")) }
            file.appendText("${time.format(java.util.Date())}  ${text.replace(url, "<adresse>")}\n")
        }
    }

    fun attach(f: MediaPlayerFactory) {
        log = runCatching {
            f.application().newLog().apply {
                level = uk.co.caprica.vlcj.log.LogLevel.WARNING
                addLogListener { level, module, _, _, _, _, _, message ->
                    if (module in modules && words.containsMatchIn(message) && allowed()) line("vlc $level $module: $message")
                }
            }
        }.getOrNull()
    }
}

/**
 * One player window at a time; opening something else while it is open replaces what plays.
 * Keys: Espace pause · ←/→ 10 s · ↑/↓ volume · F ou double-clic plein écran · M muet · N épisode suivant · Échap.
 * A stream that stalls or drops is reopened where it stopped (see watchStream); what happens is kept in [PlaybackLog].
 */
class PlayerWindow private constructor(private val state: AppState) {
    private val frame = JFrame("Lumen TV")
    private val component = EmbeddedMediaPlayerComponent(Vlc.factory, null, AdaptiveFullScreenStrategy(frame), null, null)
    private val player get() = component.mediaPlayer()
    private var item: PlayItem? = null
    private var lastSaved = 0L
    private var lastBeat = 0L
    private var presenceKey: String? = null
    private var lastMove = System.currentTimeMillis()
    private var nextDismissed = false
    private var skipped = false
    private var learnIntroAt = 0L
    private var speedIndex = 2
    private var overlayOn = false
    /**
     * A live channel paused, or held up by a stall, plays behind live: by [lagMs] in all. "Revenir au direct" shows
     * during the pause and, once the delay reaches [com.lumentv.core.LiveLag.MIN_MS], for a while after it grew ([com.lumentv.core.LiveLag.SHOWN_MS]).
     */
    private var lagMs = 0L
    private var lagAt = 0L
    private var pausedSince = 0L
    // Live watchdog: a channel that stops (stream closed, error, picture stuck) is reopened, 1 s to 15 s apart.
    private var liveAttempt = 0
    /** Tracks picked in the menus for this episode/film ("" = subtitles off), kept over reconnections. */
    private var pickedAudio: String? = null
    private var pickedSubs: String? = null
    /** VLC says "playing" again after each pause: the languages are applied once per start only. */
    private var languagesApplied = false
    private var reconnectAt = 0L
    private var liveTime = -1L
    private var liveTimeChangedAt = 0L
    private var openedAt = 0L
    private var stallSince = 0L
    /** Recap / intro / credits of the current episode (TheIntroDB), or null: then the learned markers are used. */
    @Volatile private var segments: Segments? = null
    private var skippedRecap = false
    private val speeds = listOf(0.75f, 0.9f, 1f, 1.25f, 1.5f, 2f)

    // ---- Widgets ----------------------------------------------------------------------------------------------
    private val title = JLabel().apply { font = Ui.font(16, true); foreground = Ui.text }
    private val subtitle = JLabel().apply { font = Ui.font(13); foreground = Ui.dim }
    private val badge = JLabel().apply { font = Ui.font(12, true); foreground = Ui.dim }
    private val message = JLabel("").apply { font = Ui.font(13); foreground = Ui.dim }
    /** Until when a notice ("Connexion lente…") stays up, over the buffering percentage and with the controls shown. */
    private var noticeUntil = 0L
    private val timeNow = JLabel("").apply { font = Ui.font(12); foreground = Ui.dim }
    private val timeEnd = JLabel("").apply { font = Ui.font(12); foreground = Ui.dim }
    private val seek = SeekBar { f -> val cu = item?.catchup; val len = player.status().length(); if (cu != null) moveCatchup((cu.durationMs * f).toLong()) else if (len > 0) jumpTo((len * f).toLong()) }
    private val playPause = Bubble(Ui.PAUSE, tooltip = "Pause / lecture (Espace)", size = 56, primary = true) { togglePause() }
    private val fullBtn = Bubble(Ui.FULL, tooltip = "Plein écran (F)") { toggleFullScreen() }
    private val muteBtn = Bubble(Ui.VOLUME, tooltip = "Muet (M)", size = 36) { toggleMute() }
    // The volume is kept between sessions and applied to every new video: VLC would otherwise play at its own level,
    // whatever the bar shows.
    private val volumePrefs = java.util.prefs.Preferences.userRoot().node("lumentv")
    private val volume = VolumeBar { v -> setVolume(v) }.apply { value = volumePrefs.getInt("volume", 100).coerceIn(0, 100) }
    private val speedBtn = Bubble(Ui.SPEED, "1.0x", "Vitesse de lecture") { cycleSpeed() }
    private val back10 = Bubble(Ui.BACK10, tooltip = "Reculer de 10 s (←)") { skip(-10_000) }
    private val fwd30 = Bubble(Ui.FWD30, tooltip = "Avancer de 30 s") { skip(30_000) }
    private val restart = Bubble(Ui.RESTART, tooltip = "Reprendre au début") { if (item?.catchup != null) moveCatchup(0) else jumpTo(0) }
    private val nextBtn = Bubble(Ui.NEXT, tooltip = "Épisode suivant (N)") { playNext() }
    private val skipIntro = Bubble(label = "Passer le récap / l'intro", subtle = true, size = 38) { skipIntro() }
    private val nextCard = Bubble(Ui.NEXT, "Épisode suivant", subtle = true, size = 38) { playNext() }
    private val backToLive = Bubble(label = "Revenir au direct", subtle = true, size = 32) { goLive() }
    private val nextClose = Bubble(Ui.CLOSE, tooltip = "Finir celui-ci", subtle = true, size = 38) { nextDismissed = true; refreshActions() }
    private val top = ShadePanel(fromTop = true).apply { layout = BorderLayout() }
    private val bottom = ShadePanel(fromTop = false)
    private val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 10, 0))
    private val seekRow = JPanel(BorderLayout(10, 0))
    /** Transparent window kept by VLC exactly over the picture: the controls float, the video never resizes. */
    private val overlay = javax.swing.JWindow(frame)

    init {
        frame.iconImage = javax.imageio.ImageIO.read(PlayerWindow::class.java.getResource("/icon.png"))
        frame.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
        frame.size = Dimension(1280, 800)
        frame.minimumSize = Dimension(720, 480)
        frame.setLocationRelativeTo(null)
        frame.contentPane.background = Ui.bg
        frame.layout = BorderLayout()
        frame.add(component, BorderLayout.CENTER)
        component.addComponentListener(object : java.awt.event.ComponentAdapter() { override fun componentResized(e: java.awt.event.ComponentEvent) = applyFormat() })
        overlay.background = Color(0, 0, 0, 0)
        val root = JPanel(BorderLayout()).apply { isOpaque = false }
        root.add(buildTop(), BorderLayout.NORTH)
        val south = JPanel(BorderLayout()).apply { isOpaque = false }
        south.add(actions, BorderLayout.NORTH); south.add(buildBottom(), BorderLayout.CENTER)
        root.add(south, BorderLayout.SOUTH)
        overlay.contentPane = root
        val awake = object : MouseAdapter() { override fun mouseMoved(e: MouseEvent) = wake() }
        listOf(root, top, bottom).forEach { it.addMouseMotionListener(awake) }
        keys(overlay.rootPane)
        frame.addWindowListener(object : WindowAdapter() { override fun windowClosing(e: WindowEvent) = close() })
        val surface = component.videoSurfaceComponent()
        surface.background = Color.BLACK
        surface.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) toggleFullScreen() else if (e.clickCount == 1) togglePause() }
        })
        surface.addMouseMotionListener(object : MouseAdapter() { override fun mouseMoved(e: MouseEvent) = wake() })
        keys(frame.rootPane)
        player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            override fun finished(mediaPlayer: MediaPlayer) = SwingUtilities.invokeLater {
                // Live never ends; a film "ending" more than a minute early is a dropped connection, not the end.
                val len = player.status().length()
                val early = item?.live == true || (len > 0 && liveTime in 1 until len - 60_000)
                PlaybackLog.line(if (early) "fin de flux inattendue à ${fmt(liveTime)} sur ${fmt(len)}" else "fin normale")
                if (early) scheduleReconnect("Flux interrompu") else onFinished()
            }
            override fun error(mediaPlayer: MediaPlayer) = SwingUtilities.invokeLater {
                PlaybackLog.line("erreur VLC à ${fmt(liveTime.coerceAtLeast(0))}")
                // Live, or a film already playing: retried; a film that never started shows why.
                if (item?.live == true || liveTime > 0) { scheduleReconnect("Flux indisponible"); return@invokeLater }
                message.foreground = Ui.danger
                message.text = "Lecture impossible : le flux ne répond pas, ou l'abonnement est déjà utilisé sur un autre écran."
            }
            override fun videoOutput(mediaPlayer: MediaPlayer, newCount: Int) { if (newCount > 0) { trace("image"); SwingUtilities.invokeLater { applyFormat() } } }
            override fun playing(mediaPlayer: MediaPlayer) = SwingUtilities.invokeLater { player.audio().setVolume(volume.value); if (System.currentTimeMillis() >= noticeUntil) { message.foreground = Ui.dim; message.text = "" }; playPause.set(icon = Ui.PAUSE); if (!languagesApplied) { languagesApplied = true; applyLanguages() }; describeVideo() }
            override fun paused(mediaPlayer: MediaPlayer) = SwingUtilities.invokeLater { playPause.set(icon = Ui.PLAY) }
            override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) = SwingUtilities.invokeLater {
                // Buffering after the start is a stall: its length goes to the log.
                if (newCache < 100f && liveTime > 0 && stallSince == 0L) stallSince = System.currentTimeMillis()
                if (newCache >= 100f && stallSince > 0) {
                    if (item?.live == true) { addLag(System.currentTimeMillis() - stallSince); onStall(System.currentTimeMillis() - stallSince) }
                    PlaybackLog.line("mise en mémoire à ${fmt(liveTime)} : ${(System.currentTimeMillis() - stallSince) / 100 / 10.0} s"); stallSince = 0
                }
                if (message.foreground == Ui.danger || System.currentTimeMillis() < noticeUntil) return@invokeLater
                message.text = if (newCache < 100f) "Mise en mémoire… ${newCache.toInt()} %" else ""
            }
        })
        Timer(500) { tick() }.start()
    }

    private fun dark(p: JPanel) = p.apply { isOpaque = false }

    private fun buildTop(): JComponent {
        top.border = EmptyBorder(12, 14, 40, 14)
        val left = dark(JPanel(FlowLayout(FlowLayout.LEFT, 12, 0)))
        left.add(Bubble(Ui.CHEVRON_LEFT, "Retour", size = 36) { close() })
        val texts = dark(JPanel()).apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); add(title); add(subtitle) }
        left.add(texts)
        val right = dark(JPanel(FlowLayout(FlowLayout.RIGHT, 10, 0)))
        right.add(badge); right.add(fullBtn)
        top.add(left, BorderLayout.WEST); top.add(right, BorderLayout.EAST)
        return top
    }

    private fun buildBottom(): JComponent {
        bottom.layout = BoxLayout(bottom, BoxLayout.Y_AXIS)
        bottom.border = EmptyBorder(50, 16, 14, 16)
        // Skip intro / next episode stay on screen (discreet) even when the bars are hidden.
        dark(actions).border = EmptyBorder(0, 0, 8, 18)
        actions.add(message); actions.add(backToLive); actions.add(skipIntro); actions.add(nextClose); actions.add(nextCard)
        dark(seekRow).border = EmptyBorder(6, 0, 4, 0)
        seekRow.add(timeNow, BorderLayout.WEST); seekRow.add(seek, BorderLayout.CENTER); seekRow.add(timeEnd, BorderLayout.EAST)
        seek.hoverText = { f -> val len = item?.catchup?.durationMs ?: player.status().length(); if (len > 0) fmt((len * f).toLong()) else "" }
        val controls = dark(JPanel(BorderLayout()))
        val center = dark(JPanel(FlowLayout(FlowLayout.CENTER, 12, 0)))
        listOf(restart, back10, playPause, fwd30, nextBtn).forEach { center.add(it) }
        val left = dark(JPanel(FlowLayout(FlowLayout.LEFT, 10, 0))); left.add(speedBtn)
        val right = dark(JPanel(FlowLayout(FlowLayout.RIGHT, 10, 0)))
        right.add(Bubble(Ui.AUDIO, tooltip = "Piste audio") { tracksMenu(it, audio = true) })
        right.add(Bubble(Ui.SUBS, tooltip = "Sous-titres") { tracksMenu(it, audio = false) })
        right.add(muteBtn); right.add(volume)
        // Same width on both sides, so play / pause sits exactly in the middle.
        left.preferredSize = Dimension(right.preferredSize.width, right.preferredSize.height)
        controls.add(left, BorderLayout.WEST); controls.add(center, BorderLayout.CENTER); controls.add(right, BorderLayout.EAST)
        bottom.add(seekRow); bottom.add(controls)
        return bottom
    }

    fun play(it: PlayItem) {
        saveNow()
        if (item == null) { ScreenGuard.started(); presenceKey = state.presenceKey(); lastBeat = 0 }
        if (it.uid != item?.uid) { liveAttempt = 0; pickedAudio = null; pickedSubs = null } // a reconnection (same item, other position) keeps counting
        languagesApplied = false
        item = it
        reconnectAt = 0; stallSince = 0; liveTime = -1; liveTimeChangedAt = System.currentTimeMillis(); openedAt = liveTimeChangedAt
        lastSaved = System.currentTimeMillis()
        nextDismissed = false; skipped = false; learnIntroAt = 0; lagMs = 0; lagAt = 0; pausedSince = 0; skippedRecap = false
        segments = null
        if (it.kind == Kind.EPISODE) trace("episode S${it.season}E${it.episode} tmdb=${it.tmdb}")
        if (it.kind == Kind.EPISODE && it.tmdb != null) {
            val wanted = it
            Thread { val seg = runBlocking { state.library.segments(wanted.tmdb!!, wanted.season, wanted.episode) }
                trace("segments S${wanted.season}E${wanted.episode} tmdb=${wanted.tmdb} -> $seg")
                SwingUtilities.invokeLater { if (item === wanted) { segments = seg; refreshActions() } } }.start()
        }
        frame.title = "Lumen TV — " + it.title + (it.subtitle?.let { s -> " · $s" } ?: "")
        title.text = it.title
        subtitle.text = it.subtitle ?: if (it.live) "En direct" else ""
        badge.text = ""
        noticeUntil = 0
        message.foreground = Ui.dim; message.text = "Chargement…"
        seekRow.isVisible = !it.live
        listOf(restart, speedBtn).forEach { b -> b.isVisible = !it.live }
        // A programme watched again moves minute by minute (moveCatchup): no 10 s and 30 s here.
        listOf(back10, fwd30).forEach { b -> b.isVisible = !it.live && it.catchup == null }
        nextBtn.isVisible = it.next != null
        refreshActions()
        val viaRelay = it.url.startsWith("http") && !it.url.substringBefore('?').endsWith(".m3u8", true) && System.getenv("LUMEN_NO_RELAY") != "1"
        val opts = buildList {
            if (it.userAgent.isNotBlank()) add(":http-user-agent=${it.userAgent}")
            if (it.startMs > 5_000) add(":start-time=${it.startMs / 1000}")
            // A connection the server drops is reopened by VLC itself (from the same byte for files).
            if (it.url.startsWith("http")) add(":http-reconnect")
            // Setting "Mémoire tampon stable", live: a longer wait, fewer stops on a weak connection.
            if (it.live && it.url.startsWith("http") && PcSettings.read("buffer", "normal") == "stable") { add(":network-caching=8000"); add(":live-caching=8000") }
            // Films and episodes: VLC waits for this much film after every jump, so it is short; the relay is what reads
            // ahead and rides over the pauses of provider servers (FilmCache). Without it (HLS, programmes watched again), 5 s.
            if (!it.live && it.url.startsWith("http")) {
                val stable = PcSettings.read("buffer", "normal") == "stable"
                add(":network-caching=${System.getenv("LUMEN_VOD_CACHING") ?: if (viaRelay && it.catchup == null) (if (stable) "4000" else "1200") else if (stable) "10000" else "5000"}")
                // From the nearest key picture: landing on the exact second means downloading up to 10 s of film first.
                add(":input-fast-seek")
                if (!viaRelay || it.catchup != null) { add(":stream-filter=prefetch"); add(":prefetch-buffer-size=32768") }
            }
            PlaybackLog.line("lecture ${it.kind} « ${it.title}${it.subtitle?.let { s -> " · $s" }.orEmpty()} »" + if (it.startMs > 0) " à ${fmt(it.startMs)}" else "")
        }
        // VLC draws into the window: it must be on screen before playback starts.
        frame.isVisible = true
        frame.toFront()
        if (!overlayOn) { player.overlay().set(overlay); keepOverlay(frame); player.overlay().enable(true); overlayOn = true }
        // Films and episodes go through the relay, which resumes a download the server stops feeding (StreamRelay).
        // Through the relay (encrypted DNS, HTTPS when the server allows it): films, episodes and live channels.
        // HLS (.m3u8) stays direct: its segments are addressed relative to the playlist.
        if (!viaRelay) StreamRelay.release()
        jumpTimer.stop(); jumpedAt = 0
        player.media().play(if (viaRelay) StreamRelay.wrap(it.url, it.userAgent, it.live) else it.url, *opts.toTypedArray())
        player.controls().setRate(1f); speedIndex = 2; speedBtn.set(label = "1.0x")
        wake()
    }

    // ---- Actions ----------------------------------------------------------------------------------------------

    private fun keys(root: JComponent) {
        fun bind(key: Int, name: String, block: () -> Unit) {
            root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key, 0), name)
            root.actionMap.put(name, object : AbstractAction() { override fun actionPerformed(e: ActionEvent) { wake(); block() } })
        }
        bind(KeyEvent.VK_SPACE, "pause") { togglePause() }
        bind(KeyEvent.VK_LEFT, "back") { skip(-10_000) }
        bind(KeyEvent.VK_RIGHT, "fwd") { skip(10_000) }
        bind(KeyEvent.VK_UP, "volup") { setVolume(volume.value + 5) }
        bind(KeyEvent.VK_DOWN, "voldown") { setVolume(volume.value - 5) }
        bind(KeyEvent.VK_F, "full") { toggleFullScreen() }
        bind(KeyEvent.VK_F11, "full2") { toggleFullScreen() }
        bind(KeyEvent.VK_M, "mute") { toggleMute() }
        bind(KeyEvent.VK_N, "next") { playNext() }
        bind(KeyEvent.VK_ESCAPE, "esc") { if (player.fullScreen().isFullScreen) toggleFullScreen() else close() }
    }

    private fun skip(ms: Long) {
        val it = item ?: return
        when {
            it.catchup != null -> moveCatchup(it.catchupOffset + player.status().time().coerceAtLeast(0) + if (ms > 0) 60_000 else -60_000)
            !it.live -> {
                // Several presses in a row add up from the place asked for, not from where the picture still is.
                val from = if (System.currentTimeMillis() - jumpedAt < 1_500) jumpTarget else player.status().time()
                jumpTo(from + ms)
            }
        }
    }

    private var jumpTarget = 0L
    private var jumpedAt = 0L
    private val jumpTimer = Timer(250) { player.controls().setTime(jumpTarget) }.apply { isRepeats = false }

    /** Moves at once; presses that follow closely make one last jump, the server is not asked for each place in between. */
    private fun jumpTo(ms: Long) {
        val len = player.status().length()
        val now = System.currentTimeMillis()
        val quick = now - jumpedAt < 600
        jumpTarget = ms.coerceIn(0, if (len > 0) (len - 5_000).coerceAtLeast(0) else Long.MAX_VALUE)
        jumpedAt = now
        if (len > 0) { seek.played = jumpTarget.toFloat() / len; seek.repaint(); timeNow.text = fmt(jumpTarget) }
        if (quick) jumpTimer.restart() else { jumpTimer.stop(); player.controls().setTime(jumpTarget) }
    }

    /** Asks the server for the programme from this moment (to the minute, as its addresses are written). */
    private fun moveCatchup(at: Long) {
        val it = item ?: return
        val cu = it.catchup ?: return
        val minute = at.coerceAtMost(cu.maxMs()).coerceAtLeast(0) / 60_000 * 60_000
        play(it.copy(url = cu.urlAt(minute), catchupOffset = minute))
    }
    private fun togglePause() {
        if (item?.live == true) {
            val now = System.currentTimeMillis()
            if (player.status().isPlaying) pausedSince = now
            else if (pausedSince > 0) { addLag(now - pausedSince); pausedSince = 0 }
        }
        player.controls().pause()
        refreshActions()
    }

    /** Reopens the channel: back to what is on now. */
    private fun goLive() {
        val it = item ?: return
        PlaybackLog.line("retour au direct (${lagMs / 1000} s de retard)")
        play(it) // same path as any opening (relay, options); resets the delay
    }

    private fun addLag(ms: Long) {
        lagMs += ms
        if (ms >= 1_000) lagAt = System.currentTimeMillis()
    }
    private fun setVolume(v: Int) {
        volume.value = v.coerceIn(0, 100); volume.repaint(); player.audio().setVolume(volume.value); volumePrefs.putInt("volume", volume.value)
        muteBtn.set(icon = if (volume.value == 0) Ui.MUTE else Ui.VOLUME)
    }
    private fun toggleMute() { player.audio().mute(); muteBtn.set(icon = if (player.audio().isMute) Ui.MUTE else Ui.VOLUME) }
    private fun cycleSpeed() { speedIndex = (speedIndex + 1) % speeds.size; player.controls().setRate(speeds[speedIndex]); speedBtn.set(label = "${speeds[speedIndex]}x") }

    private fun toggleFullScreen() {
        player.fullScreen().toggle()
        fullBtn.set(icon = if (player.fullScreen().isFullScreen) Ui.UNFULL else Ui.FULL)
        wake()
    }

    /** Shows the bars again after a mouse move or a key; in full screen they hide after 3 s of calm. */
    private fun wake() {
        lastMove = System.currentTimeMillis()
        if (!top.isVisible) { top.isVisible = true; bottom.isVisible = true; component.videoSurfaceComponent().cursor = Cursor.getDefaultCursor(); overlay.repaint() }
    }

    private fun seriesKey() = item?.takeIf { it.kind == Kind.EPISODE }?.parentUid

    private fun skipIntro() {
        val seg = segments
        val pos = player.status().time()
        // Known segments: jump to the end of the recap or of the intro, whichever is playing.
        seg?.recap?.takeIf { pos in it }?.let { r -> skippedRecap = true; player.controls().setTime(r.last + 1); refreshActions(); return }
        seg?.intro?.takeIf { pos in (it.first - 3_000)..it.last }?.let { i -> skipped = true; player.controls().setTime(i.last + 1); refreshActions(); return }
        val key = seriesKey() ?: return
        skipped = true
        val end = Markers.introEnd(key)
        player.controls().setTime(if (end > 0) end else player.status().time() + Markers.DEFAULT_SKIP)
        // Whatever the viewer corrects with ←/→ in the next 15 s becomes this series' intro end.
        learnIntroAt = System.currentTimeMillis() + 15_000
        refreshActions()
    }

    private fun playNext() {
        val it = item ?: return
        val len = player.status().length(); val pos = player.status().time()
        seriesKey()?.let { k -> if (len > 0 && len - pos > 0) Markers.setCreditsLength(k, len - pos) }
        if (!it.live && len > 0) state.saveProgress(it, len, len)
        it.next?.invoke()?.let { n -> play(n) }
    }

    private fun refreshActions() {
        val it = item
        val key = seriesKey()
        val pos = player.status().time(); val len = player.status().length()
        val introEnd = key?.let { Markers.introEnd(it) } ?: 0
        val seg = segments
        if (seg != null && (seg.recap != null || seg.intro != null)) {
            // Two distinct buttons, each only while its part plays (a recap, a scene, then the intro is common).
            val inRecap = seg.recap?.let { pos in it && it.last - pos > 3_000 } == true && !skippedRecap
            val inIntro = seg.intro?.let { pos in (it.first - 3_000)..it.last && it.last - pos > 3_000 } == true && !skipped
            skipIntro.isVisible = inRecap || inIntro
            if (inRecap) skipIntro.set(label = "Passer le récap") else if (inIntro) skipIntro.set(label = "Passer l'intro")
        } else {
            skipIntro.isVisible = key != null && !skipped && pos in 3_000 until (if (introEnd > 0) introEnd - 2_000 else Markers.DEFAULT_INTRO_WINDOW)
            skipIntro.set(label = "Passer le récap / l'intro")
        }
        val credits = key?.let { Markers.creditsLength(it) }?.takeIf { it > 0 } ?: Markers.defaultCredits(len)
        val creditsStart = seg?.credits?.first?.takeIf { it in 60_000 until len }
        val showNext = it?.next != null && !nextDismissed && len > 120_000 &&
            (if (creditsStart != null) pos >= creditsStart && pos < len else len - pos in 1..credits)
        nextCard.isVisible = showNext; nextClose.isVisible = showNext
        val shown = it?.live == true && (pausedSince > 0 || lagMs >= com.lumentv.core.LiveLag.MIN_MS && System.currentTimeMillis() - lagAt < com.lumentv.core.LiveLag.SHOWN_MS)
        backToLive.isVisible = shown
        if (shown) backToLive.set(label = if (pausedSince > 0) "En pause · Revenir au direct" else "${lagMs / 1000} s de retard · Revenir au direct")
        if (showNext) nextCard.set(label = "Épisode suivant dans ${(len - pos) / 1000} s")
    }

    private val stallTimes = ArrayList<Long>()

    /** Live: two stalls close together, or a long one, step down to the channel's lower quality (setting "Qualité auto"). */
    private fun onStall(ms: Long) {
        val now = System.currentTimeMillis()
        stallTimes.removeAll { now - it > com.lumentv.core.ChannelQuality.STALL_WINDOW_MS }
        stallTimes += now
        if (stallTimes.size >= 2 || ms >= com.lumentv.core.ChannelQuality.LONG_STALL_MS) stepDown()
    }

    /** The next lower quality; false when there is none. */
    private fun stepDown(): Boolean {
        val it = item ?: return false
        if (!it.live || it.variants.isEmpty() || PcSettings.read("auto_quality", "true") == "false") return false
        val (label, url) = it.variants.first()
        stallTimes.clear()
        PlaybackLog.line("connexion lente : passage en $label")
        play(it.copy(url = url, variants = it.variants.drop(1)))
        message.foreground = Color.WHITE
        message.text = "Connexion lente : passage en $label"
        noticeUntil = System.currentTimeMillis() + 6_000
        return true
    }

    /** Setting "Format d'image": 0 the whole picture, 1 fills the window (cropped), 2 stretched to it. */
    private fun applyFormat() {
        val mode = PcSettings.read("resize", "0")
        val w = component.width; val h = component.height
        runCatching {
            val ratio = if (w > 0 && h > 0) "$w:$h" else null
            player.video().setAspectRatio(if (mode == "2") ratio else null)
            player.video().setCropGeometry(if (mode == "1") ratio else null)
        }
    }

    /** Shows the countdown and reopens the stream when it is due (see watchStream). Films and episodes: 5 tries. */
    private fun scheduleReconnect(reason: String) {
        val it = item ?: return
        if (reconnectAt > 0 || !frame.isVisible) return
        if (stepDown()) return
        if (!it.live && liveAttempt >= 5) {
            message.foreground = Ui.danger
            message.text = "Lecture interrompue : le serveur ne répond plus. Relancez la lecture pour reprendre ici."
            return
        }
        liveAttempt++
        val delay = listOf(1, 2, 4, 8, 15)[(liveAttempt - 1).coerceAtMost(4)]
        reconnectAt = System.currentTimeMillis() + delay * 1000L
        trace("reconnect #$liveAttempt in $delay s: $reason (${it.title})")
        PlaybackLog.line("reconnexion n°$liveAttempt dans $delay s : $reason (à ${fmt(liveTime.coerceAtLeast(0))})")
        message.foreground = Ui.danger
        message.text = "$reason · nouvelle tentative dans $delay s (essai $liveAttempt)"
    }

    /**
     * A stream whose time no longer moves for 20 s while it should play (stalled server, stuck picture) is reopened:
     * live at the live point, a film or an episode where it stopped. Pause and the end of the file excepted.
     */
    private fun watchStream(it: PlayItem) {
        val now = System.currentTimeMillis()
        if (reconnectAt > 0) {
            if (now >= reconnectAt) {
                reconnectAt = 0
                if (it.catchup != null) moveCatchup(it.catchupOffset + liveTime.coerceAtLeast(0))
                else play(if (it.live) it else it.copy(startMs = liveTime.coerceAtLeast(it.startMs)))
            }
            return
        }
        val t = player.status().time()
        when {
            player.status().state().let { s -> s == State.PAUSED || s == State.ENDED || s == State.STOPPED } -> liveTimeChangedAt = now
            t != liveTime -> {
                liveTime = t; liveTimeChangedAt = now
                if (t > 0 && now - openedAt > 30_000) liveAttempt = 0 // plays again for good
            }
            // Films: a server that stops sending on an open connection recovers at once on a new one, so 10 s is
            // enough; live streams get 20 s (they can pause briefly on their own).
            now - liveTimeChangedAt > (if (it.live) 20_000 else 10_000) -> scheduleReconnect(if (it.live) "Signal perdu" else "Lecture bloquée")
        }
    }

    private fun tick() {
        val it = item ?: return
        if (!frame.isVisible) return
        watchStream(it)
        if (noticeUntil in 1..System.currentTimeMillis()) { noticeUntil = 0; if (message.foreground == Color.WHITE) { message.foreground = Ui.dim; message.text = "" } }
        val pos = it.catchupOffset + player.status().time(); val len = it.catchup?.durationMs ?: player.status().length()
        if (!it.live && len > 0) {
            if (!seek.isDragging && !jumpTimer.isRunning) { seek.played = pos.toFloat() / len; seek.repaint(); timeNow.text = fmt(pos) }
            timeEnd.text = fmt(len)
        }
        refreshActions()
        if (learnIntroAt in 1..System.currentTimeMillis()) { seriesKey()?.let { Markers.setIntroEnd(it, player.status().time() - 15_000) }; learnIntroAt = 0 }
        if (top.isVisible && System.currentTimeMillis() - lastMove > 3_000 && noticeUntil == 0L && player.status().isPlaying && !TrackMenu.isOpen) { // an open menu keeps them
            top.isVisible = false; bottom.isVisible = false; overlay.repaint()
            component.videoSurfaceComponent().cursor = Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "none")
        }
        if (System.currentTimeMillis() - lastSaved > 15_000) saveNow()
        if (System.currentTimeMillis() - lastBeat > Presence.BEAT_MS) {
            lastBeat = System.currentTimeMillis()
            presenceKey?.let { k -> Thread { runBlocking { state.presence.beat(k) } }.start() }
        }
    }

    /** "FHD · 24 FPS" in the corner, from what VLC decodes. */
    private fun describeVideo() {
        val d = player.video().videoDimension() ?: return
        val q = when { d.height >= 2000 -> "4K"; d.height >= 1000 -> "FHD"; d.height >= 700 -> "HD"; else -> "SD" }
        val fps = runCatching { player.media().info().videoTracks().firstOrNull()?.let { t -> if (t.frameRateBase() > 0) t.frameRate() / t.frameRateBase() else 0 } }.getOrNull() ?: 0
        badge.text = if (fps > 0) "$q · $fps FPS" else q
    }

    private fun saveNow() {
        val it = item ?: return
        val pos = player.status().time(); val len = player.status().length()
        if (it.live || pos > 0) state.saveProgress(it, pos.coerceAtLeast(0), len.coerceAtLeast(0))
        lastSaved = System.currentTimeMillis()
    }

    private fun onFinished() {
        val it = item ?: return
        if (!it.live) state.saveProgress(it, player.status().length(), player.status().length())
        if (it.next != null && state.setting("auto_next", "true") != "false") playNext() else if (!it.live) close()
    }

    private fun applyLanguages() {
        // What was picked in the menus first (a reconnection restarts the stream), else the settings.
        pickedAudio?.let { d -> player.audio().trackDescriptions().firstOrNull { it.description() == d }?.let { player.audio().setTrack(it.id()) } }
        pickedSubs?.let { d -> player.subpictures().setTrack(if (d.isEmpty()) -1 else player.subpictures().trackDescriptions().firstOrNull { it.description() == d }?.id() ?: -1) }
        if (pickedAudio != null && pickedSubs != null) return
        val audio = state.setting("audio_lang"); val subs = state.setting("sub_lang"); val subsOn = state.setting("subs_on") == "true"
        if (pickedAudio == null && audio.isNotEmpty()) player.audio().trackDescriptions().firstOrNull { matches(it.description(), audio) }?.let { player.audio().setTrack(it.id()) }
        if (pickedSubs != null) return
        if (subsOn && subs.isNotEmpty()) player.subpictures().trackDescriptions().firstOrNull { matches(it.description(), subs) }?.let { player.subpictures().setTrack(it.id()) }
        // Subtitles off (the default): French forced subtitles when the film has them (only the lines in another language).
        else if (!subsOn) player.subpictures().setTrack(player.subpictures().trackDescriptions()
            .firstOrNull { it.id() >= 0 && com.lumentv.core.TrackNames.isForced(false, it.description()) && com.lumentv.core.TrackNames.isFrench(null, it.description()) }?.id() ?: -1)
    }

    private fun matches(description: String?, lang: String): Boolean {
        val d = description?.lowercase() ?: return false
        return com.lumentv.core.SettingChoices.languageWords[lang].orEmpty().any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(d) }
    }

    private fun tracksMenu(anchor: JComponent, audio: Boolean) {
        if (TrackMenu.isOpen) return TrackMenu.dismiss()
        val tracks = (if (audio) player.audio().trackDescriptions() else player.subpictures().trackDescriptions()).map { it.id() to it.description() }
        val current = if (audio) player.audio().track() else player.subpictures().track()
        TrackMenu.show(anchor, if (audio) "Audio" else "Sous-titres", tracks, current, audio) { id ->
            val desc = tracks.firstOrNull { it.first == id }?.second
            // Kept for this film / episode: a pause or a reconnection does not undo it.
            if (audio) { player.audio().setTrack(id); pickedAudio = desc.orEmpty() }
            else { player.subpictures().setTrack(id); pickedSubs = if (id < 0) "" else desc.orEmpty() }
        }
    }

    private fun close() {
        saveNow()
        if (player.fullScreen().isFullScreen) player.fullScreen().set(false)
        jumpTimer.stop()
        player.controls().stop()
        StreamRelay.release()
        if (item != null) { ScreenGuard.stopped(); presenceKey?.let { k -> Thread { runBlocking { state.presence.leave(k) } }.start() } }
        item = null
        if (overlayOn) { player.overlay().enable(false); overlayOn = false }
        frame.isVisible = false
    }

    companion object {
        private var instance: PlayerWindow? = null

        /** LUMEN_TRACE=<file>: logs how long each start takes (click → first image), for measurements. */
        private val traceFile = System.getenv("LUMEN_TRACE")?.let { java.io.File(it) }
        @Volatile private var openedAt = 0L
        @Volatile private var openedWhat = ""
        private fun trace(step: String) = traceFile?.appendText("$openedWhat $step ${System.currentTimeMillis() - openedAt} ms\n")

        fun open(state: AppState, item: PlayItem) {
            openedAt = System.currentTimeMillis(); openedWhat = item.kind
            // LUMEN_NO_SCREEN_CHECK=1 (tests on local files served over HTTP): no subscription involved, no check.
            if (instance?.item != null || item.url.startsWith("file:") || System.getenv("LUMEN_NO_SCREEN_CHECK") == "1") return show(state, item)
            val p = state.active ?: return show(state, item)
            val key = state.presenceKey()
            // Before taking a screen (off the UI thread, a few seconds at most): another Lumen TV device playing on
            // this subscription, or the provider saying every screen is in use.
            Thread {
                val others = key?.let { runBlocking { kotlinx.coroutines.withTimeoutOrNull(1_500) { state.presence.others(it) } } }.orEmpty()
                val warning = if (others.isNotEmpty()) Presence.warning(others) else if (p.type != "xtream" || ScreenGuard.ownStreamCounted()) null else runCatching {
                    val http = state.http.newBuilder().callTimeout(1500, java.util.concurrent.TimeUnit.MILLISECONDS).build()
                    ScreenGuard.warning(XtreamApi(http.asHttp(), XtreamCredentials(p.source, p.username, p.password), p.ua.ifBlank { null }).authenticate())
                }.getOrNull()
                SwingUtilities.invokeLater {
                    if (warning == null) return@invokeLater show(state, item)
                    val choice = JOptionPane.showOptionDialog(null, "<html><body style='width:360px'>${warning.replace("\n", "<br>")}</body></html>", "Un autre écran regarde déjà",
                        JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, arrayOf("Lancer quand même", "Annuler"), "Annuler")
                    if (choice == 0) show(state, item)
                }
            }.start()
        }

        private fun show(state: AppState, item: PlayItem) {
            trace("vérification écran terminée")
            val w = instance ?: PlayerWindow(state).also { instance = it }
            w.play(item)
        }

        /**
         * vlcj hides the controls' window as soon as [frame] is no longer the active one: with another program in use,
         * the mouse back over the picture showed nothing. The controls stay over the player (and under the other
         * programs, as a window [frame] owns; Windows hides it with a minimised player).
         */
        internal fun keepOverlay(frame: java.awt.Window) =
            frame.windowListeners.filter { it.javaClass.name.endsWith("OverlayApi\$OverlayWindowAdapter") }.forEach(frame::removeWindowListener)

        fun release() { instance?.let { it.close(); it.component.release() }; instance = null }
        fun fmt(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
    }
}
