package com.elpollodiablo.hotspotapp

import android.content.Context
import android.content.pm.PackageManager
import android.net.TetheringManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Starts/stops the real (internet-sharing) Wi-Fi tethering through Shizuku.
 *
 * The tethering APIs require TETHER_PRIVILEGED, which normal apps don't have, but the
 * shell user (com.android.shell, uid 2000) does. Shizuku forwards binder transactions to
 * its server process running as shell, so wrapping the "tethering" service binder in a
 * ShizukuBinderWrapper makes TetheringManager.startTethering succeed without root.
 */
object ShizukuTether {
    private const val TAG = "ShizukuTether"

    fun binderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (e: Exception) {
        false
    }

    fun permissionGranted(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        false
    }

    fun status(): String {
        val binder = binderAlive()
        val perm = permissionGranted()
        return when {
            !binder -> "not running"
            !perm -> "needs permission"
            else -> "ready"
        }
    }

    private fun tetheringManagerAsShell(context: Context): TetheringManager? {
        if (Build.VERSION.SDK_INT < 33) return null
        val tm = context.getSystemService(TetheringManager::class.java) ?: return null
        swapConnector(tm)?.let { return it }
        return buildManager(context)
    }

    private fun swapConnector(tm: TetheringManager): TetheringManager? {
        return try {
            val connectorField = TetheringManager::class.java.declaredFields.firstOrNull {
                it.type.name.contains("ITetheringConnector")
            } ?: return null
            connectorField.isAccessible = true
            val connector = connectorField.get(tm) ?: return null
            val raw = runCatching {
                connector.javaClass.getMethod("asBinder").invoke(connector) as IBinder
            }.getOrNull() ?: return null
            val proxy = wrapConnector(raw) ?: return null
            connectorField.set(tm, proxy)
            tm
        } catch (e: Exception) {
            Log.w(TAG, "connector swap failed", e)
            null
        }
    }

    private fun buildManager(context: Context): TetheringManager? {
        return try {
            val raw = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "tethering") as? IBinder ?: return null
            val connector = wrapConnector(raw) ?: return null
            val tmClass = Class.forName("android.net.TetheringManager")
            val ctor = tmClass.declaredConstructors.firstOrNull {
                it.parameterCount == 2 && it.parameterTypes[0] == Context::class.java
            } ?: return null
            ctor.isAccessible = true
            ctor.newInstance(context, connector) as? TetheringManager
        } catch (e: Exception) {
            Log.w(TAG, "building tethering manager failed", e)
            null
        }
    }

    private fun wrapConnector(raw: IBinder): Any? {
        return try {
            val wrapped = ShizukuBinderWrapper(raw)
            Class.forName("android.net.ITetheringConnector\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, wrapped)
        } catch (e: Exception) {
            Log.w(TAG, "wrapping tethering binder failed", e)
            null
        }
    }

    /** Returns null on success, an error message otherwise. Blocks up to [timeoutMs] for the result. */
    fun startWifiTether(context: Context, timeoutMs: Long = 8000): String? {
        if (Build.VERSION.SDK_INT < 33) return "needs API 33+"
        if (!binderAlive()) return "shizuku not running"
        if (!permissionGranted()) return "shizuku permission not granted"
        val tm = try {
            tetheringManagerAsShell(context)
        } catch (e: Exception) {
            Log.w(TAG, "wrapping tethering service failed", e)
            null
        } ?: return "cannot access tethering service as shell"
        val latch = CountDownLatch(1)
        var result = -1
        val callback = object : TetheringManager.StartTetheringCallback {
            override fun onTetheringStarted() {
                result = 0
                latch.countDown()
            }

            override fun onTetheringFailed(error: Int) {
                result = error
                latch.countDown()
            }
        }
        val request = TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI)
            .build()
        val executor = Executor { command -> Handler(Looper.getMainLooper()).post(command) }
        return try {
            tm.startTethering(request, executor, callback)
            val completed = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            when {
                !completed -> "tethering start timed out"
                result == 0 -> {
                    Prefs.setTetherOwned(context, true)
                    null
                }
                else -> "tethering failed (code $result)"
            }
        } catch (e: Exception) {
            Log.w(TAG, "startTethering failed", e)
            e.message ?: e.javaClass.simpleName
        }
    }

    fun stopWifiTether(context: Context) {
        if (!Prefs.tetherOwned(context)) return
        val tm = try {
            tetheringManagerAsShell(context)
        } catch (e: Exception) {
            Log.w(TAG, "wrapping tethering service failed", e)
            null
        } ?: return
        try {
            val request = TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_WIFI).build()
            val executor = Executor { command -> Handler(Looper.getMainLooper()).post(command) }
            for (method in TetheringManager::class.java.methods.filter { it.name == "stopTethering" }) {
                val args = method.parameterTypes.map { type ->
                    when {
                        type == TetheringManager.TetheringRequest::class.java -> request
                        type == Executor::class.java -> executor
                        type.isInterface -> java.lang.reflect.Proxy.newProxyInstance(
                            type.classLoader, arrayOf(type)
                        ) { _, _, _ -> null }
                        else -> null
                    }
                }.toTypedArray()
                try {
                    method.invoke(tm, *args)
                    Prefs.setTetherOwned(context, false)
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "stopTethering variant ${method.parameterTypes.joinToString(",") { it.simpleName }} failed", e)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "stopTethering failed", e)
        }
    }
}
