package com.cozyting.app.update

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import com.cozyting.app.compat.PackageSigningCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSigningInfo
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34])
class ApkIntegrityVerifierTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val testPkg = "com.cozyting.app"
    private val releaseSig = Signature("30820122300d06092a864886f70d01010105000382010f003082010a0282010100aa")
    private val otherSig = Signature("30820122300d06092a864886f70d01010105000382010f003082010a0282010100bb")

    private fun newDummyApk(name: String = "cozyting-v0.9.16-arm64-v8a.apk"): Pair<File, String> {
        val f = tmp.newFile(name)
        f.writeBytes("cozyting-test-apk-payload-$name".toByteArray())
        return f to ApkIntegrityVerifier.computeFileSha256Hex(f)
    }

    private fun signingInfoWith(vararg sigs: Signature): SigningInfo {
        val info = SigningInfo()
        val shadow = Shadow.extract<ShadowSigningInfo>(info)
        shadow.setSignatures(arrayOf(*sigs))
        return info
    }

    private fun packageInfo(
        pkg: String = testPkg,
        signingInfo: SigningInfo? = null,
        legacySignatures: Array<Signature>? = null,
    ): PackageInfo = PackageInfo().apply {
        packageName = pkg
        this.signingInfo = signingInfo
        @Suppress("DEPRECATION")
        this.signatures = legacySignatures
    }

    @Test
    fun httpsPolicyRejectsPlainHttpAndInvalidUrls() {
        assertTrue(UpdateConfig.isAllowedHttpsUrl(UpdateConfig.MANIFEST_PRIMARY_URL))
        assertTrue(UpdateConfig.isAllowedHttpsUrl(UpdateConfig.MANIFEST_SECONDARY_URL))
        assertTrue(UpdateConfig.isAllowedHttpsUrl(UpdateConfig.FEEDBACK_API_URL))
        assertTrue(UpdateConfig.isAllowedHttpsUrl(UpdateConfig.RELEASES_FALLBACK_API_URL))
        assertFalse(UpdateConfig.isAllowedHttpsUrl("http://raw.githubusercontent.com/JasirVoriya/cozyting/main/update.json"))
        assertFalse(UpdateConfig.isAllowedHttpsUrl("ftp://example.com/app.apk"))
        assertFalse(UpdateConfig.isAllowedHttpsUrl("file:///tmp/app.apk"))
        assertFalse(UpdateConfig.isAllowedHttpsUrl(""))
    }

    @Test
    fun sha256SumsExtractionAndFileVerificationWork() {
        val f = tmp.newFile("cozyting-v0.9.8-arm64-v8a.apk")
        f.writeBytes("cozyting-test-apk-payload".toByteArray())
        val realHash = ApkIntegrityVerifier.computeFileSha256Hex(f)
        assertTrue(ApkIntegrityVerifier.isValidSha256Hex(realHash))

        val sumsTxt = """
            0000000000000000000000000000000000000000000000000000000000000000  cozyting-cli-v0.9.8-linux-x86_64.tar.gz
            $realHash  cozyting-v0.9.8-arm64-v8a.apk
        """.trimIndent()
        assertEquals(
            realHash,
            ApkIntegrityVerifier.extractSha256ForAsset(sumsTxt, "cozyting-v0.9.8-arm64-v8a.apk"),
        )
        assertNull(ApkIntegrityVerifier.extractSha256ForAsset(sumsTxt, "missing.apk"))

        assertTrue(ApkIntegrityVerifier.verifySha256(f, realHash) is ApkIntegrityVerifier.VerifyResult.Ok)
        assertTrue(ApkIntegrityVerifier.verifySha256(f, "f".repeat(64)) is ApkIntegrityVerifier.VerifyResult.Failed)
        assertTrue(ApkIntegrityVerifier.verifySha256(f, "") is ApkIntegrityVerifier.VerifyResult.Failed)
    }

    @Test
    fun updateChannelAndVersionSuffixNormalizationMatchContract() {
        assertEquals("0.9.7-rc.6", UpdateChannel.stripBuildSuffixes("0.9.7-rc.6-release"))
        assertEquals("0.9.7-rc.6", UpdateChannel.stripBuildSuffixes("v0.9.7-rc.6-acceptance"))
        assertEquals("0.9.6", UpdateChannel.stripBuildSuffixes("0.9.6-release"))
        assertEquals("0.9.6", UpdateChannel.stripBuildSuffixes("0.9.6-acceptance-release"))
        assertEquals(UpdateChannel.PRERELEASE, UpdateChannel.defaultForCurrentVersion("0.9.7-rc.6-release"))
        assertEquals(UpdateChannel.STABLE, UpdateChannel.defaultForCurrentVersion("0.9.6-release"))
    }

    @Test
    fun verifyApkForUpgrade_archiveNullSigningInfoWithMatchingLegacySignatures_succeeds() {
        val (apk, sha) = newDummyApk("legacy-match.apk")
        val installed = packageInfo(signingInfo = signingInfoWith(releaseSig))
        val archive = packageInfo(signingInfo = null, legacySignatures = arrayOf(releaseSig))

        val res = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { archive },
            installedInfoLookup = { installed },
        )

        assertTrue("Expected Ok when legacy signatures match installed signer, got $res", res is ApkIntegrityVerifier.VerifyResult.Ok)
    }

    @Test
    fun verifyApkForUpgrade_archiveEmptySigningInfoWithMatchingLegacySignatures_fallsBackAndSucceeds() {
        val (apk, sha) = newDummyApk("empty-signing-info-fallback.apk")
        val installed = packageInfo(signingInfo = signingInfoWith(releaseSig))
        val archive = packageInfo(signingInfo = SigningInfo(), legacySignatures = arrayOf(releaseSig))

        val res = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { archive },
            installedInfoLookup = { installed },
        )

        assertTrue("Expected Ok when signingInfo has no signers and legacy signatures match, got $res", res is ApkIntegrityVerifier.VerifyResult.Ok)
    }

    @Test
    fun verifyApkForUpgrade_archiveWithSigningInfo_prefersSigningInfoOverLegacySignatures() {
        val (apk, sha) = newDummyApk("prefer-signing-info.apk")
        val installed = packageInfo(signingInfo = signingInfoWith(releaseSig))

        // signingInfo 匹配、legacy 不匹配：应优先采信 signingInfo 并通过
        val archiveModernMatch = packageInfo(
            signingInfo = signingInfoWith(releaseSig),
            legacySignatures = arrayOf(otherSig),
        )
        val okRes = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { archiveModernMatch },
            installedInfoLookup = { installed },
        )
        assertTrue("Expected Ok when signingInfo matches, got $okRes", okRes is ApkIntegrityVerifier.VerifyResult.Ok)

        // signingInfo 不匹配、即便 legacy 匹配：仍应以 signingInfo 为准并 Fail-Closed 拒绝
        val archiveModernMismatch = packageInfo(
            signingInfo = signingInfoWith(otherSig),
            legacySignatures = arrayOf(releaseSig),
        )
        val failRes = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { archiveModernMismatch },
            installedInfoLookup = { installed },
        )
        assertTrue("Expected Failed when signingInfo mismatches, got $failRes", failRes is ApkIntegrityVerifier.VerifyResult.Failed)
    }

    @Test
    fun verifyApkForUpgrade_mismatchedLegacySignatures_failsClosed() {
        val (apk, sha) = newDummyApk("legacy-mismatch.apk")
        val installed = packageInfo(signingInfo = signingInfoWith(releaseSig))
        val archive = packageInfo(signingInfo = null, legacySignatures = arrayOf(otherSig))

        val res = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { archive },
            installedInfoLookup = { installed },
        )

        assertTrue("Expected Failed on legacy signature mismatch, got $res", res is ApkIntegrityVerifier.VerifyResult.Failed)
        assertTrue((res as ApkIntegrityVerifier.VerifyResult.Failed).reasonZh.contains("签名证书与当前已装版本不一致"))
    }

    @Test
    fun verifyApkForUpgrade_missingSignersInBothSigningInfoAndLegacy_failsClosed() {
        val (apk, sha) = newDummyApk("no-signers.apk")
        val installed = packageInfo(signingInfo = signingInfoWith(releaseSig))

        val bothNull = packageInfo(signingInfo = null, legacySignatures = null)
        val resNull = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { bothNull },
            installedInfoLookup = { installed },
        )
        assertTrue(resNull is ApkIntegrityVerifier.VerifyResult.Failed)
        assertTrue((resNull as ApkIntegrityVerifier.VerifyResult.Failed).reasonZh.contains("未包含有效签名证书"))

        val bothEmpty = packageInfo(signingInfo = SigningInfo(), legacySignatures = emptyArray())
        val resEmpty = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { bothEmpty },
            installedInfoLookup = { installed },
        )
        assertTrue(resEmpty is ApkIntegrityVerifier.VerifyResult.Failed)
        assertTrue((resEmpty as ApkIntegrityVerifier.VerifyResult.Failed).reasonZh.contains("未包含有效签名证书"))
    }

    @Test
    fun verifyApkForUpgrade_shaOrPackageNameOrArchiveParseFailure_failsClosed() {
        val (apk, sha) = newDummyApk("fail-closed-gates.apk")
        val installed = packageInfo(signingInfo = signingInfoWith(releaseSig))
        val validArchive = packageInfo(signingInfo = signingInfoWith(releaseSig))

        val badSha = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = "0".repeat(64),
            installedPackageName = testPkg,
            archiveInfoLookup = { validArchive },
            installedInfoLookup = { installed },
        )
        assertTrue(badSha is ApkIntegrityVerifier.VerifyResult.Failed)

        val unparseable = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { null },
            installedInfoLookup = { installed },
        )
        assertTrue(unparseable is ApkIntegrityVerifier.VerifyResult.Failed)

        val wrongPkg = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = "com.cozyting.app.acceptance",
            archiveInfoLookup = { validArchive },
            installedInfoLookup = { installed },
        )
        assertTrue(wrongPkg is ApkIntegrityVerifier.VerifyResult.Failed)
    }

    @Test
    fun packageArchiveInfoForSigning_usesCombinedFlagsAndFallsBackToLegacyGetSignatures() {
        @Suppress("DEPRECATION")
        val legacyFlag = PackageManager.GET_SIGNATURES
        val combinedFlag = PackageSigningCompat.ARCHIVE_SIGNING_FLAGS
        assertEquals(PackageManager.GET_SIGNING_CERTIFICATES or legacyFlag, combinedFlag)

        // 1) 联合标志直接拿到签名时，仅调用一次且不触发回退
        val callsDirect = mutableListOf<Int>()
        val directInfo = packageInfo(signingInfo = signingInfoWith(releaseSig))
        val directResult = PackageSigningCompat.packageArchiveInfoForSigning("/dummy/a.apk") { _, flags ->
            callsDirect += flags
            directInfo
        }
        assertSame(directInfo, directResult)
        assertEquals(listOf(combinedFlag), callsDirect)

        // 2) 联合标志未填充签名时，回退单标志 GET_SIGNATURES
        val callsEmpty = mutableListOf<Int>()
        val emptyCombined = packageInfo(signingInfo = null, legacySignatures = null)
        val legacyFilled = packageInfo(signingInfo = null, legacySignatures = arrayOf(releaseSig))
        val fallbackFromEmpty = PackageSigningCompat.packageArchiveInfoForSigning("/dummy/b.apk") { _, flags ->
            callsEmpty += flags
            if (flags == combinedFlag) emptyCombined else legacyFilled
        }
        assertSame(legacyFilled, fallbackFromEmpty)
        assertEquals(listOf(combinedFlag, legacyFlag), callsEmpty)

        // 3) 联合标志返回 null 或抛异常时，同样回退单标志 GET_SIGNATURES
        val callsError = mutableListOf<Int>()
        val fallbackFromError = PackageSigningCompat.packageArchiveInfoForSigning("/dummy/c.apk") { _, flags ->
            callsError += flags
            if (flags == combinedFlag) error("simulated ROM error") else legacyFilled
        }
        assertSame(legacyFilled, fallbackFromError)
        assertEquals(listOf(combinedFlag, legacyFlag), callsError)

        // 4) 两次均无签名时返回首个解析出的 PackageInfo（由校验器按无签名证书 Fail-Closed 拒绝）
        val callsBothEmpty = mutableListOf<Int>()
        val bothEmptyResult = PackageSigningCompat.packageArchiveInfoForSigning("/dummy/d.apk") { _, flags ->
            callsBothEmpty += flags
            if (flags == combinedFlag) emptyCombined else null
        }
        assertSame(emptyCombined, bothEmptyResult)
        assertEquals(listOf(combinedFlag, legacyFlag), callsBothEmpty)
        assertNull(PackageSigningCompat.apkContentsSigners(bothEmptyResult!!))
    }

    @Test
    fun verifyApkForUpgrade_endToEndWithArchiveFlagFallback_verifiesLegacySigner() {
        val (apk, sha) = newDummyApk("e2e-fallback.apk")
        val installed = packageInfo(signingInfo = signingInfoWith(releaseSig))
        val observedFlags = mutableListOf<Int>()

        val res = ApkIntegrityVerifier.verifyApkForUpgrade(
            apkFile = apk,
            expectedSha256 = sha,
            installedPackageName = testPkg,
            archiveInfoLookup = { path ->
                PackageSigningCompat.packageArchiveInfoForSigning(path) { _, flags ->
                    observedFlags += flags
                    @Suppress("DEPRECATION")
                    if (flags == PackageManager.GET_SIGNATURES) {
                        packageInfo(signingInfo = null, legacySignatures = arrayOf(releaseSig))
                    } else {
                        packageInfo(signingInfo = null, legacySignatures = null)
                    }
                }
            },
            installedInfoLookup = { installed },
        )

        assertTrue("Expected Ok after fallback to GET_SIGNATURES, got $res", res is ApkIntegrityVerifier.VerifyResult.Ok)
        @Suppress("DEPRECATION")
        assertEquals(
            listOf(PackageSigningCompat.ARCHIVE_SIGNING_FLAGS, PackageManager.GET_SIGNATURES),
            observedFlags,
        )
    }
}
