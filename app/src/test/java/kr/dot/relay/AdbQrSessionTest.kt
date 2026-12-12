package kr.dot.relay

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AdbQrSessionTest {
    @Test fun aospPayloadIsWellFormedAndEachSessionUnique() {
        val sessions = (1..16).map { AdbQrSession.create() }
        val payload = sessions.first().payload()!!
        assertTrue(payload.matches(Regex("WIFI:T:ADB;S:studio-[A-Za-z0-9]{10};P:[A-Za-z0-9]{20};;")))
        assertEquals(16,sessions.map { it.instance }.toSet().size)
        assertEquals(16,sessions.map { it.payload()!!.substringAfter(";P:") }.toSet().size)
        assertFalse(sessions.first().toString().contains(payload.substringAfter(";P:").take(20)))
    }

    @Test fun refusesWrongNameRemoteServiceAndWrongTypeBeforeHandoff() {
        val s = AdbQrSession.create()
        assertNull(s.consume("_adb-tls-pairing._tcp",s.instance+"-2",true,"127.0.0.1",45671))
        assertNull(s.consume("_adb-tls-pairing._tcp",s.instance,false,"192.168.1.4",45671))
        assertNull(s.consume("_adb-tls-connect._tcp",s.instance,true,"127.0.0.1",45671))
        assertNull(s.consume("_adb-tls-pairing._tcp",s.instance,true,"127.0.0.1",65536))
        assertTrue(s.matches("_adb-tls-pairing._tcp.local.",s.instance,true))
    }

    @Test fun expiryAndCancellationDoNotReturnASecret() {
        var time = 100L
        val s = AdbQrSession.create(1000) { time }
        time += 1000
        assertNull(s.payload())
        assertNull(s.consume("_adb-tls-pairing._tcp",s.instance,true,"::1",45671))

        val second = AdbQrSession.create(1000) { time }
        second.cancel()
        assertFalse(second.active())
        assertNull(second.payload())
    }

    @Test fun pendingHandoffRechecksExpiryAndPasswordCanBeUsedOnlyOnce() {
        var time = 100L
        val late = AdbQrSession.create(1000) { time }
        val pending = late.consume("_adb-tls-pairing._tcp.",late.instance,true,"::1",45671)!!
        time += 1000
        assertFalse(pending.usePassword { fail("expired secret passed to adapter"); true })

        val s = AdbQrSession.create(1000) { time }
        val expected = s.payload()!!.substringAfter(";P:").removeSuffix(";;")
        val accepted = s.consume("_adb-tls-pairing._tcp",s.instance,true,"::1",45671)!!
        assertNull(s.payload())
        assertFalse(accepted.toString().contains(expected))
        assertTrue(accepted.usePassword { it == expected })
        assertFalse(accepted.usePassword { fail("secret reused"); true })
    }

    @Test fun concurrentDuplicateEventsCanOnlyConsumeOnePairingSession() {
        val s = AdbQrSession.create()
        val start = CountDownLatch(1)
        val executors = Executors.newFixedThreadPool(2)
        try {
            val tasks = (1..2).map {
                executors.submit<Boolean> {
                    start.await()
                    s.consume("_adb-tls-pairing._tcp",s.instance,true,"127.0.0.1",45671) != null
                }
            }
            start.countDown()
            assertEquals(1,tasks.count { it.get(3,TimeUnit.SECONDS) })
        } finally { executors.shutdownNow() }
    }
}
