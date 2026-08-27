package tdg.oculuswirelessadb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Re-arms wireless ADB after a reboot, so the headset never needs a USB cable
 * just to become reachable again.
 *
 * Horizon OS has no autostart mechanism for sideloaded apps — no kiosk setting,
 * no launch-on-boot option — so the app has to arrange this itself.
 *
 * The essential step is writing adb_wifi_enabled, which is instant and needs no
 * network. Only an app holding WRITE_SECURE_SETTINGS can make that stick; the
 * same write from the adb shell user is reverted by the framework.
 *
 * Wi-Fi is usually not associated yet at BOOT_COMPLETED, and the framework
 * turns the setting back off if it cannot bring the service up, so this retries
 * for a while rather than assuming one write is enough.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "OculusWirelessADB"

        // Roughly a minute of patience, which comfortably covers Wi-Fi
        // association on a cold boot.
        private const val MAX_ATTEMPTS = 30
        private const val RETRY_DELAY_MS = 2_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) {
            return
        }

        // goAsync keeps the broadcast alive past onReceive; the work itself runs
        // off the main thread.
        val pending = goAsync()
        val appContext = context.applicationContext

        CoroutineScope(Dispatchers.IO).launch {
            try {
                enableWirelessAdb(appContext)
            } catch (e: Exception) {
                Log.e(TAG, "boot activation failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun enableWirelessAdb(context: Context) {
        // Opt-in only. Leaving ADB reachable over the network after every boot
        // widens the attack surface, so it stays off unless asked for.
        val prefs = context.getSharedPreferences("MainActivity", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("start_on_boot", false)) {
            Log.i(TAG, "start-on-boot is disabled; nothing to do")
            return
        }

        var enabled = false

        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
            } catch (e: Exception) {
                Log.e(TAG, "cannot write adb_wifi_enabled (permission not granted?)", e)
                return
            }

            Thread.sleep(RETRY_DELAY_MS)

            // Read back rather than trust the write: the framework silently
            // reverts this to 0 when it cannot start the service yet.
            val readBack = try {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled")
            } catch (e: Exception) {
                0
            }

            if (readBack == 1) {
                Log.i(TAG, "wireless ADB enabled on attempt $attempt")
                enabled = true
                break
            }
            Log.i(TAG, "adb_wifi_enabled reverted, retrying ($attempt/$MAX_ATTEMPTS)")
        }

        if (!enabled) {
            Log.e(TAG, "gave up enabling wireless ADB after $MAX_ATTEMPTS attempts")
            return
        }

        // Optional extra: pin the connection to the fixed port 5555 so a client
        // does not have to rediscover the randomised TLS port every boot. Purely
        // a convenience — failure here still leaves wireless ADB usable via mDNS.
        val wantTcpip = prefs.getBoolean("tcpip_mode", false)

        if (wantTcpip) {
            try {
                enableTcpipMode(context)
            } catch (e: Exception) {
                Log.e(TAG, "tcpip mode activation failed (mDNS discovery is still available)", e)
            }
        }
    }

    private fun enableTcpipMode(context: Context) {
        val adbPath = "${context.applicationInfo.nativeLibraryDir}/libadb.so"

        if (runCommand("$adbPath connect 127.0.0.1:5555")?.contains("connected") == true) {
            Log.i(TAG, "tcpip mode already active on 5555")
            return
        }

        val discovered = runBlocking { JmDNSAdbDiscovery(context).discoverLocalAdbService() }
        if (discovered == null) {
            Log.e(TAG, "could not discover the local ADB service over mDNS")
            return
        }

        val (host, port) = discovered
        if (runCommand("$adbPath connect $host:$port")?.contains("connected") != true) {
            Log.e(TAG, "embedded client could not connect to $host:$port")
            return
        }

        val result = runCommand("$adbPath -s $host:$port tcpip 5555")
        Log.i(TAG, "tcpip 5555 -> $result")
    }

    private fun runCommand(command: String): String? {
        return try {
            val parts = command.split(" ")
            val process = ProcessBuilder(*parts.toTypedArray())
                .redirectOutput(ProcessBuilder.Redirect.PIPE)
                .redirectError(ProcessBuilder.Redirect.PIPE)
                .start()
            process.waitFor()
            process.inputStream.bufferedReader().readText()
        } catch (e: Exception) {
            Log.e(TAG, "command failed: $command", e)
            null
        }
    }
}
