package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test

class DriveConsentTest {
    @Test fun acceptsExactScopeAndRedacts() {
        val grant = DriveConsent.accept("never-log-me",listOf(DriveProtocol.SCOPE))
        assertEquals("never-log-me",grant.accessToken())
        assertFalse(grant.toString().contains("never-log-me"))
        grant.disconnect()
        try { grant.accessToken(); fail() } catch (_: DriveAuthorizationRequired) {}
    }
    @Test fun rejectsBroadOrMissingScope() {
        for (scopes in listOf(emptyList(),listOf("https://www.googleapis.com/auth/drive"),listOf(DriveProtocol.SCOPE,"openid")))
            try { DriveConsent.accept("private",scopes); fail() } catch (_: IllegalArgumentException) {}
    }
    @Test fun rejectsMissingToken() {
        try { DriveConsent.accept(null,listOf(DriveProtocol.SCOPE)); fail() } catch (_: DriveAuthorizationRequired) {}
    }
}
