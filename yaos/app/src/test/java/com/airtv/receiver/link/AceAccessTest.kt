package com.airtv.receiver.link

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.SocketTimeoutException
import org.json.JSONException

class AceAccessTest {
    @Test fun onlyExplicitPremiumRejectionsAreHidden() {
        assertEquals(AceAccess.PREMIUM, AceAccess.check { throw AcePlaybackSession.PremiumRequired() })
        assertEquals(AceAccess.UNKNOWN, AceAccess.check { throw SocketTimeoutException() })
        assertEquals(AceAccess.UNKNOWN, AceAccess.check { throw JSONException("Invalid response") })
        assertEquals(AceAccess.ACCEPTED, AceAccess.check {})
    }
}
