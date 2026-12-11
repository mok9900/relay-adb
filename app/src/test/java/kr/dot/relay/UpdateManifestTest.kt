package kr.dot.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant

class UpdateManifestTest {
    private val keys = key()
    private val verifier = UpdateVerifier(keys.public)
    private val build = BuildIdentity("relay-2-demo", "a".repeat(40), "b".repeat(64), "e".repeat(64),
        "libadb-3.1.1", 2, 2, 0, 1, HotfixSettings().defaultsDigest(), "kr.dot.relay")
    private val target = UpdateTarget(2,31,"Samsung","SM-P613",build)
    private val binding = """{"buildId":"${build.buildId}","gitSha":"${build.gitSha}",
        "apkSha256":"${build.apkSha256}","certificateSha256":"${build.certificateSha256}",
        "adbEngine":"${build.adbEngine}","hotfixEngine":2,"configSchema":2,"databaseSchema":0,"migration":1,
        "defaultsSha256":"${build.defaultsSha256}","applicationId":"${build.applicationId}"}"""
    private val now = Instant.parse("2026-12-11T12:00:00Z")
    private val payload = """{"schema":2,"id":"tab-local-profiles","sequence":1,"channel":"STABLE",
        "generation":1,"revision":1,"supersedes":[],"targetBuild":$binding,
        "published":"2026-12-11T00:00:00Z","expires":"2027-01-11T00:00:00Z","changes":"Longer discovery window",
        "fixes":["owned-interface-portability"],"compatibility":{"minAppCode":2,"maxAppCode":2,"minApi":30,
        "maxApi":36,"manufacturers":["samsung"],"models":["SM-P613"],"oneUi":null},"requiresReconnect":true,
        "settings":{"connectTimeoutSeconds":10,"discoveryMillis":6500,"preferIpv6":false,"logLines":200},"apk":null}"""

    private fun key(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun signed(value: String = payload, pair: KeyPair = keys): SignedOffer {
        val body = value.toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(body); sign() }
        return SignedOffer(body,signature)
    }
    private fun verify(json: String = payload) = verifier.verify(signed(json), UpdateChannel.STABLE,target,now)

    @Test fun authenticConfigurationAccepted() {
        val update = verify()
        assertEquals("tab-local-profiles", update.id)
        assertEquals(1L,update.sequence)
        assertEquals(HotfixSettings(10,6500,false,200),update.settings)
    }

    @Test fun rejectsWrongKeyAndEditedPayload() {
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(signed(pair=key()),null,target,now) }
        val authentic = signed()
        val changed = authentic.copy(body = payload.replace("6500","7200").toByteArray())
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(changed,null,target,now) }
    }

    @Test fun rejectsExpiredFutureMismatchedChannelOrDevice() {
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(signed(),null,target,now.plusSeconds(40*86400L)) }
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(signed(),null,target,now.minusSeconds(86400L)) }
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(signed(),UpdateChannel.BETA,target,now) }
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(signed(),null,target.copy(appCode=1),now) }
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(signed(),null,target.copy(api=29),now) }
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(signed(),null,target.copy(model="other"),now) }
    }

    @Test fun rejectsDuplicateUnknownAndIllTypedSettingsEvenWhenSigned() {
        listOf(
            payload.replace("\"logLines\":200", "\"logLines\":199,\"logLines\":200"),
            payload.replace("\"logLines\":200", "\"logLines\":200,\"disableAuthentication\":true"),
            payload.replace("\"logLines\":200", "\"logLines\":\"200\""),
            payload.replace("\"logLines\":200", "\"logLines\":200.0"),
            payload.replace("\"logLines\":200", "\"logLines\":1500"),
            payload.replace("\"oneUi\":null", "\"oneUi\":\"5.1\"")
        ).forEach { bad -> assertThrows(RuntimeException::class.java) { verify(bad) } }
    }

    @Test fun replayFloorAndDigest() {
        UpdateVerifier.acceptSequence(7,6)
        assertThrows(IllegalArgumentException::class.java) { UpdateVerifier.acceptSequence(6,6) }
        assertThrows(IllegalArgumentException::class.java) { UpdateVerifier.acceptSequence(5,6) }
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",UpdateVerifier.digest(byteArrayOf()))
        assertFalse(payload.isBlank())
    }

    @Test fun apkAddressAndCertificateAreStrictlySignedAndBounded() {
        val metadata = """{"tag":"v0.3.0","asset":"Relay-ADB.apk","versionCode":3,"versionName":"0.3.0",
            "bytes":123,"sha256":"${"a".repeat(64)}","certificateSha256":"${"e".repeat(64)}"}"""
        val withApk = payload.replace("\"apk\":null","\"apk\":$metadata")
        val verified = verify(withApk)
        assertEquals("v0.3.0",verified.apk?.tag)
        assertEquals(3L,verified.apk?.versionCode)
        listOf(withApk.replace("v0.3.0","v0/asset"), withApk.replace("Relay-ADB.apk","../Relay-ADB.apk"),
            withApk.replace("\"bytes\":123","\"bytes\":9999999999"),
            withApk.replace("e".repeat(64),"x".repeat(64))).forEach { bad ->
            assertThrows(RuntimeException::class.java) { verify(bad) }
        }
    }

    @Test fun sameVersionCannotReadOtherBuildSignerOrDefaults() {
        val otherBuilds = listOf(
            build.copy(buildId="relay-2-another"),
            build.copy(gitSha="1".repeat(40)),
            build.copy(apkSha256="1".repeat(64)),
            build.copy(certificateSha256="1".repeat(64)),
            build.copy(adbEngine="libadb-3.1.2"),
            build.copy(hotfixEngine=3),
            build.copy(configSchema=3),
            build.copy(databaseSchema=1),
            build.copy(migration=2),
            build.copy(defaultsSha256="1".repeat(64)),
            build.copy(applicationId="org.other.relay")
        )
        for (otherBuild in otherBuilds) {
            assertThrows(IllegalArgumentException::class.java) {
                verifier.verify(signed(), null, target.copy(build=otherBuild), now)
            }
        }
    }

    @Test fun legacyOrUnidentifiedBuildFailsClosedAndIntegratedFixIsNotOverridden() {
        assertThrows(IllegalArgumentException::class.java) { verify(payload.replace("\"schema\":2","\"schema\":1")) }
        assertThrows(IllegalArgumentException::class.java) { verifier.verify(signed(),null,target.copy(build=null),now) }
        assertThrows(IllegalArgumentException::class.java) {
            verifier.verify(signed(),null,target.copy(integratedFixes=setOf("owned-interface-portability")),now)
        }
    }

    @Test fun generationRevisionOrderAndSupersessionMetadata() {
        val update = verify(payload.replace("\"supersedes\":[]", "\"supersedes\":[\"old-pairing-fix\"]"))
        assertEquals(setOf("old-pairing-fix"), update.supersedes)
        assertEquals(UpdateRevision(1,1), update.revisionKey)
        org.junit.Assert.assertTrue(UpdateRevision(2,1) > UpdateRevision(1,Long.MAX_VALUE))
        assertThrows(IllegalArgumentException::class.java) {
            verify(payload.replace("\"supersedes\":[]", "\"supersedes\":[\"tab-local-profiles\"]"))
        }
        assertThrows(IllegalArgumentException::class.java) { verify(payload.replace("\"revision\":1","\"revision\":0")) }
        assertEquals("c93a3eaa7fed1f6f9d92de9c0cbe2f9a24482cd53d793a9cfdec590664d457fd", HotfixSettings().defaultsDigest())
    }
}
