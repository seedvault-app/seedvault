/*
 * SPDX-FileCopyrightText: 2023 The Calyx Institute
 * SPDX-License-Identifier: Apache-2.0
 */

package com.stevesoltys.seedvault.e2e

import android.content.pm.PackageInfo
import android.os.ParcelFileDescriptor
import androidx.test.uiautomator.Until
import com.stevesoltys.seedvault.NO_DATA_END_SENTINEL
import com.stevesoltys.seedvault.e2e.io.BackupDataInputIntercept
import com.stevesoltys.seedvault.e2e.screen.impl.BackupScreen
import com.stevesoltys.seedvault.transport.backup.FullBackup
import com.stevesoltys.seedvault.transport.backup.InputFactory
import com.stevesoltys.seedvault.transport.backup.KVBackup
import com.stevesoltys.seedvault.ui.notification.BackupNotificationManager
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.calyxos.seedvault.core.toHexString
import org.koin.core.component.get
import java.io.FilterInputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.fail

internal interface LargeBackupTestBase : LargeTestBase {

    companion object {
        private const val BACKUP_TIMEOUT = 360 * 1000L
    }

    val spyBackupNotificationManager: BackupNotificationManager get() = get()

    val spyFullBackup: FullBackup get() = get()

    val spyKVBackup: KVBackup get() = get()

    val spyInputFactory: InputFactory get() = get()

    fun launchBackupActivity() {
        runCommand("am start -n ${targetContext.packageName}/.settings.SettingsActivity")
        waitUntilIdle()
    }

    fun startBackup() {
        BackupScreen {
            if (!backupManager.isBackupEnabled) {
                backupSwitch.click()
                waitUntilIdle()

                BackupScreen {
                    device.wait(Until.hasObject(initializingText), 10000)
                    device.wait(Until.gone(initializingText), 120000)
                }
            }

            backupMenu.clickAndWaitForNewWindow()
            waitUntilIdle()

            backupNowButton.clickAndWaitForNewWindow()
            waitUntilIdle()

            backupStatusButton.clickAndWaitForNewWindow()
            waitUntilIdle()
        }
    }

    fun performBackup(): SeedvaultLargeTestResult {
        val backupResult = SeedvaultLargeTestResult(
            full = mutableMapOf(),
            kv = mutableMapOf(),
            userApps = packageService.userApps,
        )

        val completed = spyOnBackup(backupResult)
        startBackup()
        waitForBackupResult(completed)

        return backupResult.copy(
            backupResults = backupResult.allUserApps().associate {
                it.packageName to spyMetadataManager.getPackageMetadata(it.packageName)
            }.toMutableMap()
        )
    }

    private fun waitForBackupResult(completed: AtomicBoolean) {
        runBlocking {
            withTimeout(BACKUP_TIMEOUT) {
                while (!completed.get()) {
                    delay(100)
                }
            }
        }
    }

    private fun spyOnBackup(backupResult: SeedvaultLargeTestResult): AtomicBoolean {
        clearMocks(spyInputFactory, spyKVBackup, spyFullBackup)
        spyOnFullBackupData(backupResult)
        spyOnKVBackupData(backupResult)

        return spyOnBackupCompletion()
    }

    private fun spyOnKVBackupData(backupResult: SeedvaultLargeTestResult) {
        var data = mutableMapOf<String, ByteArray>()

        coEvery {
            spyKVBackup.performBackup(any(), any(), any())
        } answers {
            val pkg = firstArg<PackageInfo>().packageName
            val result = callOriginal()
            if (pkg != NO_DATA_END_SENTINEL) {
                val oldMap = HashMap<String, String>()
                backupResult.kv[pkg]?.forEach { (key, value) ->
                    if (!data.containsKey(key)) oldMap[key] = value
                }
                backupResult.kv[pkg] = data
                    .mapValues { entry -> entry.value.sha256() }
                    .toMutableMap()
                    .apply {
                        putAll(oldMap)
                    }
            }
            data = mutableMapOf()
            result
        }

        every {
            spyInputFactory.getBackupDataInput(any())
        } answers {
            val fd = firstArg<ParcelFileDescriptor>().fileDescriptor

            BackupDataInputIntercept(fd) { key, value ->
                data[key] = value
            }
        }
    }

    private fun spyOnFullBackupData(backupResult: SeedvaultLargeTestResult) {
        var packageName: String? = null

        coEvery {
            spyFullBackup.performFullBackup(any(), any(), any())
        } answers {
            packageName = firstArg<PackageInfo>().packageName
            callOriginal()
        }

        every {
            spyInputFactory.getInputStream(any())
        } answers {
            val digest = MessageDigest.getInstance("SHA-256")
            val tracking = DigestInputStream(callOriginal(), digest)
            object : FilterInputStream(tracking) {
                override fun close() {
                    packageName?.let { pkg ->
                        backupResult.full[pkg] = digest.digest().toHexString()
                        packageName = null
                    }
                    super.close()
                }
            }
        }
    }

    private fun spyOnBackupCompletion(): AtomicBoolean {
        val completed = AtomicBoolean(false)

        clearMocks(spyBackupNotificationManager)

        every {
            spyBackupNotificationManager.onBackupSuccess(any(), any(), any())
        } answers {
            callOriginal()
            completed.set(true)
        }
        every {
            spyBackupNotificationManager.onBackupError()
        } answers {
            callOriginal()
            completed.set(true)
            fail("Backup failed.")
        }

        return completed
    }
}
