package com.malekplay.network

/**
 * Shared network-source clients for the "Network sources" dialog.
 *
 * The dialog used to construct a private WebDavClient, SftpClient and SmbClient
 * on every composition. WebDavClient owns an OkHttpClient with its own
 * connection pool, dispatcher threads and connection eviction timer, so every
 * dialog open leaked a thread pool that was never shut down. Injecting the
 * application-singleton clients also reuses TLS connections and DNS state.
 */
class NetworkSourcesClients(
    val webDav: WebDavClient,
    val sftp: SftpClient,
    val smb: SmbClient
)

/** One-shot accessor so Composables can reuse the singleton network clients. */
fun resolveNetworkSourcesClients(context: android.content.Context): NetworkSourcesClients {
    // Compose previews and plain unit-test contexts have no Hilt application
    // component; fall back to a local instance instead of crashing the screen.
    val application = context.applicationContext
    if (application !is android.app.Application) {
        return NetworkSourcesClients(WebDavClient(), SftpClient(), SmbClient())
    }
    return runCatching {
        dagger.hilt.android.EntryPointAccessors.fromApplication(
            application,
            NetworkSourcesClientsEntryPoint::class.java
        ).networkSourcesClients()
    }.getOrElse { NetworkSourcesClients(WebDavClient(), SftpClient(), SmbClient()) }
}

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface NetworkSourcesClientsEntryPoint {
    fun networkSourcesClients(): NetworkSourcesClients
}
