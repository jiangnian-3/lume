package com.lume.app.data.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    @Test
    fun comparesVersionsByNumber() {
        assertTrue(isNewer("0.7.5", "0.7.4"))
        assertTrue(isNewer("0.10.0", "0.9.9"))
        assertTrue(isNewer("v1.0", "0.9.12"))
        assertTrue(isNewer("0.7.4.1", "0.7.4"))
        assertFalse(isNewer("0.7.4", "0.7.4"))
        assertFalse(isNewer("0.7.3", "0.7.4"))
        assertFalse(isNewer("0.7", "0.7.0"))
    }

    @Test
    fun signedManifestSelectsOnlyThisPackageFlavorAndVersion() {
        val bytes = """{"schemaVersion":1,"packageName":"com.lume.app","tag":"v1.29.1","versionName":"1.29.1","versionCode":99,"assets":{"manga":{"name":"lume-v1.29.1-manga.apk","url":"https://github.com/jiangnian-3/lume/releases/download/v1.29.1/lume-v1.29.1-manga.apk","size":1234,"sha256":"${"a".repeat(64)}"}}}""".toByteArray()
        val release = parseSignedUpdateManifest(
            bytes = bytes,
            signatureEnvelope = "test-envelope",
            flavor = "manga",
            tagPrefix = null,
            expectedPackage = "com.lume.app",
            expectedTag = "v1.29.1",
            verify = { payload, signature -> payload.contentEquals(bytes) && signature == "test-envelope" },,
        )
        assertEquals("1.29.1", release?.version)
        assertEquals(99L, release?.versionCode)
        assertEquals(1234L, release?.apkSize)
        assertNull(parseSignedUpdateManifest(bytes, "test-envelope", "full", null, "com.lume.app", "v1.29.1") { _, _ -> true })
        assertNull(parseSignedUpdateManifest(bytes, "test-envelope", "manga", null, "com.other.app", "v1.29.1") { _, _ -> true })
    }

    @Test
    fun signedManifestSelectsTheRequestedFlavorFromTheGeneratedMultiFlavorAssetSet() {
        val bytes = """{"schemaVersion":1,"packageName":"com.lume.app","tag":"v1.29.1","versionName":"1.29.1","versionCode":99,"assets":{"full":{"name":"lume-v1.29.1-full.apk","url":"https://github.com/jiangnian-3/lume/releases/download/v1.29.1/lume-v1.29.1-full.apk","size":300,"sha256":"${"c".repeat(64)}"},"manga":{"name":"lume-v1.29.1-manga.apk","url":"https://github.com/jiangnian-3/lume/releases/download/v1.29.1/lume-v1.29.1-manga.apk","size":200,"sha256":"${"a".repeat(64)}"},"ranobe":{"name":"lume-v1.29.1-ranobe.apk","url":"https://github.com/jiangnian-3/lume/releases/download/v1.29.1/lume-v1.29.1-ranobe.apk","size":100,"sha256":"${"b".repeat(64)}"}}}""".toByteArray()
        val selected = parseSignedUpdateManifest(bytes, "sig", "manga", null, "com.lume.app", "v1.29.1") { _, _ -> true }
        assertEquals("https://github.com/jiangnian-3/lume/releases/download/v1.29.1/lume-v1.29.1-manga.apk", selected?.apkUrl)
        assertEquals(200L, selected?.apkSize)
        assertNull(parseSignedUpdateManifest(bytes, "sig", "debug", null, "com.lume.app", "v1.29.1") { _, _ -> true })
    }

    @Test
    fun signedManifestSupportsSeparateTranslateTagAndRejectsRollbackMetadata() {
        val bytes = """{"schemaVersion":1,"packageName":"com.lume.translate","tag":"translate-v2.0.1","versionName":"2.0.1","versionCode":4,"assets":{"translate":{"name":"lume-translate-v2.0.1.apk","url":"https://github.com/jiangnian-3/lume/releases/download/translate-v2.0.1/lume-translate-v2.0.1.apk","size":40,"sha256":"${"b".repeat(64)}"}}}""".toByteArray()
        val valid = parseSignedUpdateManifest(bytes, "sig", "translate", "translate-v", "com.lume.translate", "translate-v2.0.1") { _, _ -> true }
        assertEquals("2.0.1", valid?.version)
        assertEquals(4L, valid?.versionCode)
        val rollback = bytes.decodeToString().replace("\"versionCode\":4", "\"versionCode\":0").toByteArray()
        assertNull(parseSignedUpdateManifest(rollback, "sig", "translate", "translate-v", "com.lume.translate", "translate-v2.0.1") { _, _ -> true })
        assertNull(parseSignedUpdateManifest(bytes, "sig", "translate", "translate-v", "com.lume.translate", "translate-v2.0.2") { _, _ -> true })
    }

    @Test
    fun readsTagNotesAndApkAsset() {
        val release = parseRelease(
            json(
                """
                {"tag_name":"v0.7.5","body":"Notes","html_url":"https://github.com/x/releases/tag/v0.7.5",
                 "draft":false,"prerelease":false,
                 "assets":[{"name":"checksums.txt","browser_download_url":"https://e/c","size":10},
                           {"name":"lume-v0.7.5.apk","browser_download_url":"https://e/a.apk","size":12345}]}
                """,
            ),
        )!!
        assertEquals("0.7.5", release.version)
        assertEquals("Notes", release.notes)
        assertEquals("https://e/a.apk", release.apkUrl)
        assertEquals(12345L, release.apkSize)
    }

    @Test
    fun finalVersionIsNewerThanItsPreRelease() {
        assertTrue(isNewer("1.0.0", "1.0.0-rc1"))
        assertFalse(isNewer("1.0.0-rc1", "1.0.0"))
        assertFalse(isNewer("1.0.0-rc2", "1.0.0-rc1"))
    }

    @Test
    fun readsAssetDigest() {
        val sha = "a".repeat(64)
        val release = parseRelease(
            json(
                """{"tag_name":"v0.7.10","assets":[{"name":"lume-v0.7.10.apk",
                "browser_download_url":"https://github.com/jiangnian-3/lume/releases/download/v0.7.10/lume-v0.7.10.apk",
                "size":5,"digest":"sha256:$sha"}]}""",
            ),
        )!!
        assertEquals(sha, release.apkSha256)
        assertNull(parseRelease(json("""{"tag_name":"v1","assets":[{"name":"a.apk","digest":"md5:x"}]}"""))!!.apkSha256)
    }

    @Test
    fun downloadsOnlyFromTheRepositoryReleases() {
        assertTrue(isTrustedApkUrl("https://github.com/jiangnian-3/lume/releases/download/v0.7.10/lume-v0.7.10.apk"))
        assertFalse(isTrustedApkUrl("http://github.com/jiangnian-3/lume/releases/download/v0.7.10/a.apk"))
        assertFalse(isTrustedApkUrl("https://github.com/someone/lume/releases/download/v0.7.10/a.apk"))
        assertFalse(isTrustedApkUrl("https://github.com.evil.example/TheMiracleOfKein/lume/releases/download/a.apk"))
        assertFalse(isTrustedApkUrl("not a url"))
    }

    @Test
    fun releaseWithoutApkHasNoDownload() {
        val release = parseRelease(json("""{"tag_name":"v0.8.0","assets":[]}"""))!!
        assertNull(release.apkUrl)
    }

    @Test
    fun skipsPreReleasesAndDrafts() {
        assertNull(parseRelease(json("""{"tag_name":"v0.8.0","prerelease":true}""")))
        assertNull(parseRelease(json("""{"tag_name":"v0.8.0","draft":true}""")))
    }

    @Test
    fun picksTheApkOfThisBuildsFlavor() {
        val names = listOf("lume-v1.0.1-full.apk", "lume-v1.0.1-full.apk.sha256", "lume-v1.0.1-manga.apk", "lume-v1.0.1-manga.apk.sha256")
        assertEquals(0, pickApk(names, "full"))
        assertEquals(2, pickApk(names, "manga"))
        assertEquals(2, pickApk(names, "MANGA"))
    }

    @Test
    fun neverOffersAnotherFlavorsApk() {
        val onlyFull = listOf("lume-v1.0.1-full.apk", "lume-v1.0.1-full.apk.sha256")
        assertNull(pickApk(onlyFull, "manga"))
        assertNull(pickApk(onlyFull, "ranobe"))
        assertNull(pickApk(onlyFull, "translate"))
    }

    @Test
    fun theTranslateAddonIsItsOwnAsset() {
        val names = listOf("lume-v1.7.0-full.apk", "lume-v1.7.0-manga.apk", "lume-v1.7.0-ranobe.apk", "lume-v1.7.0-translate.apk")
        assertEquals(3, pickApk(names, "translate"))
        assertEquals(0, pickApk(names, "full"))
        assertEquals(2, pickApk(names, "ranobe"))
    }

    @Test
    fun picksTheNewestAddonTagByNumber() {
        val refs = listOf(
            "refs/tags/translate-v2.0.0",
            "refs/tags/translate-v2.0.10",
            "refs/tags/translate-v2.0.9",
            "refs/tags/translate-vnext",
            "refs/tags/v1.11.0",
        )
        assertEquals("translate-v2.0.10", newestTag(refs, "translate-v"))
        assertNull(newestTag(listOf("refs/tags/v1.10.0"), "translate-v"))
        assertNull(newestTag(emptyList(), "translate-v"))
    }

    @Test
    fun readsAnAddonReleaseOfItsOwn() {
        val base = "https://github.com/jiangnian-3/lume/releases/download/translate-v2.0.0"
        val release = json(
            """{"tag_name":"translate-v2.0.0","assets":[
            {"name":"lume-translate-v2.0.0.apk.sha256","browser_download_url":"$base/lume-translate-v2.0.0.apk.sha256","size":1},
            {"name":"lume-translate-v2.0.0.apk","browser_download_url":"$base/lume-translate-v2.0.0.apk","size":40}]}""",
        )
        val parsed = parseRelease(release, "translate", "translate-v")!!
        assertEquals("2.0.0", parsed.version)
        assertEquals("$base/lume-translate-v2.0.0.apk", parsed.apkUrl)
        assertTrue(isTrustedApkUrl(parsed.apkUrl!!))
        assertTrue(isNewer(parsed.version, "1.10.0"))
        // A Lume release is never read as an add-on one.
        assertNull(parseRelease(json("""{"tag_name":"v1.11.0","assets":[]}"""), "translate", "translate-v"))
    }

    @Test
    fun aReleaseBeforeFlavorsOffersItsOnlyApk() {
        val legacy = listOf("lume-v0.9.16.apk.sha256", "lume-v0.9.16.apk")
        assertEquals(1, pickApk(legacy, "full"))
        assertEquals(1, pickApk(legacy, "manga"))
        assertNull(pickApk(listOf("notes.txt"), "full"))
    }

    @Test
    fun readsTheFlavoredAssetFromARelease() {
        val base = "https://github.com/jiangnian-3/lume/releases/download/v1.0.1"
        val release = """{"tag_name":"v1.0.1","assets":[
            {"name":"lume-v1.0.1-full.apk","browser_download_url":"$base/lume-v1.0.1-full.apk","size":30},
            {"name":"lume-v1.0.1-manga.apk","browser_download_url":"$base/lume-v1.0.1-manga.apk","size":20}]}"""
        assertEquals("$base/lume-v1.0.1-manga.apk", parseRelease(json(release), "manga")!!.apkUrl)
        assertEquals(30L, parseRelease(json(release), "full")!!.apkSize)
    }

    @Test
    fun flavorComesFromTheEndOfTheName() {
        assertEquals("full", apkFlavor("lume-v1.0.0-full.apk"))
        assertEquals("manga", apkFlavor("lume-v1.0.0-rc1-manga.apk"))
        assertNull(apkFlavor("lume-v1.0.0-rc1.apk"))
        assertNull(apkFlavor("lume-v0.9.16.apk"))
    }

    private fun json(text: String) = Json.parseToJsonElement(text.trimIndent()).jsonObject
}
