package com.malekplay.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.HttpUrl.Companion.toHttpUrl

/** WebDAV directory listing. HTTPS is mandatory and platform TLS validation stays enabled. */
class WebDavClient {
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    /** Releases the pooled connections and dispatcher threads owned by this client. */
    fun close() {
        runCatching { http.dispatcher.executorService.shutdown() }
        runCatching { http.connectionPool.evictAll() }
    }

    suspend fun list(
        endpoint: String,
        path: String,
        username: String,
        password: String
    ): List<NetworkEntry> = withContext(Dispatchers.IO) {
        val target = webDavCollectionUrl(endpoint, path)
        val token = okhttp3.Credentials.basic(username, password, StandardCharsets.UTF_8)
        val request = Request.Builder()
            .url(target)
            .header("Depth", "1")
            .header("Authorization", token)
            .method(
                "PROPFIND",
                PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType())
            )
            .build()
        http.newCall(request).execute().use { response ->
            require(response.code == 207 || response.isSuccessful) {
                "فشل WebDAV برمز HTTP ${response.code}; لم يتم اتباع التحويلات لحماية بيانات الدخول"
            }
            val body = response.body ?: error("استجابة WebDAV فارغة")
            val factory = webDavDocumentBuilderFactory()
            val document = body.byteStream().use { factory.newDocumentBuilder().parse(it) }
            val responses = document.getElementsByTagNameNS("*", "response")
            val collectionPath = canonicalWebDavHrefPath(target.toURI().rawPath)
                ?: throw IllegalArgumentException("مسار مجموعة WebDAV غير صالح")
            val targetPort = if (target.port == -1) 443 else target.port
            buildList {
                for (i in 0 until responses.length) {
                    val item = responses.item(i) as? Element ?: continue
                    val href = item.getElementsByTagNameNS("*", "href")
                        .item(0)?.textContent?.trim().orEmpty()
                    if (href.isBlank()) continue
                    val resolved = runCatching { URL(target, href) }.getOrNull() ?: continue
                    val resolvedPort = if (resolved.port == -1) 443 else resolved.port
                    // URI.normalize() does not decode percent-encoded dot segments.
                    val resolvedPath = runCatching {
                        canonicalWebDavHrefPath(resolved.toURI().rawPath)
                    }.getOrNull() ?: continue
                    if (!resolved.protocol.equals("https", true) ||
                        !resolved.host.equals(target.host, true) ||
                        resolvedPort != targetPort ||
                        resolved.userInfo != null ||
                        resolved.query != null ||
                        resolved.ref != null ||
                        !isWithinWebDavCollection(collectionPath, resolvedPath)
                    ) continue
                    val name = item.getElementsByTagNameNS("*", "displayname")
                        .item(0)?.textContent?.trim()?.takeIf { it.isNotBlank() }
                        ?: resolved.path.substringAfterLast('/').ifBlank { "/" }
                    val collection = item.getElementsByTagNameNS("*", "collection").length > 0
                    val size = item.getElementsByTagNameNS("*", "getcontentlength")
                        .item(0)?.textContent?.trim()?.toLongOrNull() ?: 0L
                    if (resolvedPath != collectionPath) {
                        add(NetworkEntry(name, resolved.toExternalForm(), collection, size.coerceAtLeast(0L)))
                    }
                }
            }
        }
    }

    private companion object {
        const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8" ?>
            <d:propfind xmlns:d="DAV:"><d:prop>
            <d:displayname/><d:getcontentlength/><d:resourcetype/><d:getlastmodified/>
            </d:prop></d:propfind>"""
    }
}

/** Validate before HttpUrl normalization, which otherwise removes dot segments. */
internal fun webDavCollectionUrl(endpoint: String, path: String): URL {
    val base = java.net.URI(endpoint)
    require(base.scheme.equals("https", true)) { "يجب استخدام WebDAV عبر HTTPS فقط" }
    require(base.rawUserInfo == null && base.rawQuery == null && base.rawFragment == null) {
        "يجب أن يكون عنوان WebDAV خالياً من بيانات الدخول والاستعلام"
    }
    require(!base.host.isNullOrBlank() && (base.port == -1 || base.port in 1..65535)) {
        "عنوان WebDAV الأساسي غير صالح"
    }
    val root = validateWebDavPath(base.rawPath.orEmpty())
    val requested = validateWebDavPath(path)
    val segments = when {
        requested.isEmpty() -> root
        !path.startsWith('/') -> root + requested
        else -> {
            require(requested.take(root.size) == root) { "المسار خارج جذر WebDAV المحفوظ" }
            requested
        }
    }
    require(segments.size <= 128)
    val builder = endpoint.toHttpUrl().newBuilder().encodedPath("/")
    segments.forEach(builder::addPathSegment)
    // Collections need a trailing slash so relative DAV hrefs resolve beneath them.
    if (segments.isNotEmpty()) builder.addPathSegment("")
    return builder.build().toUrl()
}

internal fun webDavDocumentBuilderFactory(): DocumentBuilderFactory =
    DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        isXIncludeAware = false
        isExpandEntityReferences = false
    }

/** Profile roots are paths, never authorities; credentials remain bounded to this endpoint. */
internal fun webDavProfileEndpoint(host: String, port: Int, rootPath: String): String =
    webDavCollectionUrl(httpsNetworkEndpoint(host, port), rootPath).toExternalForm()

/**
 * Validates and decodes a WebDAV path before it is appended to the trusted HTTPS
 * authority. Returned segments are decoded; callers must encode them as path
 * segments rather than concatenate them into a URL.
 */
internal fun validateWebDavPath(path: String): List<String> {
    require(path.length <= 4096 && '?' !in path && '#' !in path && "://" !in path) {
        "مسار WebDAV غير صالح أو طويل جداً"
    }
    require(path.none { it.isISOControl() || it.code == 92 }) {
        "مسار WebDAV يحتوي على محارف غير مسموحة"
    }
    val rawSegments = path.split('/').filter { it.isNotEmpty() }
    require(rawSegments.size <= 128) { "مسار WebDAV يحتوي على مكونات كثيرة جداً" }
    return rawSegments.map { raw ->
        val decoded = try {
            URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("ترميز مسار WebDAV غير صالح", error)
        }
        require(
            decoded.isNotEmpty() &&
                decoded.length <= 255 &&
                decoded != "." &&
                decoded != ".." &&
                '/' !in decoded &&
                decoded.none { it.code == 92 } &&
                decoded.none { it.isISOControl() } &&
                !Regex("%[0-9a-fA-F]{2}").containsMatchIn(decoded)
        ) { "مسار WebDAV يحتوي على مكوّن غير آمن" }
        decoded
    }
}

/**
 * Canonicalizes encoded href paths before collection-boundary checks.
 * Encoded separators, traversal segments and double-encoded escapes are rejected.
 */
internal fun canonicalWebDavHrefPath(rawPath: String): String? = runCatching {
    require(rawPath.startsWith("/") && rawPath.length <= 12_288)
    val rawSegments = rawPath.split('/').filter { it.isNotEmpty() }
    require(rawSegments.size <= 128)
    val decoded = rawSegments.map { raw ->
        val segment = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        require(
            segment.isNotEmpty() && segment.length <= 255 &&
                segment != "." && segment != ".." &&
                '/' !in segment && '\\' !in segment &&
                segment.none { it.isISOControl() } &&
                !Regex("%[0-9a-fA-F]{2}").containsMatchIn(segment)
        )
        segment
    }
    val canonical = "/" + decoded.joinToString("/")
    require(canonical.length <= 4096)
    canonical
}.getOrNull()

/**
 * Converts a WebDAV href (absolute URL or encoded path) into the encoded browse
 * path that [webDavCollectionUrl] expects. The path stays percent-encoded on
 * purpose: browse paths are decoded exactly once by [validateWebDavPath].
 * Uri.parse(...).path used to unescape here as well, so a name containing a
 * literal percent sign was decoded twice and could no longer be opened.
 * Returns null when the href fails the collection-boundary policy checks.
 */
/**
 * Extracts the encoded path of an absolute URL that [WebDavClient.list] already
 * validated (same HTTPS authority as the profile, no user info/query/fragment).
 * Unlike the former `URL(...).path` call this never decodes the path, so names
 * containing literal percent escapes survive the single decode in
 * [validateWebDavPath] and the profile-root prefix check in [webDavCollectionUrl].
 */
internal fun webDavPathFromAbsoluteUrl(url: URL): String? {
    val raw = runCatching { url.toURI().rawPath }.getOrNull()
    if (raw.isNullOrEmpty()) return null
    val path = if (raw.startsWith('/')) raw else "/$raw"
    return path.takeIf { canonicalWebDavHrefPath(it) != null }
}

internal fun webDavBrowsePathFromHref(href: String): String? {
    val trimmed = href.trim()
    if (trimmed.isEmpty()) return null
    val rawPath = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
        runCatching { URL(trimmed).toURI().rawPath }.getOrNull()
    } else {
        trimmed
    }
    if (rawPath.isNullOrEmpty()) return null
    val normalized = if (rawPath.startsWith('/')) rawPath else "/$rawPath"
    return normalized.takeIf { canonicalWebDavHrefPath(it) != null }
}

private fun isWithinWebDavCollection(collectionPath: String, candidatePath: String): Boolean {
    val root = collectionPath.trimEnd('/').ifBlank { "/" }
    return if (root == "/") candidatePath.startsWith("/")
    else candidatePath == root || candidatePath.startsWith("$root/")
}
