/*
 * SPDX-FileCopyrightText: 2024 The Calyx Institute
 * SPDX-License-Identifier: Apache-2.0
 */

package org.calyxos.seedvault.core.backends

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import androidx.annotation.WorkerThread
import at.bitfire.dav4jvm.ktor.exception.HttpException
import java.io.IOException

public abstract class BackendProperties<T> {
    public abstract val config: T
    public abstract val name: String
    public abstract val isUsb: Boolean
    public abstract val requiresNetwork: Boolean

    @WorkerThread
    public abstract fun isUnavailableUsb(context: Context): Boolean

    /**
     * Returns true if this is storage that requires network access,
     * but it isn't available right now.
     */
    public fun isUnavailableNetwork(context: Context, allowMetered: Boolean): Boolean {
        return requiresNetwork && !hasUnmeteredInternet(context, allowMetered)
    }

    /**
     * Returns true if this is storage that requires network access,
     * but there is no network with internet access that we could use,
     * e.g. because of airplane mode or because a VPN or firewall is blocking us.
     *
     * Being on a metered network does not count as offline.
     * Use [isUnavailableNetwork] to check for that as well.
     */
    public fun isOffline(context: Context): Boolean {
        return requiresNetwork && !hasInternet(context)
    }

    private fun hasUnmeteredInternet(context: Context, allowMetered: Boolean): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return hasInternet(context) && (allowMetered || !cm.isActiveNetworkMetered)
    }

    private fun hasInternet(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val capabilities = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return capabilities.hasCapability(NET_CAPABILITY_INTERNET)
    }
}

public fun Exception.isOutOfSpace(): Boolean {
    return when (this) {
        is IOException -> message?.contains("No space left on device") == true ||
            (cause as? HttpException)?.statusCode == 507

        is HttpException -> statusCode == 507

        else -> false
    }
}
