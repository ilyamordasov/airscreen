package com.airtv.receiver.link

import java.io.IOException

/** An accepted manifest is not proof of sustained playback. */
internal enum class AceAccess {
    ACCEPTED, PREMIUM, UNKNOWN;

    companion object {
        fun check(openAndClose: () -> Unit): AceAccess = try {
            openAndClose()
            ACCEPTED
        } catch (_: AcePlaybackSession.PremiumRequired) {
            PREMIUM
        } catch (_: IOException) {
            UNKNOWN
        } catch (_: org.json.JSONException) {
            UNKNOWN
        }
    }
}
