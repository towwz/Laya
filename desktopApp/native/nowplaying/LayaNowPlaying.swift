// macOS "Now Playing" for Laya: the media keys (F7/F8/F9), Control Center and the menu bar's
// Now Playing card, AirPods' tap and squeeze, the keyboard's volume HUD — all of which macOS
// routes to whichever app is the Now Playing app, through MediaPlayer's remote command center.
// Plus a CoreAudio listener for the default output device, so playback follows AirPods or a
// display's speakers when the system switches to them.
//
// The macOS counterpart of native/smtc (Windows) and DesktopMpris (Linux). Called from Kotlin
// through JNA (DesktopMacMedia); every entry point is a plain C function.

import AppKit
import CoreAudio
import Foundation
import MediaPlayer

public typealias LayaCommandCallback = @convention(c) (Int32, Double) -> Void
public typealias LayaDeviceCallback = @convention(c) () -> Void

// Command codes, mirrored in DesktopMacMedia.kt.
private let cmdPlay: Int32 = 0
private let cmdPause: Int32 = 1
private let cmdNext: Int32 = 2
private let cmdPrevious: Int32 = 3
private let cmdStop: Int32 = 4
private let cmdToggle: Int32 = 5
private let cmdSeek: Int32 = 6

private var commandCallback: LayaCommandCallback?
private var deviceCallback: LayaDeviceCallback?
private var registered = false
private var artworkPath: String?
private var artwork: MPMediaItemArtwork?

private func onMain(_ work: @escaping () -> Void) {
    if Thread.isMainThread { work() } else { DispatchQueue.main.async(execute: work) }
}

private func send(_ command: Int32, _ value: Double = 0) -> MPRemoteCommandHandlerStatus {
    guard let callback = commandCallback else { return .noActionableNowPlayingItem }
    callback(command, value)
    return .success
}

@_cdecl("laya_np_start")
public func laya_np_start(_ callback: LayaCommandCallback?) -> Bool {
    commandCallback = callback
    onMain {
        guard !registered else { return }
        registered = true
        let center = MPRemoteCommandCenter.shared()
        center.playCommand.addTarget { _ in send(cmdPlay) }
        center.pauseCommand.addTarget { _ in send(cmdPause) }
        center.togglePlayPauseCommand.addTarget { _ in send(cmdToggle) }
        center.nextTrackCommand.addTarget { _ in send(cmdNext) }
        center.previousTrackCommand.addTarget { _ in send(cmdPrevious) }
        center.stopCommand.addTarget { _ in send(cmdStop) }
        center.changePlaybackPositionCommand.addTarget { event in
            guard let event = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            return send(cmdSeek, event.positionTime)
        }
        for command in [center.playCommand, center.pauseCommand, center.togglePlayPauseCommand,
                        center.nextTrackCommand, center.previousTrackCommand, center.stopCommand,
                        center.changePlaybackPositionCommand] {
            command.isEnabled = true
        }
        // Not offered: skip-by-interval would replace next/previous on the Touch Bar and in Control Center.
        center.skipForwardCommand.isEnabled = false
        center.skipBackwardCommand.isEnabled = false
    }
    return true
}

/// Publishes the playing track. [artPath] is a local image file or empty; [rate] 1 while playing.
@_cdecl("laya_np_update")
public func laya_np_update(
    _ title: UnsafePointer<CChar>?,
    _ artist: UnsafePointer<CChar>?,
    _ album: UnsafePointer<CChar>?,
    _ artPath: UnsafePointer<CChar>?,
    _ durationSeconds: Double,
    _ positionSeconds: Double,
    _ playing: Bool
) {
    let title = title.map { String(cString: $0) } ?? ""
    let artist = artist.map { String(cString: $0) } ?? ""
    let album = album.map { String(cString: $0) } ?? ""
    let path = artPath.map { String(cString: $0) }.flatMap { $0.isEmpty ? nil : $0 }
    onMain {
        if path != artworkPath {
            artworkPath = path
            artwork = path.flatMap { NSImage(contentsOfFile: $0) }.map { image in
                MPMediaItemArtwork(boundsSize: image.size) { _ in image }
            }
        }
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: title,
            MPMediaItemPropertyArtist: artist,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: max(0, positionSeconds),
            MPNowPlayingInfoPropertyPlaybackRate: playing ? 1.0 : 0.0,
            MPNowPlayingInfoPropertyDefaultPlaybackRate: 1.0,
            MPNowPlayingInfoPropertyMediaType: MPNowPlayingInfoMediaType.audio.rawValue,
        ]
        if !album.isEmpty { info[MPMediaItemPropertyAlbumTitle] = album }
        if durationSeconds > 0 { info[MPMediaItemPropertyPlaybackDuration] = durationSeconds }
        if let artwork { info[MPMediaItemPropertyArtwork] = artwork }
        let center = MPNowPlayingInfoCenter.default()
        center.nowPlayingInfo = info
        center.playbackState = playing ? .playing : .paused
    }
}

@_cdecl("laya_np_clear")
public func laya_np_clear() {
    onMain {
        let center = MPNowPlayingInfoCenter.default()
        center.nowPlayingInfo = nil
        center.playbackState = .stopped
    }
}

/// Calls [callback] whenever the default output device changes or a device comes or goes.
@_cdecl("laya_audio_watch")
public func laya_audio_watch(_ callback: LayaDeviceCallback?) -> Bool {
    guard deviceCallback == nil else {
        deviceCallback = callback
        return true
    }
    deviceCallback = callback
    let queue = DispatchQueue(label: "laya.audio.devices")
    var ok = true
    for selector in [kAudioHardwarePropertyDefaultOutputDevice, kAudioHardwarePropertyDevices] {
        var address = AudioObjectPropertyAddress(
            mSelector: selector,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: 0 // kAudioObjectPropertyElementMain
        )
        let status = AudioObjectAddPropertyListenerBlock(AudioObjectID(kAudioObjectSystemObject), &address, queue) { _, _ in
            deviceCallback?()
        }
        if status != noErr { ok = false }
    }
    return ok
}

/// The default output device's name, or empty.
@_cdecl("laya_audio_default_name")
public func laya_audio_default_name(_ buffer: UnsafeMutablePointer<CChar>?, _ size: Int32) -> Int32 {
    guard let buffer, size > 1 else { return 0 }
    var device = AudioDeviceID(0)
    var length = UInt32(MemoryLayout<AudioDeviceID>.size)
    var address = AudioObjectPropertyAddress(
        mSelector: kAudioHardwarePropertyDefaultOutputDevice,
        mScope: kAudioObjectPropertyScopeGlobal,
        mElement: 0
    )
    guard AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &address, 0, nil, &length, &device) == noErr else { return 0 }
    var name: Unmanaged<CFString>?
    var nameSize = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
    address.mSelector = kAudioObjectPropertyName
    guard AudioObjectGetPropertyData(device, &address, 0, nil, &nameSize, &name) == noErr,
          let text = name?.takeRetainedValue() as String? else { return 0 }
    let bytes = Array(text.utf8.prefix(Int(size) - 1))
    for (index, byte) in bytes.enumerated() { buffer[index] = CChar(bitPattern: byte) }
    buffer[bytes.count] = 0
    return Int32(bytes.count)
}
