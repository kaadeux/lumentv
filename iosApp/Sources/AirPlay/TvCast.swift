import AVFoundation
import Combine
import LumenKit
import MediaPlayer
import SwiftUI
import UIKit

/// A film or a channel sent to a television over AirPlay. Televisions read HLS only, and almost everything here is
/// MKV or TS: the iPhone repackages the stream as it comes (the picture is not re-encoded), serves it on the home
/// network, and Apple's player hands that address to the television. One connection to the provider, as always: the
/// iPhone's own player is stopped first.
@MainActor
final class TvCast: ObservableObject {
    struct Source {
        let url: URL
        let live: Bool
        let userAgent: String?
        let title: String
        let start: TimeInterval
        let duration: TimeInterval
        /// Stream numbers in the file.
        var audio: Int?
        var subtitle: Int?
    }

    enum Phase { case off, preparing, playing, closing }
    enum Event {
        case ended
        /// Back to the iPhone, from this position; the reason when it was not the viewer's choice.
        case stopped(TimeInterval, String?)
    }

    @Published private(set) var phase = Phase.off
    @Published private(set) var paused = false
    @Published private(set) var loading = false
    /// The television shows the picture.
    @Published private(set) var onTV = false
    @Published private(set) var tracks: RemuxSourceTracks?
    let events = PassthroughSubject<Event, Never>()

    private(set) var position: TimeInterval = 0
    private(set) var duration: TimeInterval = 0
    var active: Bool { phase != .off }
    var audio: Int? { source?.audio }
    var subtitle: Int? { source?.subtitle }

    private var source: Source?
    private var session: AirPlayRemuxSession?
    private(set) var player: AirPlayCastPlayer?
    /// Where the converted stream starts in the film.
    private var offset: TimeInterval = 0
    /// A new conversion is being prepared (start, jump): what the player still shows belongs to the one before.
    private var opening = false
    private var retries = 0
    private var seekWork: DispatchWorkItem?
    private var routeWork: DispatchWorkItem?
    private var background = UIBackgroundTaskIdentifier.invalid
    private var foreground: AnyCancellable?
    private var remote = false
    private var seenOnTV = false
    private var waitingPicture = 0
    /// Seconds without the film advancing, while it should.
    private var stuck = 0
    private var lastTime: TimeInterval = 0
    /// The film advanced since this conversion was handed to the player.
    private var moving = false
    private var steady = 0
    private var pausedAt: Date?

    /// Televisions that showed nothing until the sound was plain stereo AAC, until the app closes.
    private static var plainSound = Set<String>()
    private var plain = false

    /// AirPlay devices that took the sound and never the picture (speakers), until the app closes.
    private static var speakers = Set<String>()

    static var device: AVAudioSessionPortDescription? {
        AVAudioSession.sharedInstance().currentRoute.outputs.first { $0.portType == .airPlay }
    }

    static var isSpeaker: Bool { device.map { speakers.contains($0.uid) } ?? false }

    // ---- Start and end -------------------------------------------------------------------------------------------

    /// Why it cannot start, nil when it does: the iPhone's player must then let go of the stream.
    func start(_ s: Source) -> String? {
        guard phase == .off else { return nil }
        if let failure = AirPlayRemuxSession.preflight() {
            switch failure {
            case .noLANAddress: return "AirPlay : connectez l'iPhone au Wi-Fi"
            case .serverUnavailable: return "AirPlay indisponible pour le moment"
            }
        }
        source = s
        position = s.start
        duration = s.duration
        retries = 0
        paused = false
        pausedAt = nil
        seenOnTV = false
        waitingPicture = 0
        tracks = nil
        plain = Self.device.map { Self.plainSound.contains($0.uid) } ?? false
        phase = .preparing
        foreground = NotificationCenter.default.publisher(for: UIApplication.willEnterForegroundNotification)
            .sink { [weak self] _ in self?.checkServer() }
        open(at: s.start, after: nil, delay: 1.5, buffer: 12)
        return nil
    }

    /// Back to the iPhone, once the provider's connection is closed.
    private func finish(_ reason: String?) {
        guard phase == .preparing || phase == .playing else { return }
        let old = session
        let at = position
        tearDown()
        phase = .closing
        loading = true
        waitClosed(old, tries: 40) { [weak self] in
            guard let self, self.phase == .closing else { return }
            self.loading = false
            self.events.send(.stopped(at, reason))
            self.phase = .off
        }
    }

    private func waitClosed(_ s: AirPlayRemuxSession?, tries: Int, then: @escaping () -> Void) {
        guard let s, !s.isSourceClosed, tries > 0 else {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { then() }
            return
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in self?.waitClosed(s, tries: tries - 1, then: then) }
    }

    /// The player's screen closes.
    func quit() {
        guard phase != .off else { return }
        tearDown()
        phase = .off
    }

    private func tearDown() {
        seekWork?.cancel()
        seekWork = nil
        routeWork?.cancel()
        routeWork = nil
        foreground = nil
        session?.stop()
        session = nil
        player?.dispose()
        player = nil
        opening = false
        loading = false
        onTV = false
        clearRemote()
        releaseBackground()
    }

    // ---- The converted stream ------------------------------------------------------------------------------------

    private func open(at: TimeInterval, after old: AirPlayRemuxSession?, delay: Double, buffer: Double) {
        guard let source else { return }
        opening = true
        loading = true
        stuck = 0
        steady = 0
        holdBackground()
        let subtitle = tracks?.subtitles.first { $0.id == source.subtitle }
        let s: AirPlayRemuxSession
        do {
            s = try AirPlayRemuxSession(
                sourceURL: source.url, startOffsetSeconds: max(0, at), isLive: source.live, userAgent: source.userAgent,
                minimumBufferSeconds: buffer, openDelaySeconds: delay, previousToDrain: old,
                subtitleName: subtitle?.title, subtitleLanguage: subtitle?.langCode,
                audioStreamIndex: source.audio, subtitleStreamIndex: source.subtitle)
        } catch {
            finish("AirPlay indisponible pour le moment")
            return
        }
        session = s
        s.plainAudio = plain
        s.onError = { [weak self, weak s] error in
            guard let self, let s, self.session === s else { return }
            self.broke(error)
        }
        // The iPhone is nearly full: start again from here, which frees what was already watched.
        s.onStorageBudgetExceeded = { [weak self, weak s] in
            guard let self, let s, self.session === s, s.sourceCanSeek else { return }
            self.reopen(at: self.position)
        }
        s.start { [weak self, weak s] result in
            guard let s else { return }
            guard let self, self.session === s else { s.stop(); return }
            switch result {
            case let .success(url): self.ready(s, url)
            case let .failure(error): self.broke(error)
            }
        }
    }

    private func ready(_ s: AirPlayRemuxSession, _ url: URL) {
        guard let source else { return }
        tracks = s.sourceTracks
        if source.audio == nil, let a = tracks?.selectedAudioID, a >= 0 { self.source?.audio = a }
        // The conversion starts at the key picture before the position asked, or at 0 when the server cannot jump.
        offset = s.videoStartOffsetSeconds
        if duration <= 0 { duration = s.sourceDurationSeconds }
        // A jump asked meanwhile keeps its own place on the bar.
        if seekWork == nil { position = source.live ? 0 : offset }
        let p = player ?? makePlayer()
        // The sound session, let go by the iPhone's player.
        let audio = AVAudioSession.sharedInstance()
        try? audio.setCategory(.playback, mode: .moviePlayback, policy: .longFormVideo)
        try? audio.setActive(true)
        // Played at once from its first picture (a few seconds before the place asked). Never a jump before playing: a
        // television opens the stream only when told to play, and the jump could wait for it for ever.
        p.load(url: url, startAt: nil, autoPlay: !paused, preferredLegible: s.hasSubtitleRendition)
        stuck = 0
        lastTime = 0
        moving = false
        opening = false
        phase = .playing
        loading = !paused
        installRemote()
        releaseBackground()
    }

    private func makePlayer() -> AirPlayCastPlayer {
        let p = AirPlayCastPlayer()
        p.onTime = { [weak self] t in self?.moved(to: t) }
        p.onStateChange = { [weak self] in self?.refresh() }
        p.onError = { [weak self] error in
            guard let self, !self.opening, self.phase == .playing else { return }
            // Perhaps our own server, closed by iOS while the app slept.
            _ = LocalHTTPServer.shared.ensureRunning()
            self.broke(error)
        }
        p.onEnded = { [weak self] in self?.ended() }
        player = p
        return p
    }

    private func moved(to local: TimeInterval) {
        guard phase == .playing, !opening, seekWork == nil, let player, !player.isInitialSeekPending else { return }
        position = offset + local
        session?.updatePlaybackPosition(position)
    }

    private func refresh() {
        guard phase == .playing, let player else { return }
        if onTV != player.isExternalPlaybackActive { onTV = player.isExternalPlaybackActive }
        if onTV { seenOnTV = true }
        let wait = opening || seekWork != nil || (!paused && (!moving || player.isBuffering))
        if loading != wait { loading = wait }
        // Paused or played with the television's remote.
        if onTV, !opening, moving, player.isReadyToPlay, !player.isInitialSeekPending, !player.isBuffering, player.isPaused != paused,
           duration <= 0 || position < duration - 3 {
            paused = player.isPaused
            pausedAt = paused ? Date() : nil
        }
    }

    private func ended() {
        guard phase == .playing, !opening, let source else { return }
        if source.live { reopen(at: 0); return }
        // Far from the end, it is a cut, not the end.
        if duration > 0, duration - position > 30 { broke(nil); return }
        events.send(.ended)
    }

    /// Two new attempts from the same place, then back to the iPhone.
    private func broke(_ error: Error?) {
        guard phase == .preparing || phase == .playing else { return }
        // AirPlay was left: Apple's player reports it as a failure. Nothing to repair, the film goes on here.
        if seenOnTV, Self.device == nil { finish(nil); return }
        if let e = error as? RemuxHLSWriter.RemuxError, case .noCompatibleStreams = e {
            finish("Ce format d'image ne passe pas en AirPlay")
            return
        }
        if let error {
            if AirPlayRemuxSession.isOutOfSpace(error) { finish("AirPlay arrêté : plus assez de place sur l'iPhone"); return }
            let e = error as NSError
            if e.domain == AirPlayRemuxSession.errorDomain, e.code == AirPlayRemuxSession.ErrorCode.noLANAddress.rawValue {
                finish("AirPlay : connectez l'iPhone au Wi-Fi")
                return
            }
        }
        if let error { let e = error as NSError; report("erreur \(e.domain) \(e.code)"); if !moving, phase == .playing { plain = true } }
        guard retries < 2 else { finish("AirPlay interrompu : la lecture reprend sur l'iPhone"); return }
        retries += 1
        reopen(at: position)
    }

    private func reopen(at: TimeInterval) {
        guard phase == .preparing || phase == .playing else { return }
        seekWork?.cancel()
        seekWork = nil
        let old = session
        old?.stop()
        position = at
        open(at: at, after: old, delay: 3, buffer: 5)
    }

    private func checkServer() {
        guard phase == .playing, !opening else { return }
        LocalHTTPServer.shared.checkHealth(attempts: 3) { [weak self] ok in
            DispatchQueue.main.async {
                guard !ok, let self, self.phase == .playing, !self.opening else { return }
                _ = LocalHTTPServer.shared.ensureRunning()
                self.reopen(at: self.position)
            }
        }
    }

    // ---- The controls --------------------------------------------------------------------------------------------

    func toggle() { if paused { play() } else { pause() } }

    func pause() {
        guard !paused else { return }
        paused = true
        pausedAt = Date()
        player?.pause()
    }

    func play() {
        guard paused else { return }
        paused = false
        let long = pausedAt.map { Date().timeIntervalSince($0) > 25 } ?? false
        pausedAt = nil
        // Live keeps half a minute only: past that, back to what is on now.
        if source?.live == true, long { reopen(at: 0) } else { player?.play() }
    }

    func skip(_ seconds: TimeInterval) { seek(to: position + seconds) }

    /// At once inside what is already converted; elsewhere the conversion starts again there (a few seconds), once
    /// the viewer has stopped pressing.
    func seek(to target: TimeInterval) {
        guard let source, !source.live, phase == .preparing || phase == .playing else { return }
        let t = max(0, duration > 0 ? min(target, duration - 3) : target)
        position = t
        seekWork?.cancel()
        seekWork = nil
        if phase == .playing, !opening, let player {
            let local = t - offset, window = player.seekableRange
            if window.end > 2, local >= window.start, local < window.end - 1 {
                player.seek(to: local)
                session?.updatePlaybackPosition(t)
                return
            }
        }
        loading = true
        let work = DispatchWorkItem { [weak self] in self?.reopen(at: t) }
        seekWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.7, execute: work)
    }

    func select(audio id: Int) {
        guard source != nil, source?.audio != id else { return }
        source?.audio = id
        reopen(at: position)
    }

    func select(subtitle id: Int?) {
        guard source != nil, source?.subtitle != id else { return }
        source?.subtitle = id
        reopen(at: position)
    }

    // ---- The television ------------------------------------------------------------------------------------------

    /// AirPlay left (or lost for a moment: the route flickers when a player stops).
    func routeChanged() {
        if Self.device != nil { routeWork?.cancel(); routeWork = nil; return }
        guard routeWork == nil, phase == .preparing || phase == .playing else { return }
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.routeWork = nil
            guard Self.device == nil else { return }
            // Before the television showed anything, the route may only come back with the player.
            if self.seenOnTV { self.finish(nil) }
            else if self.phase == .preparing || self.opening { self.routeChanged() } else if !self.onTV { self.finish(nil) }
        }
        routeWork = work
        // Left while the film plays there: back here at once.
        DispatchQueue.main.asyncAfter(deadline: .now() + (seenOnTV && !opening ? 0.8 : seenOnTV ? 5 : 3), execute: work)
    }

    /// Once a second, by the player's screen.
    func tick() {
        guard phase == .playing else { return }
        refresh()
        if !onTV, Self.device == nil { routeChanged() }
        guard !opening, !paused, seekWork == nil, let player else { return }
        // Whatever the player says it is doing: a film that does not advance is stuck.
        let now = player.currentTime
        if abs(now - lastTime) < 0.2 {
            stuck += 1
            steady = 0
            // Handed over to the television, the player sometimes stays stopped.
            if !moving, player.isPaused, stuck % 5 == 0 { player.play() }
            if !moving, onTV, stuck >= 15, session?.lastReceiverFetchAt == nil {
                report("la télé n'a rien demandé à l'iPhone")
                finish("La télé n'arrive pas à joindre l'iPhone : même Wi-Fi, sans VPN ni réseau invité")
            } else if stuck >= 25 {
                report("bloqué (essai \(retries + 1))")
                stuck = 0
                // Never a picture after a second try: the television does not want this stream.
                if !moving, retries >= 1 { finish("La télé n'arrive pas à lire cette vidéo en AirPlay"); return }
                // The second try converts the sound, even stereo.
                if !moving { plain = true }
                broke(nil)
            }
            return
        }
        lastTime = now
        if !moving {
            moving = true
            if plain, onTV, let d = Self.device { Self.plainSound.insert(d.uid) }
            refresh()
        }
        stuck = 0
        steady += 1
        if steady >= 60 { retries = 0 }
        // The sound left, the picture stays here: a speaker, which the usual player serves as well.
        if !seenOnTV, Self.device != nil, UIApplication.shared.applicationState == .active {
            waitingPicture += 1
            if waitingPicture >= 20 {
                if let d = Self.device { Self.speakers.insert(d.uid) }
                finish("Cet appareil AirPlay ne prend que le son")
            }
        }
    }

    /// What happened, sent to the developer as the crashes are (accounts and addresses masked).
    private func report(_ what: String) {
        guard let source else { return }
        let kind = source.live ? "direct" : "film"
        let lines: [String] = [
            "appareil: " + (Self.device?.portName ?? "-"),
            "source: \(kind)\(plain ? " son simple" : "") .\(source.url.pathExtension) à \(Int(position)) s, début \(Int(offset)) s",
            "lecteur: " + (player?.diagnostic ?? "-"),
            "télé: " + (session?.receiverFetchSummary ?? "-"),
            "conversion: " + (session?.writerSummary ?? "-"),
        ]
        MainKt.reportProblem(error: "AirPlay : " + what, detail: lines.joined(separator: "\n"))
    }

    // ---- iOS -----------------------------------------------------------------------------------------------------

    private func holdBackground() {
        guard background == .invalid else { return }
        background = UIApplication.shared.beginBackgroundTask(withName: "AirPlay") { [weak self] in self?.releaseBackground() }
    }

    private func releaseBackground() {
        guard background != .invalid else { return }
        UIApplication.shared.endBackgroundTask(background)
        background = .invalid
    }

    /// Pause and play from the lock screen.
    private func installRemote() {
        guard !remote else { return }
        remote = true
        let c = MPRemoteCommandCenter.shared()
        c.playCommand.addTarget { [weak self] _ in DispatchQueue.main.async { self?.play() }; return .success }
        c.pauseCommand.addTarget { [weak self] _ in DispatchQueue.main.async { self?.pause() }; return .success }
        c.togglePlayPauseCommand.addTarget { [weak self] _ in DispatchQueue.main.async { self?.toggle() }; return .success }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = [
            MPMediaItemPropertyTitle: source?.title ?? "Lumen TV",
            MPNowPlayingInfoPropertyIsLiveStream: source?.live ?? false,
        ]
    }

    private func clearRemote() {
        guard remote else { return }
        remote = false
        let c = MPRemoteCommandCenter.shared()
        for command in [c.playCommand, c.pauseCommand, c.togglePlayPauseCommand] { command.removeTarget(nil) }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }
}

/// The picture on the iPhone until the television takes it.
struct CastPicture: UIViewRepresentable {
    @ObservedObject var cast: TvCast

    func makeUIView(context _: Context) -> UIView { UIView() }

    func updateUIView(_ box: UIView, context _: Context) {
        guard let v = cast.player?.view else {
            box.subviews.forEach { $0.removeFromSuperview() }
            return
        }
        guard v.superview !== box else { return }
        box.subviews.forEach { $0.removeFromSuperview() }
        v.frame = box.bounds
        v.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        box.addSubview(v)
    }
}
