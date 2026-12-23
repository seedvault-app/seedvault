/*
 * SPDX-FileCopyrightText: 2026 The Calyx Institute
 * SPDX-License-Identifier: Apache-2.0
 */

package org.calyxos.seedvault.core.backends

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import io.mockk.every
import io.mockk.mockk
import org.calyxos.seedvault.core.backends.saf.SafProperties
import org.calyxos.seedvault.core.backends.webdav.WebDavConfig
import org.calyxos.seedvault.core.backends.webdav.WebDavProperties
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class BackendPropertiesTest {

    private val context: Context = mockk()
    private val connectivityManager: ConnectivityManager = mockk()
    private val network: Network = mockk()

    private val webDavProperties = WebDavProperties(
        config = WebDavConfig("https://example.org", "user", "pass"),
        name = "WebDAV",
    )
    private val safProperties = SafProperties(
        config = mockk(),
        name = "Internal storage",
        isUsb = false,
        requiresNetwork = false,
        rootId = null,
    )

    init {
        every {
            context.getSystemService(ConnectivityManager::class.java)
        } returns connectivityManager
    }

    @Test
    fun `no active network is offline, even if metered networks are allowed`() {
        expectNoNetwork()

        assertTrue(webDavProperties.isOffline(context))
        assertTrue(webDavProperties.isUnavailableNetwork(context, allowMetered = false))
        assertTrue(webDavProperties.isUnavailableNetwork(context, allowMetered = true))
    }

    @Test
    fun `network without internet is offline`() {
        expectNetwork(hasInternet = false, isMetered = false)

        assertTrue(webDavProperties.isOffline(context))
        assertTrue(webDavProperties.isUnavailableNetwork(context, allowMetered = false))
        assertTrue(webDavProperties.isUnavailableNetwork(context, allowMetered = true))
    }

    @Test
    fun `metered network is not offline, but only available if metered is allowed`() {
        expectNetwork(hasInternet = true, isMetered = true)

        assertFalse(webDavProperties.isOffline(context))
        assertTrue(webDavProperties.isUnavailableNetwork(context, allowMetered = false))
        assertFalse(webDavProperties.isUnavailableNetwork(context, allowMetered = true))
    }

    @Test
    fun `unmetered network is available`() {
        expectNetwork(hasInternet = true, isMetered = false)

        assertFalse(webDavProperties.isOffline(context))
        assertFalse(webDavProperties.isUnavailableNetwork(context, allowMetered = false))
        assertFalse(webDavProperties.isUnavailableNetwork(context, allowMetered = true))
    }

    @Test
    fun `storage that does not require network is never offline`() {
        expectNoNetwork()

        assertFalse(safProperties.isOffline(context))
        assertFalse(safProperties.isUnavailableNetwork(context, allowMetered = false))
    }

    private fun expectNoNetwork() {
        every { connectivityManager.activeNetwork } returns null
        every { connectivityManager.getNetworkCapabilities(null) } returns null
        // the system considers having no network as metered
        every { connectivityManager.isActiveNetworkMetered } returns true
    }

    private fun expectNetwork(hasInternet: Boolean, isMetered: Boolean) {
        val capabilities: NetworkCapabilities = mockk()
        every { capabilities.hasCapability(NET_CAPABILITY_INTERNET) } returns hasInternet
        every { connectivityManager.activeNetwork } returns network
        every { connectivityManager.getNetworkCapabilities(network) } returns capabilities
        every { connectivityManager.isActiveNetworkMetered } returns isMetered
    }
}
