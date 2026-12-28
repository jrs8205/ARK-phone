package org.jarsi.arkphone.diagnostics

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.jarsi.arkphone.telecom.RingPlan
import org.jarsi.arkphone.voip.SignalingMessage
import org.jarsi.arkphone.voip.VoipCallState

/** No general string, object or map sink. Wire fields each have their own validator. */
internal interface Fields {
    fun num(key: K, value: Number?)
    fun flag(key: K, value: Boolean?)
    fun choice(key: K, value: Enum<*>?)
    fun phone(value: String?)
    fun peer(value: String?)
    fun localId(value: String?)
    fun deliveryId(value: String?)
    fun callId(value: String?)
    fun reason(value: String?)
    fun channel(value: String?)
    fun frameType(value: String?)
    fun failure(error: Throwable, stack: Boolean = false)
}

internal fun Fields.ringDecision(filter: Int, plan: RingPlan, channelId: String) {
    num(K.filter, filter)
    choice(K.announce, plan.announceMode)
    flag(K.willSpeak, plan.willSpeak)
    channel(channelId)
    choice(K.path, plan.path)
    flag(K.silent, plan.silentRing)
    flag(K.system, plan.system)
    flag(K.sound, plan.sound)
    flag(K.vibrate, plan.vibrate)
}

internal fun Fields.frame(message: SignalingMessage) {
    frameType(message.type)
    deliveryId(message.deliveryId)
    peer(message.from ?: message.to)
    val payload = message.payload ?: return
    callId((payload["callId"] as? JsonPrimitive)?.content)
    reason(((payload["reason"] ?: payload["code"]) as? JsonPrimitive)?.content)
    flag(K.online, (payload["online"] as? JsonPrimitive)?.booleanOrNull)
    flag(K.waking, (payload["waking"] as? JsonPrimitive)?.booleanOrNull)
    flag(K.limited, (payload["limited"] as? JsonPrimitive)?.booleanOrNull)
    flag(K.technicalEnds, (payload["technicalEnds"] as? JsonPrimitive)?.booleanOrNull)
}

internal fun Fields.ref(key: K, instance: Any?) = num(key, instance?.let(System::identityHashCode))
internal fun Fields.since(start: Long) = num(K.durationMs, android.os.SystemClock.elapsedRealtime() - start)

@Suppress("NOTHING_TO_INLINE")
internal inline fun traceTime() = if (DIAG) android.os.SystemClock.elapsedRealtime() else 0L

private enum class Phase { IDLE, CONNECTING, RINGING, IN_CALL, ENDED }

internal fun Fields.callState(state: VoipCallState) {
    choice(K.state, when (state) {
        VoipCallState.Idle -> Phase.IDLE
        VoipCallState.Connecting -> Phase.CONNECTING
        is VoipCallState.Ringing -> Phase.RINGING
        VoipCallState.InCall -> Phase.IN_CALL
        is VoipCallState.Ended -> Phase.ENDED
    })
    if (state is VoipCallState.Ended) reason(state.reason)
}

internal enum class E {
    activity_back, activity_created, activity_destroyed, activity_front, activity_started, activity_stopped,
    app_channels, app_crash, app_injected, app_migration_done, app_migration_start, app_package,
    app_package_done, app_previous_exit, app_ready, app_recovery, app_recovery_done, app_recovery_failure,
    app_schedule_done, app_schedule_start, app_start,
    audio_auto, audio_carrier, audio_mute, audio_ringback_start, audio_ringback_stop, audio_routes,
    audio_speaker, audio_state,
    call_admit, call_answer, call_answer_silence, call_bind, call_drop_blocked, call_drop_busy,
    call_drop_changed, call_drop_disabled, call_drop_mic, call_drop_restore, call_drop_unlinked, call_finish,
    call_contact, call_incoming, call_incoming_refused, call_links, call_look, call_no_mic, call_outgoing, call_refused, call_restore,
    call_ringing, call_show_incoming, call_show_ongoing, call_state, call_telecom_failed, call_wait_links,
    carrier_added, carrier_details, carrier_removed, carrier_ring, carrier_rules, carrier_screen,
    carrier_screen_result, carrier_state, carrier_teardown,
    clock_response,
    connect_begin, connect_identity, connect_lock_acquired, connect_new, connect_reach, connect_ready,
    connect_startup, connect_timeout, connect_unconfigured, connect_wait_open, connect_wake,
    control_added, control_answer, control_hangup, control_hold, control_mute, control_reject,
    control_removed, control_speaker,
    device_filter, device_idle, device_network_blocked, device_network_changed, device_network_gained,
    device_network_losing, device_network_lost, device_saver, device_screen_off, device_screen_on,
    device_snapshot, device_unlocked,
    drain_begin, drain_buffer, drain_cancel, drain_cancelled, drain_choose, drain_done, drain_frame,
    drain_ignore_end, drain_ignore_technical, drain_invalid_stamp, drain_missing_offer, drain_offer,
    engine_dispatch, engine_drop, engine_drop_request, engine_identity, engine_receive, engine_ring,
    engine_start, engine_state, engine_unsent,
    fallback_end, fallback_reach, fallback_telecom, fallback_timeout,
    http_failure,
    ice_connection, ice_gather, ice_local, ice_peer,
    log_marker, log_overflow,
    notification_blocked_cancel, notification_blocked_post, notification_call_cancel,
    notification_call_disabled, notification_call_error, notification_call_post, notification_foreground,
    notification_incoming, notification_message_cancel, notification_message_post, notification_missed_cancel,
    notification_missed_post, notification_ongoing, notification_schedule_cancel, notification_schedule_post,
    push_already_synced, push_attempt, push_exhausted, push_fetched, push_http, push_pending, push_post,
    push_refresh, push_register, push_register_result, push_result, push_retry, push_rotated, push_superseded,
    push_unconfigured,
    reach_end, reach_query, reach_reply,
    ring_discard, ring_end, ring_error, ring_filter_sample, ring_filter_unknown, ring_plan, ring_play,
    ring_play_failed, ring_prepare, ring_prepare_failed, ring_prepared, ring_release, ring_release_failed,
    ring_released, ring_request, ring_screen, ring_silence, ring_silence_button, ring_silence_screen_off,
    ring_silence_telecom, ring_start, ring_stop, ring_stop_failed, ring_vibrate, ring_vibrate_failed,
    ring_vibrate_stop,
    route_attempt, route_begin, route_carrier, route_fallback,
    service_command, service_delivery, service_failure, service_foreground_created,
    service_foreground_destroyed, service_incall_created, service_incall_destroyed, service_launch,
    service_listener_created, service_listener_destroyed, service_match, service_promoted,
    service_push_created, service_push_destroyed, service_ready, service_refused, service_request,
    service_reset, service_result, service_screening_created, service_screening_destroyed,
    service_sms_created, service_sms_destroyed, service_start, service_stop,
    session_adapter, session_audio, session_candidates, session_create, session_end, session_frame,
    session_hangup, session_media_error, session_mic_failed, session_notify, session_prepare, session_reject,
    session_reset, session_state, session_turn, session_turn_http, session_turn_result,
    settings_snapshot,
    socket_closed, socket_closing, socket_create, socket_dispatch, socket_enqueue, socket_evict,
    socket_failed, socket_forced, socket_handoff, socket_handshake, socket_installed, socket_invalid_request,
    socket_local_close, socket_open, socket_peer_closing, socket_ping, socket_ping_arm,
    socket_ping_outstanding, socket_pong, socket_receive, socket_reconnect_skipped, socket_requeue,
    socket_resend, socket_resend_batch, socket_retry_armed, socket_retry_cancel, socket_retry_fired,
    socket_send, socket_send_refused, socket_stash, socket_stop, socket_submitted, socket_terminal,
    speech_cancel, speech_done, speech_error, speech_gate, speech_init, speech_mode, speech_refused,
    speech_request, speech_result, speech_started, speech_stop, speech_stopped, speech_whatsapp,
    telecom_activate, telecom_active, telecom_active_result, telecom_add, telecom_answer,
    telecom_answer_failure, telecom_answer_request, telecom_answer_result, telecom_available,
    telecom_disconnect, telecom_ended, telecom_failure, telecom_inactive, telecom_ready, telecom_register,
    telecom_released, telecom_remove, telecom_route, telecom_speaker,
    timer_call_arm, timer_call_cancel, timer_call_fire, timer_grace_arm, timer_grace_done, timer_reach_arm,
    timer_reach_done, timer_registration_abort, timer_registration_arm, timer_registration_cancel,
    timer_registration_fire, timer_service_arm, timer_service_cancel, timer_service_fire, timer_speech_arm,
    timer_speech_cancel, timer_speech_fire,
    wake_connect_failed, wake_finished, wake_force, wake_hold_timeout, wake_margin_done, wake_offer_timeout,
    wake_push, wake_ring_emitted, wake_wait_offer, wake_join,
    socket_network_wait, socket_network_ready, socket_negotiated, socket_ready_sent,
    delivery_ack_sent, delivery_ack_received, delivery_redelivery, delivery_duplicate, delivery_expired,
}

internal enum class K {
    accepted, action, adapter, all, allowed, announce, answered, ark, attempt, available, banner, blocked,
    boot, busy, bypass, bytes, category, cellular, channelSound, channelVibrate, client, code, count, current,
    dataSaver, decoded, delayMs, deviceLocked, direct, direction, disconnect, draining, durationMs, earpiece,
    enabled, ethernet, exempt, exitReason, exitStatus, exitTimeMs, extra, favorites, filter, flags, focused,
    foreground, fullScreen, fullScreenAccess, generation, handle, held, hidden, high, http, id, idle,
    importance, interactive, interrupted, intervalSeconds, keep, limited, linked, listeners, locked, marker, matched,
    matches, microphone, missed, mode, muted, notificationVolume, notifications, notifyPeer, offsetMs, ok,
    online, originalPriority, path, pending, posted, powerSave, precisionMs, prefixes, prepared, previousPid,
    priority, promoted, query, queued, quiet, reachable, reachResult, ready, receivedMs, registered, remaining,
    remainingMs, repeatAllowed, repeatMinutes, request, restricted, reused, ringVolume, ringer, ringing,
    rings, route, routes, rttMs, running, runningCalls, schedule, sdk, sentMs, serverMs, session, signal,
    silent, simLimited, socket, sound, speaker, standbyBucket, startComponent, startElapsed, startId,
    startReason, started, state, suppressed, system, technicalEnds, timeoutMs, transport, ttl, uncertaintyMs,
    unknown, update, validated, versionCode, vibrate, visible, vpn, waiting, waking, whatsApp, wifi, willSpeak,
}
