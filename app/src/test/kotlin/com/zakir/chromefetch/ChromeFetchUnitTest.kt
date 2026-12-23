package com.zakir.chromefetch

import com.zakir.chromefetch.config.DownloaderRouter
import com.zakir.chromefetch.config.FetchConfig
import com.zakir.chromefetch.download.ChromeHeaderStore
import com.zakir.chromefetch.download.PublicDownloads
import com.zakir.chromefetch.download.formatEta
import com.zakir.chromefetch.hook.r8Rank
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChromeFetchUnitTest {

  @Test
  fun targetPackageParsingRoundTrips() {
    val target = FetchConfig.targetForPackage("cc.nanio.tug")
    assertEquals("pkg:cc.nanio.tug", target)
    assertEquals("cc.nanio.tug", FetchConfig.packageFromTarget(target))
    assertNull(FetchConfig.packageFromTarget(FetchConfig.TARGET_BUILTIN))
  }

  @Test
  fun r8RankOrdersObfuscatedNamesBeforePlainNames() {
    assertTrue(r8Rank("a") < r8Rank("b"))
    assertTrue(r8Rank("Z") < r8Rank("a0"))
    assertTrue(r8Rank("cancelDownload") == Int.MAX_VALUE)
  }

  @Test
  fun cookieScopePreventsThirdPartyLeakage() {
    assertTrue(ChromeHeaderStore.shouldAttachCookie("example.com", "example.com"))
    assertTrue(ChromeHeaderStore.shouldAttachCookie("example.com", "cdn.example.com"))
    assertFalse(ChromeHeaderStore.shouldAttachCookie("example.com", "evil-example.com"))
    assertFalse(ChromeHeaderStore.shouldAttachCookie("example.com", "other.org"))
  }

  @Test
  fun splitNamePreservesExtensions() {
    assertEquals("archive" to "tar.gz".substringAfter('.'), PublicDownloads.splitName("archive.gz"))
    assertEquals("archive.tar" to "gz", PublicDownloads.splitName("archive.tar.gz"))
    assertEquals("README" to "", PublicDownloads.splitName("README"))
    assertEquals("1m 05s", formatEta(65))
    assertEquals("application/pdf", PublicDownloads.resolveMime("doc.pdf", "application/octet-stream"))
  }

  @Test
  fun parsePackageSetTrimsAndDeduplicates() {
    val parsed = FetchConfig.parsePackageSet(" com.foo.app , , com.bar.app , com.foo.app ")
    assertEquals(setOf("com.foo.app", "com.bar.app"), parsed)
  }

  @Test
  fun mdmPackageAndMimeResolutionWork() {
    assertTrue(DownloaderRouter.isMdmPackage("com.misterdownloadmanager.android"))
    assertTrue(DownloaderRouter.isMdmPackage("com.misterdownloadmanager.android.debug"))
    assertFalse(DownloaderRouter.isMdmPackage("com.dv.adm"))
    assertEquals("*/*", DownloaderRouter.resolveMdmMimeType(""))
    assertEquals("*/*", DownloaderRouter.resolveMdmMimeType("   "))
    assertEquals("*/*", DownloaderRouter.resolveMdmMimeType("*/*"))
    assertEquals("application/zip", DownloaderRouter.resolveMdmMimeType(" application/zip "))
  }
}
