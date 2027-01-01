import Foundation
import Testing
@testable import CozyTingCoreKit

@Suite("Speaker Volume Reverse Sync Tests")
struct SpeakerVolumeSyncTests {
    private func makeReceiver(
        ip: String,
        uiState: String = "streaming",
        volumeNow: Int? = 30,
        externalTakeover: Bool = false
    ) throws -> ReceiverStats {
        let volStr = volumeNow.map(String.init) ?? "null"
        let phase = externalTakeover ? "taken_over" : uiState
        let raw = """
        {
          "ip": "\(ip)",
          "auth": "safety",
          "device_channel": null,
          "phase": "\(phase)",
          "ui_state": "\(uiState)",
          "display_latency_ms": 420,
          "volume_original": 30,
          "volume_premute_ack": null,
          "volume_now": \(volStr),
          "mirror_mode": 2,
          "state": 2,
          "setup_transport": "",
          "time_offset_us": 1000,
          "timer_requests": 1,
          "video_latency_msgs": 0,
          "rtsp_runtime_requests": 0,
          "heartbeat_acks": 1,
          "aus_written": 10,
          "bytes_written": 1000,
          "runtime_time_offsets_sent": 0,
          "runtime_time_offsets_acked": 0,
          "pauses_acked": 0,
          "resumes_acked": 0,
          "volume_after_play_ack": 30,
          "reconnects": 0,
          "joined_late": false,
          "aus_blackholed": 0,
          "channel_ack": null,
          "latency_e2e_est_ms": 420,
          "latency_schedule_ahead_ms": 400,
          "notifies": [],
          "error": null,
          "external_takeover": \(externalTakeover ? "true" : "false"),
          "takeover_reason": null
        }
        """
        return try JSONDecoder().decode(ReceiverStats.self, from: Data(raw.utf8))
    }

    @Test("Reverse sync updates speaker volume and recalculates group master average")
    func reverseSyncUpdatesSpeakerAndGroupAverage() throws {
        var controller = SpeakerVolumeSyncController(graceWindowSeconds: 2.5)
        let rA = try makeReceiver(ip: "192.0.2.10", volumeNow: 54)
        let rB = try makeReceiver(ip: "192.0.2.11", volumeNow: 30)

        let res = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: ["192.0.2.10", "192.0.2.11"],
            receivers: [rA, rB],
            currentMasterVolume: 30,
            currentSpeakerVolumes: ["192.0.2.10": 30, "192.0.2.11": 30],
            isDraggingMaster: false,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: false,
            now: 100.0
        )
        #expect(res.hasChanges == true)
        #expect(res.updatedSpeakerVolumes == ["192.0.2.10": 54])
        #expect(res.newMasterVolume == 42)

        // Idempotent when already matching
        let noop = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: ["192.0.2.10", "192.0.2.11"],
            receivers: [rA, rB],
            currentMasterVolume: 42,
            currentSpeakerVolumes: ["192.0.2.10": 54, "192.0.2.11": 30],
            isDraggingMaster: false,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: false,
            now: 101.0
        )
        #expect(noop.hasChanges == false)
    }

    @Test("Active drag and pending high-volume confirmation suppress slider overwrites")
    func activeDragAndConfirmationSuppression() throws {
        var controller = SpeakerVolumeSyncController()
        let rA = try makeReceiver(ip: "192.0.2.10", volumeNow: 68)
        let rB = try makeReceiver(ip: "192.0.2.11", volumeNow: 44)

        let masterDrag = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: ["192.0.2.10", "192.0.2.11"],
            receivers: [rA, rB],
            currentMasterVolume: 30,
            currentSpeakerVolumes: ["192.0.2.10": 30, "192.0.2.11": 30],
            isDraggingMaster: true,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: false,
            now: 100.0
        )
        #expect(masterDrag.hasChanges == false)

        let confirmPending = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: ["192.0.2.10", "192.0.2.11"],
            receivers: [rA, rB],
            currentMasterVolume: 30,
            currentSpeakerVolumes: ["192.0.2.10": 30, "192.0.2.11": 30],
            isDraggingMaster: false,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: true,
            now: 100.0
        )
        #expect(confirmPending.hasChanges == false)

        let speakerDrag = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: ["192.0.2.10", "192.0.2.11"],
            receivers: [rA, rB],
            currentMasterVolume: 30,
            currentSpeakerVolumes: ["192.0.2.10": 30, "192.0.2.11": 30],
            isDraggingMaster: false,
            draggingSpeakerIds: ["192.0.2.10"],
            isVolumeConfirmPending: false,
            now: 100.0
        )
        #expect(speakerDrag.updatedSpeakerVolumes == ["192.0.2.11": 44])
        #expect(speakerDrag.newMasterVolume == nil)
    }

    @Test("Post-setVolume grace window prevents snap-back and releases immediately on target echo")
    func graceWindowAndTargetEchoRelease() throws {
        var controller = SpeakerVolumeSyncController(graceWindowSeconds: 2.5)
        let ip = "192.0.2.10"
        controller.recordLocalCommand(ip: ip, targetVolume: 50, now: 10.0)

        // Stale frame inside grace window must not bounce slider back to 30
        let stale = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: [ip],
            receivers: [try makeReceiver(ip: ip, volumeNow: 30)],
            currentMasterVolume: 50,
            currentSpeakerVolumes: [ip: 50],
            isDraggingMaster: false,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: false,
            now: 11.2
        )
        #expect(stale.hasChanges == false)

        // Echo matching 50 releases guard early
        let echo = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: [ip],
            receivers: [try makeReceiver(ip: ip, volumeNow: 50)],
            currentMasterVolume: 50,
            currentSpeakerVolumes: [ip: 50],
            isDraggingMaster: false,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: false,
            now: 11.5
        )
        #expect(echo.hasChanges == false)

        // Subsequent external change to 76 (above 60% high-volume cap) syncs immediately
        let voiceUp = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: [ip],
            receivers: [try makeReceiver(ip: ip, volumeNow: 76)],
            currentMasterVolume: 50,
            currentSpeakerVolumes: [ip: 50],
            isDraggingMaster: false,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: false,
            now: 11.8
        )
        #expect(voiceUp.updatedSpeakerVolumes == [ip: 76])
        #expect(voiceUp.newMasterVolume == 76)

        // Quantized speaker reporting 50 for requested 52 converges after grace window expires
        controller.recordLocalCommand(ip: ip, targetVolume: 52, now: 20.0)
        let expired = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: [ip],
            receivers: [try makeReceiver(ip: ip, volumeNow: 50)],
            currentMasterVolume: 52,
            currentSpeakerVolumes: [ip: 52],
            isDraggingMaster: false,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: false,
            now: 22.6
        )
        #expect(expired.updatedSpeakerVolumes == [ip: 50])
        #expect(expired.newMasterVolume == 50)
    }

    @Test("Non-streaming, null volume_now, and external takeover receivers are ignored")
    func ignoresNonStreamingAndTakeoverReceivers() throws {
        var controller = SpeakerVolumeSyncController()
        let receivers = [
            try makeReceiver(ip: "192.0.2.10", uiState: "connecting", volumeNow: 90),
            try makeReceiver(ip: "192.0.2.11", uiState: "reconnecting", volumeNow: 80),
            try makeReceiver(ip: "192.0.2.12", uiState: "streaming", volumeNow: nil),
            try makeReceiver(ip: "192.0.2.13", uiState: "streaming", volumeNow: 70, externalTakeover: true),
        ]
        let res = controller.reconcile(
            isCasting: true,
            selectedSpeakerIds: ["192.0.2.10", "192.0.2.11", "192.0.2.12", "192.0.2.13"],
            receivers: receivers,
            currentMasterVolume: 30,
            currentSpeakerVolumes: [
                "192.0.2.10": 30,
                "192.0.2.11": 30,
                "192.0.2.12": 30,
                "192.0.2.13": 30,
            ],
            isDraggingMaster: false,
            draggingSpeakerIds: [],
            isVolumeConfirmPending: false,
            now: 100.0
        )
        #expect(res.hasChanges == false)
    }
}
