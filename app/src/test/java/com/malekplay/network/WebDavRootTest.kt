package com.malekplay.network

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import okhttp3.OkHttpClient

class WebDavRootTest {
    @Test fun rootNextcloudOwncloudAndTrailingSlashJoining() {
        assertEquals("https://dav.example/Movies/", webDavCollectionUrl("https://dav.example", "/Movies").toString())
        for (root in listOf("/remote.php/dav/files/user", "/remote.php/webdav")) {
            for (suffix in listOf("", "/")) {
                val endpoint = "https://dav.example$root$suffix"
                assertEquals("https://dav.example$root/", webDavCollectionUrl(endpoint, "/").toString())
                assertEquals("https://dav.example$root/Film%201/", webDavCollectionUrl(endpoint, "Film%201").toString())
                assertEquals("https://dav.example$root/Movies/", webDavCollectionUrl(endpoint, "$root/Movies").toString())
            }
        }
    }

    @Test fun rejectsTraversalBeforeUrlNormalizationAndNeverChangesAuthority() {
        for (path in listOf("../private", "%2e%2e/private", "x%2fy", "x%5cy", "%252e%252e", "https://evil.example/", "//evil.example/private", "/outside")) {
            assertThrows(Exception::class.java) { webDavCollectionUrl("https://dav.example/root/", path) }
        }
        for (endpoint in listOf("http://dav.example/root", "https://u:p@dav.example/root", "https://dav.example/root?q=1", "https://dav.example/root#x", "https://dav.example/a/../root", "https://dav.example/%2e%2e/", "https://dav.example/x%2Fy/")) {
            assertThrows(Exception::class.java) { webDavCollectionUrl(endpoint, "/") }
        }
        // '+' is a literal path character, not the form-encoding space escape.
        assertEquals("/root/a+b", canonicalWebDavHrefPath(webDavCollectionUrl("https://dav.example/root", "a+b").toURI().rawPath))
    }

    @Test fun browsePathKeepsHrefEncodingForSingleDecode() {
        // The browse path must stay percent-encoded: webDavCollectionUrl decodes
        // each segment once. A decoded name containing '%' used to be decoded a
        // second time, breaking files such as "100% done" or "a+b".
        assertEquals(
            "/root/100%25%20done/a%2Bb.mkv",
            webDavBrowsePathFromHref("https://dav.example/root/100%25%20done/a%2Bb.mkv")
        )
        assertEquals("/root/My%20Film", webDavBrowsePathFromHref("https://dav.example/root/My%20Film"))
        val browsePath = webDavBrowsePathFromHref(
            "https://dav.example/root/100%25%20done"
        )!!
        val rebuilt = webDavCollectionUrl("https://dav.example/root", browsePath).toString()
        assertEquals("https://dav.example/root/100%25%20done/", rebuilt)
        assertNull(webDavBrowsePathFromHref("https://dav.example/root/%2e%2e/private"))
        assertNull(webDavBrowsePathFromHref(""))
    }

    @Test fun profileRootRejectsSiblingCollectionsAndPrefixCollisions() {
        val endpoint = webDavProfileEndpoint("dav.example", 443, "/remote.php/dav/files/alice")
        for (path in listOf("/remote.php/dav/files/bob", "/remote.php/dav/files/alice2", "/private")) {
            assertThrows(IllegalArgumentException::class.java) { webDavCollectionUrl(endpoint, path) }
        }
    }

    @Test fun rejectsXxeAndReadsNamespacedDavResponses() {
        val factory = webDavDocumentBuilderFactory()
        val malicious = "<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]><x>&e;</x>"
        assertThrows(Exception::class.java) {
            factory.newDocumentBuilder().parse(ByteArrayInputStream(malicious.toByteArray()))
        }
        val xml = "<d:multistatus xmlns:d='DAV:'><d:response><d:href>/root/a</d:href></d:response></d:multistatus>"
        val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray()))
        assertEquals(1, document.getElementsByTagNameNS("*", "response").length)
    }

    @Test fun redirectsStayDisabledIncludingHttpsDowngrades() {
        val client = WebDavClient()
        val field = WebDavClient::class.java.getDeclaredField("http").apply { isAccessible = true }
        val http = field.get(client) as OkHttpClient
        assertFalse(http.followRedirects)
        assertFalse(http.followSslRedirects)
    }
}
