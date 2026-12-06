package com.google.android.helper.services

import com.google.android.helper.services.config.AutoLogger
import com.google.android.helper.services.config.ModConfig
import com.google.android.helper.services.render.EspOverlayView

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

object NativeEngine {
    init {
        System.loadLibrary("helper_services")
    }

    const val NUM_SLOTS = 4
    const val MAX_ENEMIES = 48
    const val HEADER_SIZE = 172
    const val ENEMY_STRIDE = 80

    private val targetPackages = arrayOf(
        "com.dts.freefiremax",
        "com.garena.game.ffi"
    )

    @JvmStatic external fun nativeInitShm(shmPath: String): Boolean
    @JvmStatic external fun nativeTestKpm(): Int
    @JvmStatic external fun nativeIsServiceAlive(): Boolean
    @JvmStatic external fun nativeIsDaemonAlive(): Boolean
    @JvmStatic external fun nativeGetServicePid(): Int
    @JvmStatic external fun nativeGetPid(pkg: String): Int
    @JvmStatic external fun nativeReadInt(pid: Int, addr: Long): Int
    @JvmStatic external fun nativeReadLong(pid: Int, addr: Long): Long
    @JvmStatic external fun nativeInit(espOverlayView: EspOverlayView): Boolean
    @JvmStatic external fun nativeShutdown()
    @JvmStatic external fun nativeSetTarget(pid: Int, il2cppBase: Long)
    @JvmStatic external fun nativeGetSlotBuffer(slot: Int): ByteBuffer?
    @JvmStatic external fun nativeGetVmBuffer(slot: Int): ByteBuffer?
    @JvmStatic external fun nativeGetActiveSlot(): Int
    @JvmStatic external fun nativeGetActiveVmSlot(): Int
    @JvmStatic external fun nativeSetScreenSize(w: Int, h: Int)
    @JvmStatic external fun nativeSetConfig(
        espActive: Boolean,
        needHp: Boolean,
        needKnocked: Boolean,
        needName: Boolean,
        aimEnabled: Boolean,
        aimSafeMode: Boolean,
        aimFov: Float,
        aimSmooth: Float,
        aimTrigger: Int,
        aimBone: Int,
        aimIgnoreKnocked: Boolean,
        aimIgnoreBots: Boolean,
        aimMaxDist: Float
    )
    @JvmStatic external fun nativeMarkServiceAlive(alive: Boolean, pid: Int)
    @JvmStatic external fun nativePublishFrame(data: ByteArray, len: Int)

    private val slotBuffers = arrayOfNulls<ByteBuffer>(NUM_SLOTS)
    private val vmBuffers = arrayOfNulls<ByteBuffer>(NUM_SLOTS)

    @Volatile private var watcherRunning = false
    private var watcherThread: Thread? = null
    private var streamThread: Thread? = null
    private var espViewRef: EspOverlayView? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var shizukuProc: ShizukuRemoteProcess? = null
    @Volatile private var activePkg: String = ""
    @Volatile private var activePid: Int = -1
    @Volatile private var screenW: Int = 0
    @Volatile private var screenH: Int = 0

    fun initShm(context: Context) {
        appContext = context.applicationContext
        val googleDir = File(context.filesDir, "google")
        if (!googleDir.exists()) googleDir.mkdirs()
        val shmFile = File(googleDir, "google")
        nativeInitShm(shmFile.absolutePath)
    }

    fun isShizukuBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun hasShizukuPermission(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun requestShizukuPermission(requestCode: Int = 1003): Boolean = try {
        if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(requestCode)
            true
        } else {
            false
        }
    } catch (_: Throwable) {
        false
    }

    private fun isShizukuReady(): Boolean = hasShizukuPermission()

    fun requestRootAccess(): Boolean = isShizukuReady()

    fun ensureServiceRunning(context: Context): Boolean {
        appContext = context.applicationContext
        initShm(context)
        return isShizukuReady()
    }

    fun ensureDaemonRunning(context: Context): Boolean = ensureServiceRunning(context)

    fun start(context: Context, espView: EspOverlayView): Boolean {
        val ready = ensureServiceRunning(context)
        if (!ready) {
            ModConfig.suDenied = true
            return false
        }
        ModConfig.suDenied = false
        start(espView)
        return true
    }

    fun start(espView: EspOverlayView) {
        espViewRef = espView
        for (i in 0 until NUM_SLOTS) {
            slotBuffers[i] = nativeGetSlotBuffer(i)?.order(ByteOrder.LITTLE_ENDIAN)
            vmBuffers[i] = nativeGetVmBuffer(i)?.order(ByteOrder.LITTLE_ENDIAN)
        }
        if (espView.width > 0 && espView.height > 0) {
            screenW = espView.width
            screenH = espView.height
            nativeSetScreenSize(screenW, screenH)
        }
        syncConfig()
        nativeInit(espView)
        startTargetWatcher()
    }

    fun stop() {
        watcherRunning = false
        watcherThread?.interrupt()
        watcherThread = null
        destroyShizukuProcess()
        nativeShutdown()
    }

    private fun destroyShizukuProcess() {
        try { shizukuProc?.destroy() } catch (_: Throwable) {}
        shizukuProc = null
        streamThread?.interrupt()
        streamThread = null
        activePid = -1
        activePkg = ""
        nativeMarkServiceAlive(false, 0)
    }

    fun syncConfig() {
        val espActive = ModConfig.espBox || ModConfig.espLine || ModConfig.espHealth ||
                ModConfig.espDistance || ModConfig.espName || ModConfig.espCount
        val needHp = ModConfig.espHealth || ModConfig.aimEnabled
        val needKnk = ModConfig.espBox || ModConfig.aimEnabled
        val needName = ModConfig.espName

        nativeSetConfig(
            espActive,
            needHp,
            needKnk,
            needName,
            ModConfig.aimEnabled,
            ModConfig.aimSafeMode,
            ModConfig.aimFov,
            ModConfig.aimSmooth,
            ModConfig.aimTrigger,
            ModConfig.aimBone,
            ModConfig.aimIgnoreKnocked,
            ModConfig.aimIgnoreBots,
            ModConfig.aimMaxDist
        )
        sendStdioConfig(espActive, needHp, needKnk, needName)
    }

    private fun sendStdioConfig(espActive: Boolean, needHp: Boolean, needKnk: Boolean, needName: Boolean) {
        val proc = shizukuProc ?: return
        val w = espViewRef?.width?.takeIf { it > 0 } ?: screenW
        val h = espViewRef?.height?.takeIf { it > 0 } ?: screenH
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0x4E504D43) // 'NPMC'
        bb.put(if (espActive) 1.toByte() else 0.toByte())
        bb.put(if (needHp) 1.toByte() else 0.toByte())
        bb.put(if (needKnk) 1.toByte() else 0.toByte())
        bb.put(if (needName) 1.toByte() else 0.toByte())
        bb.put(if (ModConfig.aimEnabled) 1.toByte() else 0.toByte())
        bb.put(if (ModConfig.aimSafeMode) 1.toByte() else 0.toByte())
        bb.put(if (ModConfig.aimIgnoreKnocked) 1.toByte() else 0.toByte())
        bb.put(if (ModConfig.aimIgnoreBots) 1.toByte() else 0.toByte())
        bb.putInt(ModConfig.aimTrigger)
        bb.putInt(ModConfig.aimBone)
        bb.putInt(w)
        bb.putInt(h)
        bb.putFloat(ModConfig.aimFov)
        bb.putFloat(ModConfig.aimSmooth)
        bb.putFloat(ModConfig.aimMaxDist)
        bb.putInt(activePid)
        try {
            synchronized(proc) {
                proc.outputStream.write(bb.array())
                proc.outputStream.flush()
            }
        } catch (_: Throwable) {
        }
    }

    fun getActiveFrameBuffer(): ByteBuffer? {
        val idx = nativeGetActiveSlot()
        return if (idx in 0 until NUM_SLOTS) slotBuffers[idx] else null
    }

    fun getActiveVmBuffer(): ByteBuffer? {
        val idx = nativeGetActiveVmSlot()
        return if (idx in 0 until NUM_SLOTS) vmBuffers[idx] else null
    }

    fun refreshTelemetryFromActiveSlot() {
        val serviceLive = try { nativeIsServiceAlive() } catch (_: Throwable) { false }
        val bb = getActiveFrameBuffer()
        if (bb == null) {
            ModConfig.kpmActive = serviceLive
            ModConfig.physWalk = serviceLive
            return
        }
        val kpmOk = (bb.get(4) != 0.toByte()) || serviceLive
        val physOk = (bb.get(5) != 0.toByte()) || serviceLive
        val inMatch = bb.get(6) != 0.toByte()
        val diagCode = bb.get(9).toInt() and 0xFF
        val enemyCount = bb.getShort(10).toInt() and 0xFFFF
        val pid = bb.getInt(12)
        val base = bb.getLong(16)
        val loopMs = bb.getInt(148)
        val variantCode = bb.getInt(168)

        ModConfig.kpmActive = kpmOk
        ModConfig.physWalk = physOk
        ModConfig.inMatch = inMatch
        ModConfig.enemyCount = enemyCount
        ModConfig.gamePid = pid
        ModConfig.il2cppBase = base
        ModConfig.loopMs = loopMs
        ModConfig.gameVariantTag = when (variantCode) {
            1 -> "FFMAX"
            2 -> "FFI"
            else -> ""
        }
        ModConfig.diagStage = when (diagCode) {
            0 -> "IDLE"
            1 -> "NO_SHIZUKU"
            2 -> "NO_PID"
            3 -> "NO_BASE"
            4 -> "NO_CHAIN"
            5 -> "NO_LP"
            6 -> "NO_DICT"
            7 -> "NO_VM"
            8 -> "OK($enemyCount)"
            else -> "?"
        }
    }

    private val newProcessMethod by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply { isAccessible = true }
    }

    private fun newShizukuProcess(
        cmd: Array<String>,
        env: Array<String>? = null,
        dir: String? = null
    ): ShizukuRemoteProcess {
        return newProcessMethod.invoke(null, cmd, env, dir) as ShizukuRemoteProcess
    }

    private fun launchShizukuEngine(pkg: String, pid: Int) {
        val ctx = appContext ?: return
        val nativeLib = File(ctx.applicationInfo.nativeLibraryDir, "libhelper.services.so")
        if (!nativeLib.exists()) {
            AutoLogger.log("SHIZUKU_ERR missing=${nativeLib.absolutePath}")
            return
        }
        destroyShizukuProcess()

        val cmd = "exec run-as $pkg '${nativeLib.absolutePath}' --stdio $pid"
        try {
            val proc = newShizukuProcess(arrayOf("sh", "-c", cmd), null, null)
            shizukuProc = proc
            activePkg = pkg
            activePid = pid
            nativeSetTarget(pid, 0L)
            nativeMarkServiceAlive(true, pid)
            AutoLogger.log("SHIZUKU_UP pkg=$pkg pid=$pid")

            streamThread = Thread({
                try {
                    val dis = DataInputStream(BufferedInputStream(proc.inputStream, 16384))
                    val hdr = ByteArray(8)
                    val hdrBb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                    while (watcherRunning && shizukuProc === proc) {
                        dis.readFully(hdr)
                        hdrBb.rewind()
                        val magic = hdrBb.getInt()
                        val len = hdrBb.getInt()
                        if (magic != 0x4E504D46 || len <= 0 || len > HEADER_SIZE + MAX_ENEMIES * ENEMY_STRIDE) {
                            break
                        }
                        val payload = ByteArray(len)
                        dis.readFully(payload)
                        nativePublishFrame(payload, len)
                    }
                } catch (_: EOFException) {
                } catch (_: Throwable) {
                } finally {
                    if (shizukuProc === proc) {
                        nativeMarkServiceAlive(false, 0)
                        shizukuProc = null
                        activePid = -1
                    }
                }
            }, "shizuku-frame-reader").apply {
                isDaemon = true
                start()
            }
            syncConfig()
        } catch (t: Throwable) {
            AutoLogger.log("SHIZUKU_LAUNCH_ERR: ${t.message}")
            nativeMarkServiceAlive(false, 0)
        }
    }

    private fun startTargetWatcher() {
        if (watcherRunning) return
        watcherRunning = true
        watcherThread = Thread({
            var lastLogMs = 0L
            while (watcherRunning) {
                val now = System.currentTimeMillis()
                try {
                    refreshTelemetryFromActiveSlot()
                    if (!isShizukuReady()) {
                        ModConfig.suDenied = true
                        if (shizukuProc != null) destroyShizukuProcess()
                    } else {
                        ModConfig.suDenied = false
                        if (shizukuProc == null || activePid <= 0) {
                            for (pkg in targetPackages) {
                                val p = resolvePidShizuku(pkg)
                                if (p > 0) {
                                    launchShizukuEngine(pkg, p)
                                    break
                                }
                            }
                        } else {
                            syncConfig()
                        }
                    }

                    if (now - lastLogMs >= 1000L) {
                        lastLogMs = now
                        val fb = getActiveFrameBuffer()
                        val bgPtr = fb?.getLong(24) ?: 0L
                        val mPtr = fb?.getLong(32) ?: 0L
                        val dcPtr = fb?.getLong(152) ?: 0L
                        val sfPtr = fb?.getLong(160) ?: 0L
                        AutoLogger.log(
                            "SHIZUKU_ENG game=${ModConfig.gameVariantTag.ifEmpty { "NONE" }} stage=${ModConfig.diagStage} ms=${ModConfig.loopMs} shizuku=${ModConfig.kpmActive} pid=${ModConfig.gamePid} base=0x${ModConfig.il2cppBase.toULong().toString(16)} dc=0x${dcPtr.toULong().toString(16)} sf=0x${sfPtr.toULong().toString(16)} bg=0x${bgPtr.toULong().toString(16)} m=0x${mPtr.toULong().toString(16)} inMatch=${ModConfig.inMatch} out=${ModConfig.enemyCount} draw=${espViewRef?.lastDrawnCount ?: -1} sz=${espViewRef?.lastSize ?: "0"}"
                        )
                    }
                } catch (_: Throwable) {
                }

                try {
                    Thread.sleep(500L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "shizuku-target-watcher").apply {
            isDaemon = true
            start()
        }
    }

    private fun resolvePidShizuku(pkg: String): Int {
        if (!isShizukuReady()) return -1
        var proc: ShizukuRemoteProcess? = null
        return try {
            proc = newShizukuProcess(arrayOf("sh", "-c", "pidof $pkg || ps -A -o PID,NAME 2>/dev/null || ps -A"), null, null)
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            var found = -1
            while (true) {
                val line = reader.readLine() ?: break
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val parts = trimmed.split(' ', '\t').filter { it.isNotEmpty() }
                if (parts.isNotEmpty() && parts.all { it.toIntOrNull() != null }) {
                    val firstPid = parts[0].toInt()
                    if (firstPid > 0) {
                        found = firstPid
                        break
                    }
                }
                if (!trimmed.endsWith(" $pkg") && !trimmed.endsWith("\t$pkg")) continue
                for (part in parts) {
                    val p = part.toIntOrNull()
                    if (p != null && p > 0) {
                        found = p
                        break
                    }
                }
                if (found > 0) break
            }
            reader.close()
            proc.waitForTimeout(3, TimeUnit.SECONDS)
            found
        } catch (_: Throwable) {
            -1
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    fun readAsciiName(bb: ByteBuffer, offset: Int, maxLen: Int): String {
        var n = 0
        val tmp = ByteArray(maxLen)
        while (n < maxLen) {
            val b = bb.get(offset + n)
            if (b == 0.toByte()) break
            tmp[n++] = b
        }
        return if (n == 0) "" else String(tmp, 0, n, StandardCharsets.US_ASCII)
    }

    // iptables Log Shield requires root (uid 0); unavailable under non-root Shizuku
    fun applyLogShield(enable: Boolean): Boolean = false
}
