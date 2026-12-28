package com.airtv.receiver.link

import java.io.IOException

/** An accepted manifest is not proof of sustained playback. */
internal enum class AceAccess {
    ACCEPTED, PREMIUM, UNAVAILABLE, UNKNOWN;

    companion object {
        fun check(probe: () -> Unit): AceAccess = try {
            probe()
            ACCEPTED
        } catch (_: AcePlaybackSession.PremiumRequired) {
            PREMIUM
        } catch (_: AcePlaybackSession.ContentUnavailable) {
            UNAVAILABLE
        } catch (_: IOException) {
            UNKNOWN
        } catch (_: org.json.JSONException) {
            UNKNOWN
        }
    }
}
