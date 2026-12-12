package io.github.muntashirakon.adb

import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class AospPairingPeerTypeTest {
    @Test fun authenticatedDeviceGuidIsAospTypeOne() {
        PairingConnectionCtx.requireDeviceGuidType(1)
    }

    @Test fun authenticatedClientRsaAndUnknownTypesAreNotDeviceGuid() {
        listOf(0.toByte(), 2.toByte(), (-1).toByte()).forEach {
            assertThrows(IOException::class.java) { PairingConnectionCtx.requireDeviceGuidType(it) }
        }
    }
}
