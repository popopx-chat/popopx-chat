//
//  ComposeVoiceView.swift
//  POPOPX (iOS)
//
//  Created by JRoberts on 21.11.2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import SwiftUI
import POPOPXChat

enum VoiceMessagePlaybackState {
    case noPlayback
    case playing
    case paused
}

func wholeSeconds(_ time: TimeInterval) -> Int {
    Int(exactly: time.rounded(.towardZero)) ?? 0
}

func voiceMessageTime(_ time: TimeInterval) -> String {
    durationText(wholeSeconds(time))
}

func voiceMessageTime_(_ time: TimeInterval?) -> String {
    durationText(wholeSeconds(time ?? 0))
}

struct ComposeVoiceView: View {
    @EnvironmentObject var chatModel: ChatModel
    @EnvironmentObject var theme: AppTheme
    var recordingFileName: String
    @Binding var recordingTime: TimeInterval?
    @Binding var recordingState: VoiceMessageRecordingState
    let cancelVoiceMessage: ((String) -> Void)
    let cancelEnabled: Bool
    /// 0…1 microphone loudness samples, oldest first. Empty while playing back.
    var levels: [CGFloat] = []
    var cancelArmed: Bool = false
    var cancelHint: String = ""
    /// Stop the live recording and send it now. Non-nil only while a recording
    /// is running (tap-to-record mode), where it is the explicit exit next to
    /// cancel — the composer's send key stays disabled until `.finished`.
    var finishRecordingAndSend: (() -> Void)? = nil

    @Binding var stopPlayback: Bool // value is not taken into account, only the fact it switches
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var audioPlayer: AudioPlayer?
    @State private var playbackState: VoiceMessagePlaybackState = .noPlayback
    @State private var playbackTime: TimeInterval?
    @State private var startingPlayback: Bool = false

    private static let previewHeight: CGFloat = 55

    var body: some View {
        ZStack {
            if recordingState != .finished {
                recordingMode()
            } else {
                playbackMode()
            }
        }
        .padding(.vertical, 1)
        .frame(height: ComposeVoiceView.previewHeight)
        .background(theme.appColors.sentMessage)
        .frame(minHeight: 54)
        .frame(maxWidth: .infinity)
    }

    private func recordingMode() -> some View {
        HStack(alignment: .center, spacing: 8) {
            playPauseIcon("play.fill", Color(uiColor: .tertiaryLabel))
            Text(cancelArmed && !cancelHint.isEmpty ? cancelHint : voiceMessageTime_(recordingTime))
                .foregroundStyle(cancelArmed ? Color.red : Color.secondary)
                .lineLimit(1)
                .fixedSize()
            PopopxWaveform(
                levels: reduceMotion ? [] : levels,
                seed: recordingFileName,
                tint: cancelArmed ? .red : theme.colors.primary
            )
            .frame(maxWidth: .infinity)
            .frame(height: 26)
            if cancelEnabled {
                cancelButton(prominent: true)
            }
            // The tap-to-record control bar's send key: stops the capture,
            // packages the take and sends it without a second tap elsewhere.
            if cancelEnabled, let finishRecordingAndSend {
                Button(action: finishRecordingAndSend) {
                    Image(systemName: "paperplane.fill")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(PopopxPalette.onBrand)
                        .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                        .background(theme.colors.primary, in: Circle())
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text("Send"))
                .accessibilityIdentifier("popopx.voice.sendButton")
            }
        }
        .padding(.trailing, 12)
        .padding(.top, 4)
    }

    private func playbackMode() -> some View {
        ZStack {
            HStack(alignment: .center, spacing: 8) {
                switch playbackState {
                case .noPlayback:
                    Button {
                        startPlayback()
                    } label: {
                        playPauseIcon("play.fill", theme.colors.primary)
                    }
                    Text(voiceMessageTime_(recordingTime))
                case .playing:
                    Button {
                        audioPlayer?.pause()
                        playbackState = .paused
                    } label: {
                        playPauseIcon("pause.fill", theme.colors.primary)
                    }
                    Text(voiceMessageTime_(playbackTime))
                case .paused:
                    Button {
                        audioPlayer?.play()
                        playbackState = .playing
                    } label: {
                        playPauseIcon("play.fill", theme.colors.primary)
                    }
                    Text(voiceMessageTime_(playbackTime))
                }
                Spacer()
                if cancelEnabled {
                    cancelButton()
                }
            }
            .padding(.trailing, 12)
            .padding(.top, 4)

            if let recordingLength = recordingTime {
                GeometryReader { _ in
                    SliderBar(length: recordingLength, progress: $playbackTime, seek: { audioPlayer?.seek($0) })
                }
            }
        }
        .onChange(of: stopPlayback) { _, _ in
            audioPlayer?.stop()
        }
        .onDisappear {
            audioPlayer?.stop()
        }
        .onChange(of: chatModel.stopPreviousRecPlay) { _, _ in
            if !startingPlayback {
                audioPlayer?.stop()
                playbackState = .noPlayback
                playbackTime = TimeInterval(0)
            } else {
                startingPlayback = false
            }
        }
    }

    private func playPauseIcon(_ image: String, _ color: Color) -> some View {
        Image(systemName: image)
            .resizable()
            .aspectRatio(contentMode: .fit)
            .frame(width: 20, height: 20)
            .foregroundColor(color)
            .padding(.leading, 12)
    }

    private func cancelButton(prominent: Bool = false) -> some View {
        Button {
            audioPlayer?.stop()
            cancelVoiceMessage(recordingFileName)
        } label: {
            Image(systemName: "multiply")
                .font(.system(size: prominent ? 15 : 13, weight: .semibold))
                .foregroundStyle(prominent ? Color.red : theme.colors.primary)
                .frame(width: prominent ? PopopxMetrics.minHitTarget : nil,
                       height: prominent ? PopopxMetrics.minHitTarget : nil)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text("Cancel"))
        .accessibilityIdentifier("popopx.voice.cancelButton")
    }

    struct SliderBar: View {
        @EnvironmentObject var theme: AppTheme
        var length: TimeInterval
        @Binding var progress: TimeInterval?
        var seek: (TimeInterval) -> Void

        var body: some View {
            Slider(value: Binding(get: { progress ?? TimeInterval(0) }, set: { seek($0) }), in: 0 ... max(length, 0))
                .frame(maxWidth: .infinity)
                .frame(height: 4)
                .tint(theme.colors.primary)
        }
    }

    private func startPlayback() {
        startingPlayback = true
        chatModel.stopPreviousRecPlay = getAppFilePath(recordingFileName)
        audioPlayer = AudioPlayer(
            onTimer: { playbackTime = $0 },
            onFinishPlayback: {
                playbackState = .noPlayback
                playbackTime = recordingTime // animate progress bar to the end
            }
        )
        audioPlayer?.start(fileSource: CryptoFile.plain(recordingFileName), at: playbackTime)
        playbackState = .playing
    }
}

// MARK: - Waveforms

/// The bars of a voice note. Recording passes live 0…1 microphone levels; a sent bubble
/// passes none, and the bar heights are derived from a stable seed so the same message
/// always draws the same shape without shipping an amplitude envelope.
struct PopopxWaveform: View {
    var levels: [CGFloat] = []
    var seed: String = ""
    var progress: Double? = nil
    var tint: Color = .accentColor

    var body: some View {
        Canvas { context, size in
            let count = levels.isEmpty
                ? min(48, max(12, Int(size.width / 4)))
                : levels.count
            guard count > 0, size.width > 0, size.height > 0 else { return }
            let values = levels.isEmpty ? Self.seededBars(seed: seed, count: count) : levels
            let slot = size.width / CGFloat(count)
            let barWidth = max(slot * 0.55, 1.5)
            let filled = progress.map { Int($0 * Double(count)) } ?? count
            for index in 0..<count {
                let value = min(max(values[min(index, values.count - 1)], 0), 1)
                let height = max(size.height * value, 2)
                let rect = CGRect(
                    x: CGFloat(index) * slot + (slot - barWidth) / 2,
                    y: (size.height - height) / 2,
                    width: barWidth,
                    height: height
                )
                let dimmed = progress != nil && index >= filled
                context.fill(
                    Path(roundedRect: rect, cornerRadius: barWidth / 2),
                    with: .color(dimmed ? tint.opacity(0.25) : tint)
                )
            }
        }
        // Audio runs left to right even in a mirrored interface, so the time axis does not flip.
        .environment(\.layoutDirection, .leftToRight)
        .accessibilityHidden(true)
    }

    /// FNV-1a over the seed, then a small LCG per bar: `hashValue` is salted per process
    /// and would redraw a sent message with a different shape on every launch.
    static func seededBars(seed: String, count: Int) -> [CGFloat] {
        var hash: UInt64 = 0xcbf2_9ce4_8422_2325
        for byte in seed.utf8 {
            hash ^= UInt64(byte)
            hash = hash &* 0x100_0000_01b3
        }
        var state = hash | 1
        var bars: [CGFloat] = []
        bars.reserveCapacity(count)
        for _ in 0..<count {
            state = state &* 6_364_136_223_846_793_005 &+ 1_442_695_040_888_963_407
            let unit = CGFloat((state >> 33) & 0xFFFF) / 65_535
            bars.append(0.22 + 0.78 * unit)
        }
        return bars
    }
}

/// A voice bubble's waveform doubles as its scrubber: tap anywhere to jump, drag to seek.
struct PopopxWaveformSeekBar: View {
    var length: TimeInterval
    @Binding var progress: TimeInterval?
    var seed: String
    var seek: (TimeInterval) -> Void

    @EnvironmentObject var theme: AppTheme

    var body: some View {
        GeometryReader { geometry in
            PopopxWaveform(
                seed: seed,
                progress: min(max((progress ?? 0) / max(length, 0.01), 0), 1),
                tint: theme.colors.primary
            )
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        let ratio = min(max(value.location.x / max(geometry.size.width, 1), 0), 1)
                        seek(TimeInterval(ratio) * length)
                    }
            )
        }
        .frame(maxWidth: .infinity)
        .frame(height: 26)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text("Voice message"))
        .accessibilityValue(Text(voiceMessageTime(progress ?? 0)))
        .accessibilityAdjustableAction { direction in
            let step = max(length / 10, 1)
            switch direction {
            case .increment:
                seek(min((progress ?? 0) + step, length))
            case .decrement:
                seek(max((progress ?? 0) - step, 0))
            @unknown default:
                break
            }
        }
    }
}

struct ComposeVoiceView_Previews: PreviewProvider {
    static var previews: some View {
        ComposeVoiceView(
            recordingFileName: "voice.m4a",
            recordingTime: Binding.constant(TimeInterval(20)),
            recordingState: Binding.constant(VoiceMessageRecordingState.recording),
            cancelVoiceMessage: { _ in },
            cancelEnabled: true,
            stopPlayback: Binding.constant(false)
        )
        .environmentObject(ChatModel())
    }
}
