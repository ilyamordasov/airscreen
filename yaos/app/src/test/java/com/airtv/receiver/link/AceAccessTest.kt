package com.airtv.receiver.link

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.SocketTimeoutException
import org.json.JSONException

class AceAccessTest {
    @Test fun engineRejectionsInSuccessfulHttpResponsesAreNotPlayable() {
        fun classify(message: String) = AceAccess.check {
            AcePlaybackSession.parse(org.json.JSONObject().put("error", message), 6878)
        }
        assertEquals(AceAccess.UNAVAILABLE, classify("failed to load content"))
        assertEquals(AceAccess.PREMIUM, classify("To continue, you need to activate premium"))
        assertEquals(AceAccess.UNKNOWN, classify("temporary error"))
    }

    @Test fun timeoutsAreNotPremiumRejections() {
        assertEquals(AceAccess.PREMIUM, AceAccess.check { throw AcePlaybackSession.PremiumRequired() })
        assertEquals(AceAccess.UNKNOWN, AceAccess.check { throw SocketTimeoutException() })
        assertEquals(AceAccess.UNKNOWN, AceAccess.check { throw JSONException("Invalid response") })
        assertEquals(AceAccess.ACCEPTED, AceAccess.check {})
    }
}
