package kr.dot.relay

import org.junit.Assert.*
import org.junit.Test

class PostPairRetryTest {
    @Test fun retriesOnlyRecentLocalRejectionOnce() {
        val rejected = AuthFailure.PAIRING_REQUIRED
        assertTrue(PostPairRetry.allowed(rejected, 0, true, false))
        assertTrue(PostPairRetry.allowed(rejected, 15_000, true, false))
        assertFalse(PostPairRetry.allowed(rejected, 15_001, true, false))
        assertFalse(PostPairRetry.allowed(rejected, null, true, false))
        assertFalse(PostPairRetry.allowed(rejected, 100, false, false))
        assertFalse(PostPairRetry.allowed(rejected, 100, true, true))
        assertFalse(PostPairRetry.allowed(AuthFailure.TLS_FAILURE, 100, true, false))
    }
    @Test fun fingerprintMatchesAospDisplayFormat() {
        assertEquals("90:01:50:98:3C:D2:4F:B0:D6:96:3F:7D:28:E1:7F:72",
            AdbIdentityProof.androidSettingsFingerprint("abc".toByteArray()))
    }
}
