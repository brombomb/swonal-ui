package com.swonal.kiosk.util

import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.net.InetAddress

/** True where `/bin/sh` exists and is executable: a POSIX host (not Windows), which the real-shell tests need. */
internal fun hasPosixSh(): Boolean = File("/bin/sh").canExecute()

/**
 * Needs [condition], a host capability such as a POSIX `/bin/sh`, for the rest of the test. Where it is
 * missing (a Windows dev machine) the test is skipped with [what] as the reason; on CI (`CI=true`, Linux)
 * it fails instead, so CI always runs these tests and never skips them. Same rule as DaemonEndpointTest's.
 */
internal fun requireHostCapability(condition: Boolean, what: String) {
    if (System.getenv("CI") == "true") assertTrue(condition, "CI must run this test: $what") else assumeTrue(condition, what)
}

/**
 * [MockWebServer.url] with the host as the literal loopback address the server listens on (it binds to
 * `localhost`'s address). The plain `url()` names it by reverse lookup, which a hosts file entry such as
 * `127.0.0.1 view-localhost` turns into a public-looking name that the kiosk's local-host checks refuse.
 */
internal fun MockWebServer.loopbackUrl(path: String): HttpUrl =
    url(path).newBuilder().host(InetAddress.getByName("localhost").hostAddress).build()
