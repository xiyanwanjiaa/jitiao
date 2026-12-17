package com.haodaer.jitiao

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 极播 DiagLog 的极调替身（签名一致 (tag, msg)）：监测判读只在判决变化时
 * 写一行进 CTS 目录的 JITIAO 日志，平时不打扰。PerfPort / 监督函数里的
 * MonitorLog.log(...) 就是原版的 DiagLog.log(...)，仅换了落点。
 */
object MonitorLog {
    private const val LOG = "/storage/emulated/0/Android/MW_CpuSpeedController/log.txt"

    fun log(tag: String, msg: String) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "[$ts] JITIAO: 监测[$tag] " + msg.replace('\'', '’')
        Thread {
            RootShell.suOut(tag = "写日志", droppable = true, cmd = "printf '%s\\n' '$line' >> $LOG")
        }.start()
    }
}

/**
 * 假温度判决存档：与极播 Prefs 同语义——存 "fingerprint|value" 字符串，
 * 换 ROM（指纹变）自动作废。存极调自己的 SharedPreferences。
 */
class MonitorVerdictStore(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("jitiao", Context.MODE_PRIVATE)

    fun gpuFakeTempSaved(): String? = prefs.getString("gpu_fake_temp_saved", null)

    fun setGpuFakeTempSaved(v: String?) {
        val e = prefs.edit()
        if (v == null) e.remove("gpu_fake_temp_saved") else e.putString("gpu_fake_temp_saved", v)
        e.apply()
    }

    fun socFakeSaved(): String? = prefs.getString("soc_fake_saved", null)

    fun setSocFakeSaved(v: String?) {
        val e = prefs.edit()
        if (v == null) e.remove("soc_fake_saved") else e.putString("soc_fake_saved", v)
        e.apply()
    }
}

/**
 * 监测采样器：读法全部来自极播 PerfSampler / RootReader（见 PerfPort），
 * 本类只负责运输与编排——一秒一批 root 读（极调只有 su 通道，命令里的
 * 节点循环与 RootReader.batchCommand 逐段同源、行格式一致），没 root 时
 * 回落直读。编排顺序照 PerfSampler.sample() 的温度合并与 GPU 频率口径：
 * gpufreqv2 机器只认 Fmeter；高通在 legacy 链全空时用 GpuBoost 普查
 * 发现的 kgsl-3d0 节点（cur_freq 经节点自身频率表校准）。
 * 只读：不写任何调度参数。
 */
class MonitorSampler(ctx: Context) {
    private val appContext = ctx.applicationContext
    private val verdictStore = MonitorVerdictStore(appContext)

    data class Reading(
        val gpuFreqMhz: Int?,
        val cpuFreqsKhz: List<Long?>,
        val thermals: Map<String, Float>,
        val cpuUsage: Int? = null,
        val gpuUsage: Int? = null,
        val memUsedGb: Float? = null,
        val memTotalGb: Float? = null,
        val vramMb: Int? = null
    )

    // ---- PerfSampler 的 GPU 温区监督状态字段（原样） ----
    private var gpuCensusLogged = false
    private var gpuZoneIndex = 0
    private var gpuZoneValue: Float? = null
    private var gpuZoneStillCount = 0
    private var gpuZoneSocMoved = false
    private var gpuZoneExhausted = false
    private var gpuRuleSocPrev: Float? = null

    private var gpuDispValue: Float? = null
    private var gpuDispStillCount = 0
    private var gpuDispSocMoved = false
    private var gpuDispSocPrev: Float? = null
    private var gpuDispFakeValue: Float? = null
    private var gpuFakeTempPreloaded = false
    private var gpuDispFakePending: Float? = null
    private var gpuDispFakePendingSeen = 0

    private var socFakePreloaded = false
    private var socFakeActive = false
    private var socImplausibleStreak = 0
    private var socPlausibleStreak = 0
    private var socFakeSinceMs = 0L

    // ---- CPU（PerfSampler 原样） ----

    private val coreCount: Int by lazy {
        try {
            File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
                ?.size?.takeIf { it > 0 } ?: Runtime.getRuntime().availableProcessors()
        } catch (_: Exception) {
            Runtime.getRuntime().availableProcessors()
        }
    }

    /** Per-core current frequency (kHz); null per core when the node is blocked. */
    fun cpuFreqsKhz(): List<Long?> = (0 until coreCount).map { core ->
        PerfPort.readText("/sys/devices/system/cpu/cpu$core/cpufreq/scaling_cur_freq")?.toLongOrNull()
    }

    // ---- 温度直读（PerfSampler.thermalTemps 原样，仅限定名改 PerfPort.*） ----

    /** zone dir -> zone type, enumerated once (zone types never
     * change at runtime); null until the first enumeration. */
    @Volatile private var thermalZones: Map<String, String>? = null

    /** Direct-read thermal sweep for THIS app (no root): zones whose
     * temp node is SELinux-blocked simply don't appear. */
    fun thermalTemps(): Map<String, Float> {
        val zones = thermalZones ?: run {
            val found = mutableMapOf<String, String>()
            try {
                File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }
                    ?.forEach { dir ->
                        val type = PerfPort.readText("${dir.absolutePath}/type") ?: return@forEach
                        if (PerfPort.thermalClassOf(type) != null) found[dir.absolutePath] = type
                    }
            } catch (_: Exception) {
            }
            // v0.3.45：枚举到空不缓存——首轮被 SELinux 挡/目录没就绪
            // 时缓存空表等于直读温度永久没数，下轮重新枚举
            if (found.isNotEmpty()) thermalZones = found
            found
        }
        val pairs = zones.mapNotNull { (dir, type) ->
            val temp = PerfPort.readText("$dir/temp") ?: return@mapNotNull null
            type to temp
        }
        return PerfPort.lockThermals(pairs, PerfPort.foldThermals(pairs))
    }

    // ---- root 批量运输（节点循环与 RootReader.batchCommand 同源） ----

    private class BatchData(
        val thermals: List<Pair<String, String>>,
        val halThermals: List<Pair<String, String>>,
        val gpuFreqByPath: Map<String, String>,
        val gpuStatus: String,
        val devfreq: List<Triple<String, String, String>>,
        val cpuFreqByCore: Map<Int, Long>,
        // v0.3.45：占用也走批读——/proc/stat 与 gpufreq 节点直读
        // 被 SELinux 挡的机器上（真机截图 CPU/GPU 占用恒 —），
        // 直读永远没数，只能 root 批读带回来算差分/解析。
        val cpuStat: Pair<Long, Long>? = null,
        val gpuBusyByPath: Map<String, String> = emptyMap(),
        val gpuVarDump: String = "",
        val memTotalKb: Long? = null,
        val memAvailKb: Long? = null
    )

    private var batchCount = 0
    private var halThermalsCache: List<Pair<String, String>> = emptyList()
    // v0.3.31 闪退排查减负：dumpsys thermalservice 是重 binder 调用，
    // 温区能给出 GPU+CPU 时根本不需要 HAL 填补——先探一次，够了就永不再叫；
    // 真缺类才每 60 采样（约 60 秒）补一次，不再每 15 秒跟游戏抢系统服务。
    private var halNeeded = true
    private var lastHalBatch = -1000
    private var lastHalAt = 0L

    private fun batchCommand(includeHal: Boolean): String {
        // NOTE: shell variables below are escaped (\$d, \$f …) — a
        // bare $d in a Kotlin string would be a template reference.
        val sb = StringBuilder()
        sb.append("echo JM THERMAL\n")
        sb.append("for d in /sys/class/thermal/thermal_zone*; do if [ -f \$d/temp ]; then t=\"\"; u=\"\"; read t < \$d/type 2>/dev/null; read u < \$d/temp 2>/dev/null; echo \"TZ \$t \$u\"; fi; done\n")
        sb.append("echo JM GPUFREQ\n")
        sb.append("for p in ").append((PerfPort.GPU_FREQ_PATHS - "/proc/gpufreq/gpufreq_var_dump").joinToString(" "))
            .append("; do if [ -f \$p ]; then v=\"\"; read v < \$p 2>/dev/null; echo \"GF \$p \$v\"; fi; done\n")
        sb.append("echo JM GPUVAR\n")
        sb.append("if [ -f /proc/gpufreq/gpufreq_var_dump ]; then echo \"GVEXIST 1\"; head -n 200 /proc/gpufreq/gpufreq_var_dump 2>/dev/null | while IFS= read -r l; do echo \"GV \$l\"; done; fi\n")
        sb.append("echo JM GPUSTAT\n")
        sb.append("if [ -f /proc/gpufreqv2/gpufreq_status ]; then echo \"GSEXIST 1\"; head -n 200 /proc/gpufreqv2/gpufreq_status 2>/dev/null | while IFS= read -r l; do echo \"GS \$l\"; done; fi\n")
        sb.append("echo JM DEVFREQ\n")
        sb.append("for d in /sys/class/devfreq/*; do n=\${d##*/}; c=\"\"; l=\"\"; if [ -f \$d/cur_freq ]; then read c < \$d/cur_freq 2>/dev/null; fi; if [ -f \$d/load ]; then read l < \$d/load 2>/dev/null; fi; echo \"DF \$n \$c \$l\"; done\n")
        sb.append("echo JM CPUFREQ\n")
        sb.append("for d in /sys/devices/system/cpu/cpu[0-9]*; do if [ -f \$d/cpufreq/scaling_cur_freq ]; then v=\"\"; read v < \$d/cpufreq/scaling_cur_freq 2>/dev/null; echo \"CF \${d##*/} \$v\"; fi; done\n")
        sb.append("echo JM CPUSTAT\n")
        sb.append("head -1 /proc/stat 2>/dev/null\n")
        sb.append("echo JM GPUBUSY\n")
        sb.append("for p in /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage /sys/class/kgsl/kgsl-3d0/gpuclk /sys/kernel/gpu/gpu_busy /sys/kernel/gpu/gpu_clock /sys/class/misc/mali0/device/utilization /proc/mali/utilization /sys/kernel/ged/hal/gpu_utilization /proc/ged/ged_gpu_utilization /sys/kernel/gpu/gpu_utilization; do if [ -f \$p ]; then v=\"\"; read v < \$p 2>/dev/null; echo \"GB \$p \$v\"; fi; done\n")
        sb.append("echo JM MEMINFO\n")
        sb.append("grep -E '^(MemTotal|MemAvailable):' /proc/meminfo 2>/dev/null\n")
        if (includeHal) {
            sb.append("echo JM HALTHERM\n")
            sb.append("dumpsys thermalservice 2>/dev/null\n")
        }
        sb.append("echo JM END\n")
        return sb.toString()
    }

    /** One sampling cycle through one su round-trip. Line formats
     * (TZ / GF / GS / GV / DF) and their parsers are RootReader's;
     * CF is the same scaling_cur_freq nodes PerfSampler reads
     * directly, carried over the root channel for SELinux-blocked
     * ROMs. Null when root is unavailable or the batch came back
     * empty — the caller then uses the direct-read path. */
    // v0.3.34 两级采样（减负主修）：显示每 2 秒直读刷新（不起 su），
    // root 批读降到 15 秒一轮（原 2 秒一轮=30 条 su/分，是「那么多轮
    // 检测」的大头），只补 SELinux 挡住直读的数；su 慢时 30 秒；
    // 熔断/减负态 root 批读全停、只剩直读。批读结果缓存复用，
    // 缓存过期时直读优先、缓存只填缺类，不拿旧数盖新数。
    private var cachedBatch: BatchData? = null
    private var cachedBatchAt = 0L
    private var lastBatchAttemptAt = 0L
    @Volatile var rootBatchIntervalMs = 15_000L
        private set
    @Volatile var lastRootBatchAt = 0L
        private set
    private var lastSupervisedThermals: Map<String, Float> = emptyMap()

    private fun runBatch(): BatchData? {
        if (!RootShell.hasRoot()) return null
        // v0.3.46：减负/熔断不再一刀切停批读——真机截图温度/占用恒 —，
        // 病因就是批读 droppable 在游戏 su 忙/减负时每轮被丢，直读又被
        // SELinux 挡（/proc/stat、温区 temp），永远等不到数。常驻 su
        // 会话一条批读很便宜：没拿到过批读、或批读已旧 >30 秒时照跑
        // 保底一轮，其余减负期才停。
        val batchAge = if (cachedBatchAt == 0L) Long.MAX_VALUE
            else System.currentTimeMillis() - cachedBatchAt
        if ((RootShell.suCoolingDown() || RootShell.shedding()) &&
            cachedBatch != null && batchAge <= 30_000L) return null
        batchCount++
        // HAL dumpsys 只在真缺温度类时、且距上次≥120 秒才叫（批读已降频，
        // 按批数计会拖到 15 分钟；按时间计仍比原 15 秒一轮稀疏得多）
        val includeHal = halNeeded &&
            System.currentTimeMillis() - lastHalAt >= 120_000
        if (includeHal) { lastHalBatch = batchCount; lastHalAt = System.currentTimeMillis() }
        // v0.3.46：批读改不可丢弃（排队等 3 秒）——droppable 时
        // su 近一分钟 ≥10 条就被速率门丢，游戏里 su 本就忙，
        // 批读永远轮不上，温度/占用恒 —。不可丢弃绕过速率门，
        // 排队上限 3 秒防堵采样线程太久。
        val out = RootShell.suOut(batchCommand(includeHal), tag = "监测批读", droppable = false, queueWaitMs = 3_000) ?: return null
        val thermals = mutableListOf<Pair<String, String>>()
        val gpuFreq = mutableMapOf<String, String>()
        val gpuStatusLines = mutableListOf<String>()
        val gpuVarLines = mutableListOf<String>()
        val devfreq = mutableListOf<Triple<String, String, String>>()
        val halLines = mutableListOf<String>()
        val cpuFreq = mutableMapOf<Int, Long>()
        var cpuStat: Pair<Long, Long>? = null
        val gpuBusy = mutableMapOf<String, String>()
        var memTotalKb: Long? = null
        var memAvailKb: Long? = null
        var section = ""
        var sawEnd = false
        var gpuVarExists = false
        var gpuStatusExists = false
        for (line in out.lines()) {
            when {
                line == "JM THERMAL" -> section = "THERMAL"
                line == "JM GPUFREQ" -> section = "GPUFREQ"
                line == "JM GPUVAR" -> section = "GPUVAR"
                line == "JM GPUSTAT" -> section = "GPUSTAT"
                line == "JM DEVFREQ" -> section = "DEVFREQ"
                line == "JM CPUFREQ" -> section = "CPUFREQ"
                line == "JM CPUSTAT" -> section = "CPUSTAT"
                line == "JM GPUBUSY" -> section = "GPUBUSY"
                line == "JM MEMINFO" -> section = "MEMINFO"
                line == "JM HALTHERM" -> section = "HALTHERM"
                line == "JM END" -> { sawEnd = true; break }
                section == "THERMAL" && line.startsWith("TZ ") -> {
                    val rest = line.substring(3)
                    val sp = rest.lastIndexOf(' ')
                    if (sp > 0) thermals += rest.substring(0, sp) to rest.substring(sp + 1)
                    else if (rest.isNotEmpty()) thermals += rest to ""
                }
                section == "GPUFREQ" && line.startsWith("GF ") -> {
                    val rest = line.substring(3)
                    val sp = rest.indexOf(' ')
                    if (sp > 0) gpuFreq[rest.substring(0, sp)] = rest.substring(sp + 1).trim()
                    else gpuFreq[rest] = ""
                }
                section == "GPUSTAT" && line == "GSEXIST 1" -> gpuStatusExists = true
                section == "GPUSTAT" && line.startsWith("GS ") -> {
                    gpuStatusLines += line.substring(3)
                }
                section == "GPUVAR" && line == "GVEXIST 1" -> gpuVarExists = true
                section == "GPUVAR" && line.startsWith("GV ") -> {
                    gpuVarLines += line.substring(3)
                }
                section == "DEVFREQ" && line.startsWith("DF ") -> {
                    val parts = line.substring(3).split(' ', limit = 3)
                    if (parts.isNotEmpty()) {
                        devfreq += Triple(
                            parts[0],
                            parts.getOrNull(1) ?: "",
                            parts.getOrNull(2) ?: ""
                        )
                    }
                }
                section == "CPUFREQ" && line.startsWith("CF ") -> {
                    val rest = line.substring(3)
                    val sp = rest.indexOf(' ')
                    if (sp > 0) {
                        val idx = rest.substring(0, sp).removePrefix("cpu").toIntOrNull()
                        val v = rest.substring(sp + 1).trim().toLongOrNull()
                        if (idx != null && v != null) cpuFreq[idx] = v
                    }
                }
                section == "CPUSTAT" && line.startsWith("cpu ") -> {
                    val nums = line.trim().split(Regex("\\s+")).drop(1)
                        .mapNotNull { it.toLongOrNull() }
                    if (nums.size >= 4) {
                        cpuStat = nums.sum() to (nums[3] + (nums.getOrNull(4) ?: 0L))
                    }
                }
                section == "GPUBUSY" && line.startsWith("GB ") -> {
                    val rest = line.substring(3)
                    val sp = rest.indexOf(' ')
                    if (sp > 0) gpuBusy[rest.substring(0, sp)] = rest.substring(sp + 1).trim()
                    else gpuBusy[rest] = ""
                }
                section == "MEMINFO" -> {
                    val v = Regex("(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull()
                    if (line.startsWith("MemTotal:")) memTotalKb = v
                    if (line.startsWith("MemAvailable:")) memAvailKb = v
                }
                section == "HALTHERM" -> halLines += line
            }
        }
        if (!sawEnd && thermals.isEmpty() && gpuFreq.isEmpty() &&
            gpuStatusLines.isEmpty() && devfreq.isEmpty()
        ) return null
        // 温区已能给出 GPU+CPU 两类，HAL 填补无用武之地，停叫 dumpsys
        if (thermals.isNotEmpty()) {
            val classes = PerfPort.foldThermals(thermals).keys
            halNeeded = !("GPU" in classes && "CPU" in classes)
        }
        if (includeHal && halLines.isNotEmpty()) {
            PerfPort.parseHalThermals(halLines).takeIf { it.isNotEmpty() }
                ?.let { halThermalsCache = it }
        }
        // v0.3.50: key present (even empty) = v1 gate in
        // gpuFreqMhzFromBatch; empty dump must not fall through
        // to the devfreq 350MHz fiction.
        if (gpuVarExists || gpuVarLines.isNotEmpty()) {
            gpuFreq["/proc/gpufreq/gpufreq_var_dump"] =
                gpuVarLines.joinToString("\n")
        }
        return BatchData(
            thermals, halThermalsCache, gpuFreq,
            // v0.3.50: status file exists but dump empty -> sentinel
            // keeps gpufreqv2 gate (9300+ Fmeter only, never var_dump)
            if (gpuStatusExists && gpuStatusLines.isEmpty()) " "
            else gpuStatusLines.joinToString("\n"), devfreq, cpuFreq,
            cpuStat, gpuBusy, gpuVarLines.joinToString("\n"),
            memTotalKb, memAvailKb
        )
    }

    // ---- 高通口径（GpuBoost 普查） ----

    @Volatile private var qcNode: PerfPort.NodeInfo? = null
    @Volatile private var qcCensusDone = false

    /** Qualcomm GPU frequency: the census-discovered kgsl-3d0
     * devfreq node is the GPU clock domain; its cur_freq is read
     * back in the same batch and calibrated against the node's own
     * available_frequencies (PerfPort.parseFreqMhzCalibrated). */
    private fun qcCensusFreq(batch: BatchData): Int? {
        if (!qcCensusDone) {
            val out = RootShell.suOut(PerfPort.censusScript(), tag = "GPU普查", droppable = true)
            if (out != null) {
                qcCensusDone = true // 被丢弃/失败不算做完，下轮批读再试
                val node = PerfPort.parseCensus(out)
                if (node != null && node.path.contains("kgsl-3d0", ignoreCase = true)) {
                    qcNode = node
                }
            }
        }
        val node = qcNode ?: return null
        val name = node.path.substringAfterLast('/')
        val cur = batch.devfreq.firstOrNull { it.first == name }?.second
            ?: PerfPort.readText("${node.path}/cur_freq")
            ?: return null
        return PerfPort.parseFreqMhzCalibrated(cur, "${node.path}/cur_freq")
    }

    /** No-root fallback: same nodes, same parsers, direct reads
     * (PerfSampler's direct chain, minus its path caching). */
    private fun directGpuFreq(): Int? {
        val status = PerfPort.readText("/proc/gpufreqv2/gpufreq_status")
        if (status != null) {
            return PerfPort.gpuFreqMhzFromBatch(status, emptyMap(), emptyList())
        }
        // v0.3.50: var_dump exists = gpufreq-v1; only its
        // "(real) freq" is truth (see PerfPort gate). Read
        // blocked/gated returns null, never the devfreq fiction.
        if (!File("/proc/gpufreqv2/gpufreq_status").exists() &&
            File("/proc/gpufreq/gpufreq_var_dump").exists()) {
            val raw = PerfPort.readText("/proc/gpufreq/gpufreq_var_dump")
                ?: return null
            return PerfPort.parseV1RealFreqMhz(raw)
        }
        for (path in PerfPort.GPU_FREQ_PATHS) {
            if (path.endsWith("gpufreq_var_dump")) continue // v1 gate above only
            val raw = PerfPort.readText(path) ?: continue
            PerfPort.parseFreqMhzCalibrated(raw, path)?.let { return it }
        }
        try {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                if (PerfPort.isGpuDevfreq(dir.name)) {
                    val raw = PerfPort.readText("${dir.absolutePath}/cur_freq") ?: return@forEach
                    PerfPort.parseFreqMhzCalibrated(raw, "${dir.absolutePath}/cur_freq")
                        ?.let { return it }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    // ---- 编排（顺序照 PerfSampler.sample()） ----

    fun sample(): Reading {
        // root 批读到期才跑（v0.3.45：常驻 su 会话后批读便宜，
        // 常态 6 秒一轮让温度/占用跟得上；su 慢 15 秒；减负熔断停跑），
        // 其余显示轮次复用缓存+直读刷新
        rootBatchIntervalMs = when {
            // v0.3.46：占用还没算出来（CPU 差分要两批）时 2 秒一轮
            // 尽快凑齐第二批，别让开窗头半分钟占用恒 —
            lastCpuUsage == null || lastGpuUsage == null -> 2_000L
            RootShell.suLastMs >= 800 -> 15_000L
            else -> 6_000L
        }
        val nowMs = System.currentTimeMillis()
        var freshBatch = false
        // 还没拿到过批读时不按周期等：首轮被丢弃/失败就下一显示轮
        // （2 秒）重试，否则开窗头 15 秒温度占用全是 —（真机截图）。
        // 拿到过之后才按上次尝试节流，防失败时每 2 秒重试 su。
        val batchDue = cachedBatch == null ||
            nowMs - lastBatchAttemptAt >= rootBatchIntervalMs
        if (batchDue && nowMs - lastBatchAttemptAt >= 1_500) {
            lastBatchAttemptAt = nowMs
            val nb = runBatch()
            if (nb != null) {
                cachedBatch = nb
                cachedBatchAt = nowMs
                lastRootBatchAt = nowMs
                freshBatch = true
            }
        }
        val batch = cachedBatch
        val batchStale = batch == null || nowMs - cachedBatchAt > 6_000
        var gpuFreq: Int? = null
        if (batchStale) {
            // 缓存过期：直读先行（新数），读不到才用缓存批读兜底
            gpuFreq = directGpuFreq()
        }
        if (gpuFreq == null && batch != null) {
            gpuFreq = PerfPort.gpuFreqMhzFromBatch(
                batch.gpuStatus, batch.gpuFreqByPath, batch.devfreq
            )
        }
        if (gpuFreq == null && batch != null && batch.gpuStatus.isEmpty()) {
            gpuFreq = qcCensusFreq(batch)
        }
        if (gpuFreq == null && batch == null) {
            gpuFreq = directGpuFreq()
        }
        // v0.3.45 GPU 频率兜底：kgsl gpuclk / gpu_clock（批读带回）
        if (gpuFreq == null && batch != null && batch.gpuVarDump.isEmpty() &&
            "/proc/gpufreq/gpufreq_var_dump" !in batch.gpuFreqByPath) {
            for ((path, raw) in batch.gpuBusyByPath) {
                if (path.endsWith("gpuclk") || path.endsWith("gpu_clock")) {
                    gpuFreq = PerfPort.parseFreqMhzCalibrated(raw, path)
                    if (gpuFreq != null) break
                }
            }
        }
        if (gpuFreq != null) lastGpuFreqMhz = gpuFreq else gpuFreq = lastGpuFreqMhz
        val rootZoneThermals = if (batch != null)
            PerfPort.lockThermals(batch.thermals, PerfPort.foldThermals(batch.thermals))
        else emptyMap()
        // 新批读时 root 温区优先（原口径）；缓存过期时直读优先，
        // 缓存只填直读缺的类，不拿 15 秒前的旧温盖新温
        var thermals = if (batchStale) {
            rootZoneThermals + thermalTemps()
        } else {
            thermalTemps() + rootZoneThermals
        }
        // dumpsys thermalservice (HAL) is the LAST resort for
        // temperature — it only fills classes NO zone could provide.
        if (batch != null && batch.halThermals.isNotEmpty()) {
            val missing = PerfPort.foldThermals(batch.halThermals).filterKeys { it !in thermals }
            if (missing.isNotEmpty()) {
                thermals = thermals + missing
            }
        }
        if (freshBatch && batch != null) {
            // 假温区监督只在新批读时判读：缓存旧数每 2 秒重复喂会把
            // 「连续不变」计数刷满，误判真温区是假的
            thermals = applyGpuZoneRule(batch.thermals, thermals)
            val halGpu = if (batch.halThermals.isNotEmpty())
                PerfPort.foldThermals(batch.halThermals)["GPU"] else null
            thermals = superviseDisplayedGpu(thermals, halGpu)
            thermals = sanitizeSocTemp(thermals)
            lastSupervisedThermals = thermals
        } else {
            // 非批读轮：直读类用新数，监督结论（假温区剔除等）沿用
            // 上次判读填缺，不重复判读
            thermals = lastSupervisedThermals.filterKeys { it !in thermals } + thermals
        }
        // CPU freqs: direct read first (PerfSampler's calibre);
        // the root batch fills cores SELinux hid from the direct read.
        val direct = cpuFreqsKhz()
        val freqs = if (batch != null && batch.cpuFreqByCore.isNotEmpty()) {
            direct.mapIndexed { i, v -> v ?: batch.cpuFreqByCore[i] }
        } else direct
        // v0.3.45 占用：直读优先，批读兜底，上次好数垫底防闪 —
        if (freshBatch && batch != null) updateBatchUsage(batch)
        val cpuUse = cpuUsage() ?: lastCpuUsage
        val gpuUse = gpuUsage() ?: lastGpuUsage
        if (cpuUse != null) lastCpuUsage = cpuUse
        if (gpuUse != null) lastGpuUsage = gpuUse
        if (cpuUse != null || gpuUse != null) lastUsageAt = nowMs
        // v0.3.46 陈旧清零：占用 60 秒没新数就显 —，不挂旧值装活
        if (lastUsageAt != 0L && nowMs - lastUsageAt > 60_000) {
            lastCpuUsage = null; lastGpuUsage = null
        }
        // 内存：直读 /proc/meminfo 优先，批读兜底
        var memTotalKb = batch?.memTotalKb
        var memAvailKb = batch?.memAvailKb
        PerfPort.readText("/proc/meminfo")?.let { raw ->
            Regex("MemTotal:\\s*(\\d+)").find(raw)?.groupValues?.get(1)
                ?.toLongOrNull()?.let { memTotalKb = it }
            Regex("MemAvailable:\\s*(\\d+)").find(raw)?.groupValues?.get(1)
                ?.toLongOrNull()?.let { memAvailKb = it }
        }
        val memTotalGb = memTotalKb?.let { it / 1048576f }
        val memUsedGb = if (memTotalKb != null && memAvailKb != null)
            (memTotalKb!! - memAvailKb!!) / 1048576f else null
        // 显存：批读节点首个数按量级归一到 MB（B/KB/MB 三种写法都见过）
        var vramMb: Int? = null
        if (batch != null) {
            for ((path, raw) in batch.gpuBusyByPath) {
                if (path.endsWith("/mem") || path.contains("gpu_memory") ||
                    path.contains("memory_usage") || path.contains("ged_gpu_memory")
                ) {
                    val v = Regex("(\\d+)").find(raw)?.groupValues?.get(1)?.toLongOrNull()
                        ?: continue
                    vramMb = when {
                        v >= 10_000_000L -> (v / 1048576L).toInt() // v0.3.46 中间量级按字节（500MB=5e8）
                        v >= 1_000_000L -> (v / 1024L).toInt()
                        v > 0L -> v.toInt()
                        else -> continue
                    }.takeIf { it in 1..65536 }
                    if (vramMb != null) break
                }
            }
        }
        if (vramMb != null) { lastVramMb = vramMb; lastVramAt = nowMs }
        else vramMb = if (nowMs - lastVramAt <= 60_000) lastVramMb else null // 陈旧清零
        return Reading(
            gpuFreq, freqs, thermals, cpuUse ?: lastCpuUsage, gpuUse ?: lastGpuUsage,
            memUsedGb, memTotalGb, vramMb
        )
    }

    // ---- 占用率（v0.3.44 直读 + v0.3.45 批读兜底） ----
    private var prevCpuTotal = -1L
    private var prevCpuIdle = -1L
    private var prevBatchCpuTotal = -1L
    private var prevBatchCpuIdle = -1L
    private var lastCpuUsage: Int? = null
    private var lastGpuUsage: Int? = null
    private var lastGpuFreqMhz: Int? = null
    private var lastVramMb: Int? = null
    private var lastUsageAt = 0L
    private var lastVramAt = 0L

    /** 新批读到时算占用：CPU 用 /proc/stat 两批差分；GPU 依次认
     *  kgsl busy 节点、gpufreq 状态文本 loading、devfreq load、
     *  Mali utilization 节点。 */
    private fun updateBatchUsage(batch: BatchData) {
        batch.cpuStat?.let { (total, idle) ->
            val pt = prevBatchCpuTotal; val pi = prevBatchCpuIdle
            prevBatchCpuTotal = total; prevBatchCpuIdle = idle
            if (pt >= 0 && total > pt) {
                val busy = 1.0 - (idle - pi).toDouble() / (total - pt).toDouble()
                lastCpuUsage = Math.round(busy * 100).toInt().coerceIn(0, 100)
            }
        }
        val pct = Regex("^(\\d{1,3})")
        for ((path, raw) in batch.gpuBusyByPath.entries.sortedBy { it.key }) {
            if (path.endsWith("gpu_busy_percentage") || path.endsWith("gpu_busy") ||
                path.contains("utilization")
            ) {
                pct.find(raw.trim())?.groupValues?.get(1)?.toIntOrNull()
                    ?.let { lastGpuUsage = it.coerceIn(0, 100); return }
            }
        }
        for (raw in listOf(batch.gpuStatus, batch.gpuVarDump)) {
            if (raw.isEmpty()) continue
            Regex("(?i)(?:loading|utili[sz]ation|busy)[^0-9]{0,16}(\\d{1,3})")
                .find(raw)?.groupValues?.get(1)?.toIntOrNull()
                ?.let { lastGpuUsage = it.coerceIn(0, 100); return }
        }
        for ((name, _, load) in batch.devfreq) {
            if (PerfPort.isGpuDevfreq(name)) {
                pct.find(load.trim())?.groupValues?.get(1)?.toIntOrNull()
                    ?.let { lastGpuUsage = it.coerceIn(0, 100); return }
            }
        }
    }

    /** CPU 总占用：/proc/stat 首行两次采样差分；读不到/首轮=null 显示 —。 */
    private fun cpuUsage(): Int? {
        val line = PerfPort.readText("/proc/stat")?.lineSequence()?.firstOrNull() ?: return null
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.firstOrNull() != "cpu" || parts.size < 5) return null
        val nums = parts.drop(1).mapNotNull { it.toLongOrNull() }
        if (nums.size < 4) return null
        val total = nums.sum()
        val idle = nums[3] + (nums.getOrNull(4) ?: 0L)
        val pt = prevCpuTotal; val pi = prevCpuIdle
        prevCpuTotal = total; prevCpuIdle = idle
        if (pt < 0 || total <= pt) return null
        val busy = 1.0 - (idle - pi).toDouble() / (total - pt).toDouble()
        return Math.round(busy * 100).toInt().coerceIn(0, 100)
    }

    /** GPU 占用：与 SchedService.readGpuBusy 同口径直读（kgsl/Mali/天玑）。 */
    private fun gpuUsage(): Int? {
        PerfPort.readText("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage")?.let { raw ->
            Regex("\\d+").find(raw)?.value?.toIntOrNull()?.let { return it.coerceIn(0, 100) }
        }
        runCatching {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                if (dir.name.contains("mali", ignoreCase = true)) {
                    PerfPort.readText("${dir.absolutePath}/load")?.let { raw ->
                        Regex("^\\s*(\\d+)").find(raw)?.groupValues?.get(1)
                            ?.toIntOrNull()?.let { return it.coerceIn(0, 100) }
                    }
                }
            }
        }
        for (path in listOf("/proc/gpufreqv2/gpufreq_status", "/proc/gpufreq/gpufreq_var_dump")) {
            PerfPort.readText(path)?.let { raw ->
                Regex("(?i)(?:loading|utili[sz]ation|busy)[^0-9]{0,16}(\\d{1,3})")
                    .find(raw)?.groupValues?.get(1)?.toIntOrNull()
                    ?.let { return it.coerceIn(0, 100) }
            }
        }
        return null
    }

    // ---------- GPU thermal zone rule (v0.14.5) ----------

    /**
     * Chooses WHICH gpu-named zone the displayed GPU temperature
     * comes from. Candidates: zones whose type mentions gpu / g3d
     * / mali / kgsl, the vendor prefix (mtktsgpu) first — the same
     * starting point lockThermals uses. A candidate that reports
     * the IDENTICAL value for >= 10 consecutive samples while the
     * SoC zone demonstrably moves is judged a stuck/fake zone: the
     * rule advances to the next candidate and logs the swap. When
     * every candidate is stuck, GPU is dropped from the map
     * entirely — HUD and info page stop showing a GPU temperature
     * rather than showing a fake one. Also writes the once-per-
     * sampler-instance full zone census to the diagnostic log
     * (tag 「温度」) so a pasted log can settle which zone is real.
     * Root-batch pairs only; the direct-read path keeps the plain
     * prefix lock (without root there is rarely more than one
     * readable candidate anyway).
     */
    private fun applyGpuZoneRule(
        pairs: List<Pair<String, String>>,
        thermals: Map<String, Float>
    ): Map<String, Float> {
        if (pairs.isEmpty()) return thermals
        if (!gpuCensusLogged) {
            gpuCensusLogged = true
            MonitorLog.log("温度", "温区普查 " + pairs.joinToString(" · ") { (type, raw) ->
                "$type=${PerfPort.parseThermalTemp(raw)?.let { String.format("%.1f", it) } ?: raw.trim()}"
            })
        }
        if (gpuZoneExhausted) return thermals - "GPU"
        val cands = pairs.mapNotNull { (type, raw) ->
            val t = type.lowercase()
            if (t.contains("gpu") || t.contains("g3d") || t.contains("mali") ||
                t.contains("kgsl")
            ) {
                PerfPort.parseThermalTemp(raw)?.let { type to it }
            } else null
        }.sortedWith(
            compareBy(
                { if (it.first.lowercase().startsWith("mtktsgpu")) 0 else 1 },
                { it.first }
            )
        )
        if (cands.isEmpty()) return thermals
        val idx = gpuZoneIndex.coerceAtMost(cands.lastIndex)
        val (curType, curVal) = cands[idx]
        // SoC liveness over the same span: did it change at all
        // while the current GPU value sat still?
        val socNow = thermals["SoC"]
        val socChanged = socNow != null && gpuRuleSocPrev != null && socNow != gpuRuleSocPrev
        if (socNow != null) gpuRuleSocPrev = socNow
        if (gpuZoneValue == null || curVal != gpuZoneValue) {
            gpuZoneValue = curVal
            gpuZoneStillCount = 1
            gpuZoneSocMoved = false
        } else {
            gpuZoneStillCount++
            if (socChanged) gpuZoneSocMoved = true
        }
        if (gpuZoneStillCount >= 10 && gpuZoneSocMoved) {
            if (idx < cands.lastIndex) {
                val (nextType, nextVal) = cands[idx + 1]
                MonitorLog.log(
                    "温度",
                    "GPU 温区恒值切换 $curType=${String.format("%.1f", curVal)} → $nextType" +
                        "（原区连续 $gpuZoneStillCount 次采样不变、同期 SoC 在变，判定假读数）"
                )
                gpuZoneIndex = idx + 1
                gpuZoneValue = nextVal
                gpuZoneStillCount = 1
                gpuZoneSocMoved = false
                return thermals + ("GPU" to nextVal)
            }
            gpuZoneExhausted = true
            MonitorLog.log(
                "温度",
                "GPU 温区候选耗尽，最后候选 $curType=${String.format("%.1f", curVal)} 仍恒值，GPU 温度改为不显示"
            )
            return thermals - "GPU"
        }
        return thermals + ("GPU" to curVal)
    }

    /**
     * v0.14.6: liveness supervision for the GPU temperature that is
     * ACTUALLY displayed, whatever filled it. The zone rule above
     * only supervises gpu-named thermal zones; on a device whose
     * zones are all dead sentinels (the user's K70U: gpu0/1/2 read
     * -274000, no mtktsgpu exists) the displayed value comes from
     * the dumpsys thermalservice HAL fill instead — a modelled
     * value that sat at a constant 87.8 °C, to the decimal, across
     * loads, and was never supervised. Same rule and same calibre
     * as the zone path: the IDENTICAL value for >= 10 consecutive
     * samples while the SoC temperature demonstrably moves is
     * judged a fake constant; GPU is then dropped from the map
     * (HUD and info page stop showing it) and stays dropped while
     * that same value keeps being reported — a different value
     * earns a fresh trial. The SoC-moved condition is required, so
     * a genuinely stable temperature is never condemned. The
     * verdict is persisted per device (Prefs gpu_fake_temp_saved)
     * and preloaded by later samplers as a PENDING value: the new
     * session fast-re-verifies it (first 3 displayed samples all
     * equal to the archived fake) before suppression re-activates,
     * and any different value clears the persisted verdict with
     * the in-memory one and returns the source to a fresh trial.
     * [halGpu] is the HAL fill's GPU value for this sample, used
     * only to name the source in the log line (HAL when the
     * displayed value matches it exactly, 温区 otherwise — a
     * zone-sourced value reaches this pass only after the zone
     * rule's own supervision, so the two never fight).
     */
    private fun superviseDisplayedGpu(
        thermals: Map<String, Float>,
        halGpu: Float?
    ): Map<String, Float> {
        if (!gpuFakeTempPreloaded) {
            gpuFakeTempPreloaded = true
            preloadGpuFakeTempVerdict()
        }
        val v = thermals["GPU"] ?: run {
            gpuDispValue = null
            gpuDispStillCount = 0
            gpuDispSocMoved = false
            return thermals
        }
        gpuDispFakeValue?.let { fake ->
            if (v == fake) return thermals - "GPU"
            gpuDispFakeValue = null // a different value: fresh trial
            // The convicted source speaks a different value now:
            // the persisted verdict is overturned with it, or the
            // next session would go on suppressing a source that
            // has become honest again.
            verdictStore.setGpuFakeTempSaved(null)
        }
        // Fast re-verification of the ARCHIVED verdict: the
        // preloaded fake is only pending. While pending, the
        // value displays normally; 3 displayed samples in a row
        // equal to the archived fake re-activate suppression,
        // and a single different value convicts the archive of
        // staleness instead — slot and pending state cleared,
        // the source returns to the normal flow below.
        gpuDispFakePending?.let { pending ->
            if (v == pending) {
                gpuDispFakePendingSeen++
                if (gpuDispFakePendingSeen >= 3) {
                    gpuDispFakePending = null
                    gpuDispFakePendingSeen = 0
                    gpuDispFakeValue = pending
                    MonitorLog.log(
                        "温度",
                        "GPU 温度假读数按存档记录复核后抑制：值=" +
                            "${String.format("%.1f", pending)}" +
                            "（新会话头 3 次采样与存档假值一致，复核通过）"
                    )
                    return thermals - "GPU"
                }
            } else {
                gpuDispFakePending = null
                gpuDispFakePendingSeen = 0
                verdictStore.setGpuFakeTempSaved(null)
            }
        }
        val socNow = thermals["SoC"]
        val socChanged = socNow != null && gpuDispSocPrev != null && socNow != gpuDispSocPrev
        if (socNow != null) gpuDispSocPrev = socNow
        if (gpuDispValue == null || v != gpuDispValue) {
            gpuDispValue = v
            gpuDispStillCount = 1
            gpuDispSocMoved = false
        } else {
            gpuDispStillCount++
            if (socChanged) gpuDispSocMoved = true
        }
        if (gpuDispStillCount >= 10 && gpuDispSocMoved) {
            val src = if (halGpu != null && v == halGpu) "HAL" else "温区"
            MonitorLog.log(
                "温度",
                "GPU 温度判假隐藏：来源=$src 值=${String.format("%.1f", v)}" +
                    "（连续 $gpuDispStillCount 次采样不变、同期 SoC 在变，判定恒值假读数，改为不显示）"
            )
            gpuDispFakeValue = v
            // A live conviction supersedes any pending archive.
            gpuDispFakePending = null
            gpuDispFakePendingSeen = 0
            // Persist the verdict (device fingerprint + value):
            // next session preloads it as pending and fast-
            // re-verifies it over its first 3 displayed samples.
            verdictStore.setGpuFakeTempSaved("${Build.FINGERPRINT}|$v"
            )
            gpuDispValue = null
            gpuDispStillCount = 0
            gpuDispSocMoved = false
            return thermals - "GPU"
        }
        return thermals
    }

    /** One-shot per sampler: reload a GPU-temperature fake
     * verdict convicted in an earlier session on THIS device
     * (Prefs gpu_fake_temp_saved, "fingerprint|value") into the
     * PENDING slot — it does NOT suppress yet. The supervise
     * pass fast-re-verifies it against the session's first
     * displayed samples (see the pending block there): a real
     * temperature can also sit still briefly under load, so an
     * archived constant is re-earned in 3 samples, never trusted
     * blind from sample one. Keyed by Build.FINGERPRINT — a ROM
     * change re-earns the verdict. */
    private fun preloadGpuFakeTempVerdict() {
        val saved = verdictStore.gpuFakeTempSaved() ?: return
        val sep = saved.indexOf('|')
        if (sep <= 0) return
        if (saved.substring(0, sep) != Build.FINGERPRINT) return
        val fake = saved.substring(sep + 1).toFloatOrNull() ?: return
        gpuDispFakePending = fake
        gpuDispFakePendingSeen = 0
    }

    /** v0.15.37: preload the persisted SoC fake verdict
     * (Prefs soc_fake_saved) — keyed by Build.FINGERPRINT like
     * the GPU one; a ROM change re-earns it. */
    private fun preloadSocFakeVerdict() {
        val saved = verdictStore.socFakeSaved() ?: return
        val sep = saved.indexOf('|')
        if (sep <= 0) return
        if (saved.substring(0, sep) != Build.FINGERPRINT) return
        socFakeActive = true
        socFakeSinceMs = SystemClock.elapsedRealtime()
    }

    /** v0.15.37: cross-check the folded SoC reading against the
     * CPU zones and substitute the CPU reading while the SoC
     * zone stands convicted (see the state fields above). Runs
     * on the FINAL thermals map, so every consumer — HUD, the
     * SR thermal rung, the bench — inherits the honest value. */
    private fun sanitizeSocTemp(thermals: Map<String, Float>): Map<String, Float> {
        if (!socFakePreloaded) {
            socFakePreloaded = true
            preloadSocFakeVerdict()
        }
        val soc = thermals["SoC"] ?: return thermals
        val cpu = thermals["CPU"] ?: return thermals
        // v0.15.43: bidirectional — the 0.15.37 original watched
        // only the HIGH side (a zone pinned near 100 °C); the
        // SD888+ field case pinned LOW (a BCL-shaped 20 °C while
        // the die sat at 40–91 °C). A >25 °C gap in EITHER
        // direction is equally unphysical for a die sensor.
        val implausible = kotlin.math.abs(soc - cpu) > 25f
        if (socFakeActive) {
            if (implausible) {
                socPlausibleStreak = 0
            } else {
                socPlausibleStreak++
                if (socPlausibleStreak >= 30 &&
                    SystemClock.elapsedRealtime() - socFakeSinceMs >= 60_000L
                ) {
                    socFakeActive = false
                    socPlausibleStreak = 0
                    socImplausibleStreak = 0
                    try { verdictStore.setSocFakeSaved(null) } catch (_: Exception) {}
                    MonitorLog.log(
                        "温度",
                        "SoC 温区复核恢复正常（与 CPU 温区差值回到 25°C 内），撤销假读数判定"
                    )
                    return thermals
                }
            }
            return thermals + ("SoC" to cpu)
        }
        if (implausible) {
            socImplausibleStreak++
            if (socImplausibleStreak >= 3) {
                socFakeActive = true
                socFakeSinceMs = SystemClock.elapsedRealtime()
                socImplausibleStreak = 0
                socPlausibleStreak = 0
                try {
                    verdictStore.setSocFakeSaved("${Build.FINGERPRINT}|${soc.toInt()}"
                    )
                } catch (_: Exception) {}
                MonitorLog.log(
                    "温度",
                    "SoC 温区判定假读数：连续读数 ${soc}°C 而 CPU 温区仅 ${cpu}°C" +
                        "（差值 >25°C 不合物理），改用 CPU 温区代替 SoC"
                )
                return thermals + ("SoC" to cpu)
            }
        } else {
            socImplausibleStreak = 0
        }
        return thermals
    }
}

/** 频率文本（v0.3.49 妹妹定版预览）：1GHz 及以上写 GHz，
 * 如 1200MHz 显示 "1.2GHz"；低于 1GHz 显示 MHz，如 "800MHz"；
 * 不可读 "—MHz"。 */
private fun coreMhzText(khz: Long?): String =
    khz?.let {
        if (it >= 1_000_000L) String.format(Locale.US, "%.1fGHz", it / 1_000_000.0)
        else "${it / 1000}MHz"
    } ?: "—MHz"


/** SurfaceFlinger --latency 输出解析（纯函数）：每行三列纳秒时间戳
 * （期望呈现/实际呈现/帧就绪）。实际呈现列稀疏时退期望列。
 * 最后一帧距今超过 3 秒判停滞回 0（旧图层/暂停时缓冲里是旧帧）。 */
internal fun parseSfLatencyFps(lines: List<String>, nowNs: Long): Int? {
    fun col(idx: Int): List<Long> = lines.mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"))
        // 首行刷新周期单列不是时间戳，col(0) 退路必须跳过
        if (parts.size < 2 || parts.size <= idx) null else parts[idx].toLongOrNull()
    }.filter { it > 0 && it < Long.MAX_VALUE / 2 }.distinct().sorted()
    // v0.3.47：实际呈现列陈旧、期望列新鲜时旧版直接判 0 停滞，
    // 游戏明明在跑却没数。两列都看，取新鲜的那列。
    // v0.3.52 兜底加列：实际呈现(1)>期望呈现(0)>帧就绪(2)，
    // 取新鲜者；老 ROM/厂商改版常只有其中一列有真数。
    val cols = listOf(col(1), col(0), col(2)).filter { it.size >= 5 }
    val stamps = cols.firstOrNull { nowNs - it.last() <= 3_000_000_000L }
        ?: cols.firstOrNull() ?: emptyList()
    if (stamps.size < 5) return null
    if (nowNs - stamps.last() > 3_000_000_000L) return 0
    val recent = stamps.takeLast(90)
    val spanSec = (recent.last() - recent.first()) / 1e9
    if (spanSec <= 0.1) return null
    val fps = (recent.size - 1) / spanSec
    return if (fps in 1.0..240.0) Math.round(fps).toInt() else null
}

/** Low 1%（纯函数）：帧间隔 99 百分位换算帧率，窗口同 FPS 最近 90 帧。 */
internal fun low1FromStamps(stamps: List<Long>): Int? {
    val recent = stamps.takeLast(90)
    if (recent.size < 20) return null
    val gaps = recent.zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
    if (gaps.size < 19) return null
    val p99 = gaps[((gaps.size * 99 + 99) / 100 - 1).coerceIn(0, gaps.lastIndex)]
    if (p99 <= 0) return null
    val low = 1e9 / p99
    return if (low in 1.0..240.0) Math.round(low).toInt() else null
}

internal fun parseSfLatencyLow1(lines: List<String>): Int? {
    fun col(idx: Int): List<Long> = lines.mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2 || parts.size <= idx) null else parts[idx].toLongOrNull()
    }.filter { it > 0 && it < Long.MAX_VALUE / 2 }.distinct().sorted()
    return low1FromStamps(
        col(1).takeIf { it.size >= 20 } ?: col(0).takeIf { it.size >= 20 } ?: col(2))
}

internal fun parseGfxinfoLow1(lines: List<String>): Int? {
    fun col(idx: Int): List<Long> = lines.mapNotNull { line ->
        val parts = line.trim().split(",")
        if (parts.size <= idx || parts[0].trim() != "0") null
        else parts[idx].trim().toLongOrNull()
    }.filter { it > 0 && it < Long.MAX_VALUE / 2 }.distinct().sorted()
    return low1FromStamps(listOf(13, 12, 2, 8, 16)
        .map { col(it) }.firstOrNull { it.size >= 20 } ?: col(1))
}

/** gfxinfo framestats 备用解析：PROFILEDATA 行第 14 列帧完成时间戳
 * （纳秒单调钟），退第 2 列期望 vsync。HWUI 应用准，纯 SurfaceView
 * 游戏可能没数据——只作 SF 读不到时的备用。 */
internal fun parseGfxinfoFps(lines: List<String>, nowNs: Long): Int? {
    fun col(idx: Int): List<Long> = lines.mapNotNull { line ->
        val parts = line.trim().split(",")
        if (parts.size <= idx || parts[0].trim() != "0") null
        else parts[idx].trim().toLongOrNull()
    }.filter { it > 0 && it < Long.MAX_VALUE / 2 }.distinct().sorted()
    // v0.3.52 兜底加列：帧完成(13)>swapBuffers(12)>vsync(2)>
    // drawStart(8)>gpuCompleted(16)>期望vsync(1)，取新鲜者。
    val cols = listOf(13, 12, 2, 8, 16, 1).map { col(it) }.filter { it.size >= 5 }
    val stamps = cols.firstOrNull { nowNs - it.last() <= 3_000_000_000L }
        ?: cols.firstOrNull() ?: emptyList()
    if (stamps.size < 5) return null
    if (nowNs - stamps.last() > 3_000_000_000L) return 0
    val recent = stamps.takeLast(90)
    val spanSec = (recent.last() - recent.first()) / 1e9
    if (spanSec <= 0.1) return null
    val fps = (recent.size - 1) / spanSec
    return if (fps in 1.0..240.0) Math.round(fps).toInt() else null
}

/** 图层名是否属于某包（纯函数，v0.3.38）：包名必须以完整 token
 * 出现（pkg/活动名、[pkg/…]、VRI-pkg/… 等），不许子串误认——
 * 旧版 contains(pkg) 会把 com.game2 的层认成 com.game 的，
 * 桌面/别的应用层混进来帧率就是别人的。 */
internal fun layerBelongsToPkg(layer: String, pkg: String): Boolean {
    if (pkg.isEmpty() || layer.isEmpty()) return false
    var from = 0
    while (true) {
        val i = layer.indexOf(pkg, from)
        if (i < 0) return false
        val beforeOk = i == 0 || layer[i - 1] in "[- "
        val after = i + pkg.length
        val afterOk = after >= layer.length || layer[after] in "/]#@ "
        if (beforeOk && afterOk) return true
        from = i + 1
    }
}

/** gfxinfo 摘要总帧数（v0.3.52 兜底）：framestats 没数据时
 * `dumpsys gfxinfo <pkg>` 的 Total frames rendered 差分算帧率，
 * HWUI/部分游戏引擎有数。纯函数。 */
internal fun parseGfxinfoTotalFrames(lines: List<String>): Long? =
    lines.firstNotNullOfOrNull { line ->
        if (!line.contains("Total frames rendered")) null
        else line.substringAfter(':').trim().toLongOrNull()
    }?.takeIf { it > 0 }

/** 子进程名解析（v0.3.52 兜底）：游戏渲染常在 pkg:remote 等
 * 子进程，gfxinfo 主包没帧、子进程有。输入 ps 输出行，取
 * 以 pkg: 开头的完整进程名（去重、限 3 个）。纯函数。 */
internal fun parseSubprocessNames(lines: List<String>, pkg: String): List<String> =
    lines.map { it.trim().split(Regex("\\s+")).lastOrNull() ?: "" }
        .filter { it.startsWith("$pkg:") && it.length > pkg.length + 1 }
        .distinct().take(3)

/** 焦点 Activity 解析（v0.3.52 兜底）：SF 图层名不带包名时
 * （只带 Activity 类名），从 dumpsys window 的焦点行拿类名
 * 再去图层列表里找。只认焦点包名与目标包精确相等。纯函数。 */
internal fun parseFocusedActivity(lines: List<String>, pkg: String): String? {
    val re = Regex("([A-Za-z0-9_.]+)/(\\.?[A-Za-z0-9_.$]+)")
    for (line in lines) {
        for (m in re.findAll(line)) {
            if (m.groupValues[1] == pkg) {
                val act = m.groupValues[2]
                return if (act.startsWith(".")) pkg + act else act
            }
        }
    }
    return null
}

/** timestats 解析（纯函数，v0.3.37 学 PerfCat/Scene 链 latency→
 * timestats→gfxinfo 的方法形态）：输入已在 shell 侧 grep 过的
 * layerName/packageName/totalFrames/averageFPS 行。认层以
 * packageName 精确相等为准；packageName 为空时才退 layerName
 * 完整 token 匹配（v0.3.38：packageName 写明是别家——如桌面
 * Launcher——的层绝不许靠层名子串混进来）。取 totalFrames
 * 最大的一层（游戏主层），回 (层名, totalFrames, averageFPS)。
 * averageFPS 是统计开启以来的均值，只作首读；稳态用
 * totalFrames 差分算窗口帧率。 */
internal fun parseTimestats(lines: List<String>, pkg: String): Triple<String, Long, Double>? {
    var layer = ""; var pkgName = ""; var total = -1L; var avg = 0.0
    var best: Triple<String, Long, Double>? = null
    fun flush() {
        val mine = pkgName == pkg ||
            (pkgName.isEmpty() && layerBelongsToPkg(layer, pkg))
        if (total > 0 && mine) {
            if (best == null || total > best!!.second) best = Triple(layer, total, avg)
        }
        layer = ""; pkgName = ""; total = -1; avg = 0.0
    }
    for (raw in lines) {
        val line = raw.trim()
        when {
            line.startsWith("layerName") -> { flush(); layer = line.substringAfter('=').trim() }
            line.startsWith("packageName") -> pkgName = line.substringAfter('=').trim()
            line.startsWith("totalFrames") ->
                total = line.substringAfter('=').trim().toLongOrNull() ?: -1
            line.startsWith("averageFPS") ->
                avg = line.substringAfter('=').trim().toDoubleOrNull() ?: 0.0
        }
    }
    flush()
    return best
}

/**
 * 帧数探针（v0.3.34 建、v0.3.35 修读不到）：常驻一条 su 会话复用，
 * 探一次只是 dumpsys binder 调用，不再每轮 fork su。4 秒一探，
 * 探针慢自动拉长到 16 秒；减负/熔断中全停。只读。
 * v0.3.35 修三处读不到：①图层候选逐个试（旧版只认第一个含
 * SurfaceView 的，常命中 Background 层没帧）；②超时 2 秒在热机
 * （su 最慢 5.3 秒实证）必死循环，拉到 6/4 秒；③SF 全失败退
 * gfxinfo framestats。失败原因进诊断段，下次日志直接定案。
 */
object FpsProbe {
    @Volatile var lastFps: Int? = null
        private set
    @Volatile var lastLow1: Int? = null
        private set
    @Volatile var lastProbeMs: Long = 0
        private set
    @Volatile var intervalMs: Long = 4_000
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var layerName: String? = null
        private set
    private var proc: Process? = null
    private var writer: java.io.BufferedWriter? = null
    private val lines = java.util.concurrent.LinkedBlockingQueue<String>()
    private var layerPkg: String = ""
    private var candidates: List<String> = emptyList()
    private var nextStartAt = 0L
    private var lastOkAt = 0L
    private var failStreak = 0
    private var gfxinfoOnly = false
    private var staleStreak = 0
    // v0.3.36：探针失败快速退避别反复试——旧版封顶 16 秒、每轮
    // SF 试 4 层+gfinfo 全跑，读不到的机器上 dumpsys 每 16 秒
    // 压一轮 binder，正是掉帧嫌疑。现在失败间隔翻倍封顶 120 秒，
    // 连败 6 次停探 5 分钟（切包/成功才醒），gfxinfo 只在每 3 次
    // 失败试一次，候选层只试前 2 个，单命令超时收紧。
    private var totalFail = 0
    private var parkUntil = 0L
    // v0.3.37：timestats 兜底状态。latency 全失败才开启统计
    // （开启本身有轻微系统开销，不常开），关窗时 disable 还原。
    private var gfxinfoTarget = ""
    private var sumPrevTotal = -1L
    private var sumPrevAt = 0L
    private var timestatsOn = false
    private var timestatsOnly = false
    private var tsPrevLayer = ""
    private var tsPrevTotal = -1L
    private var tsPrevAt = 0L
    // v0.3.38：切包代次。在飞探针最长跑 8 秒+，期间切到游戏时
    // onPkgChanged 已清数，但旧探针（探的桌面层）跑完照样把桌面
    // 帧率写回 lastFps——Issue #16「FPS=76 图层=Launcher」正是
    // 这么来的。代次变了，旧探针结果一律作废不写。
    @Volatile private var probeGen = 0
    @Volatile var probePkg: String = ""
        private set
    private fun noteFail(t0: Long, gen: Int) {
        if (gen != probeGen) return // 切包后的旧探针失败不污染新包退避
        totalFail++
        // v0.3.47：退避别把没数拖成分钟级——旧版失败间隔翻倍到
        // 60 秒+连败停探 60 秒，游戏里一次瞬时失败 FPS 就 — 很久
        // （真机实证）。没数时 4 秒重试，有数才拉到 8/16 秒；
        // 连败 12 次才停探 20 秒。常驻会话单探便宜，保底优先。
        intervalMs = when {
            totalFail >= 12 -> {
                parkUntil = SystemClock.uptimeMillis() + 20_000
                20_000L
            }
            lastFps == null -> 4_000L
            else -> minOf(16_000L, maxOf(8_000L, intervalMs * 2))
        }
        lastProbeMs = SystemClock.uptimeMillis() - t0
        RootShell.noteExternal("FPS探针", lastProbeMs)
        if (lastOkAt != 0L && SystemClock.uptimeMillis() - lastOkAt > 30_000) lastFps = null
    }

    private fun ensureProc(): Boolean {
        if (proc?.isAlive == true && writer != null) return true
        if (SystemClock.uptimeMillis() < nextStartAt) {
            lastError = "su会话退避中"
            return false
        }
        return try {
            lines.clear()
            val pr = ProcessBuilder("su").redirectErrorStream(true).start()
            proc = pr
            writer = pr.outputStream.bufferedWriter()
            Thread {
                try {
                    pr.inputStream.bufferedReader().forEachLine { lines.put(it) }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; name = "jitiao-fps-reader"; start() }
            true
        } catch (e: Exception) {
            lastError = "su会话起不来:${e.javaClass.simpleName}"
            nextStartAt = SystemClock.uptimeMillis() + 30_000
            false
        }
    }

    private fun runCmd(cmd: String, timeoutMs: Long, cap: Int = 800): List<String>? {
        val w = writer ?: return null
        lines.clear()
        return try {
            w.write(cmd + "\necho JM_FPS_END\n")
            w.flush()
            val out = mutableListOf<String>()
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            while (true) {
                val remain = deadline - SystemClock.uptimeMillis()
                if (remain <= 0) return null
                val line = lines.poll(remain, java.util.concurrent.TimeUnit.MILLISECONDS)
                    ?: return null
                if (line.trim() == "JM_FPS_END") break
                // 超量只丢弃不存，但必须读到标记防会话错位
                if (out.size < cap) out += line
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun killProc() {
        try { writer?.close() } catch (_: Exception) {}
        try { proc?.destroyForcibly() } catch (_: Exception) {}
        proc = null; writer = null
        nextStartAt = SystemClock.uptimeMillis() + 5_000
    }

    /** 图层候选排序（v0.3.37 按 Scene 工具箱方法形态重排，只学
     * 方法不搬码）：Android 12+ 游戏帧在 BLAST 子层
     * （SurfaceView[pkg/act]@0(BLAST)#id），父层与 Activity 容器层
     * 无帧——旧版只认 startsWith SurfaceView 且只试前 2 层，父层
     * 排在 BLAST 前时永远试不到真层，正是 888 机 SF无帧的根因。
     * 排序：SurfaceView BLAST > VRI BLAST > 任意 BLAST >
     * SurfaceView > 窗口层 > 其余；Background/Dim/Blur/Snapshot
     * 等无帧层排除。--list 新格式 RequestedLayerState{名 ...} 剥壳，
     * --latency 必须传完整层名（含 #id），剥壳后整名传。 */
    private fun rankLayers(list: List<String>, pkg: String, token: String = pkg): List<String> {
        fun unwrap(raw: String): String {
            var t = raw.trim()
            if (t.startsWith("RequestedLayerState{")) {
                t = t.removePrefix("RequestedLayerState{")
                // 名后跟 parentId= 等属性，层名本身不含空格（旧式
                // "SurfaceView - pkg/act#0" 含空格，只在有属性标记时切）
                val cut = t.indexOf(" parentId=")
                if (cut > 0) t = t.substring(0, cut)
                t = t.removeSuffix("}").trim()
            }
            return t
        }
        val cands = list.map { unwrap(it) }.filter {
            layerBelongsToPkg(it, token) && !it.contains("Background") &&
                !it.contains("Dim") && !it.contains("Blur") &&
                !it.contains("Snapshot") && !it.contains("Splash")
        }.distinct()
        fun score(s: String): Int = when {
            s.contains("SurfaceView") && s.contains("(BLAST)") -> 0
            s.startsWith("VRI-") && s.contains("(BLAST)") -> 1
            s.contains("(BLAST)") -> 2
            s.contains("SurfaceView") -> 3
            s.contains("/") && !s.contains(" ") -> 4
            else -> 5
        }
        return cands.sortedBy { score(it) }
    }

    /** timestats 兜底探一次：未开启先 -clear -enable 并等下一轮
     * （刚开启没数据）；已开启 dump 后 shell 侧 grep 只回四类行，
     * 防全层直方图把输出撑爆截断。差分算窗口帧率，首读用
     * averageFPS。成功记 timestatsOnly，下轮直走此路。 */
    private fun probeTimestats(pkg: String, t0: Long, gen: Int): Int? {
        if (!timestatsOn) {
            val r = runCmd("dumpsys SurfaceFlinger --timestats -clear -enable", 3_000)
            if (r == null) { killProc(); return null }
            timestatsOn = true
            tsPrevTotal = -1; tsPrevLayer = ""
            lastError = "timestats已开启，等下一轮数据"
            return null
        }
        val out = runCmd(
            "dumpsys SurfaceFlinger --timestats -dump | grep -E 'layerName|packageName|totalFrames|averageFPS'",
            4_000)
        if (out == null) { killProc(); return null }
        val hit = parseTimestats(out, pkg) ?: run {
            lastError = "timestats无此包层(行数=${out.size})"
            return null
        }
        val (layer, total, avg) = hit
        val now = SystemClock.uptimeMillis()
        val fps: Int? = if (layer == tsPrevLayer && tsPrevTotal in 0 until total &&
            now - tsPrevAt in 1_000..30_000) {
            val f = (total - tsPrevTotal) * 1000.0 / (now - tsPrevAt)
            if (f in 1.0..240.0) Math.round(f).toInt() else null
        } else if (avg in 1.0..240.0) Math.round(avg).toInt() else null
        tsPrevLayer = layer; tsPrevTotal = total; tsPrevAt = now
        if (fps == null || fps <= 0) {
            lastError = "timestats层=$layer 总帧=$total 均值=$avg 暂无窗口数据"
            return null
        }
        if (gen != probeGen) return null // 已切包，旧层结果作废
        layerName = "timestats:$layer"
        timestatsOnly = true
        return ok(fps, t0, gen)
    }

    /** 探一次帧率；减负/熔断中返回 null 且不起任何 root 活动。 */
    @Synchronized
    fun probe(pkg: String): Int? {
        if (pkg.isEmpty()) { lastError = "前台包为空"; return null }
        // 切包清旧数（入口兜底：show 的 onPkgChanged 漏掉时也清，
        // 旧包帧率/图层名绝不许挂到新包头上显示）
        if (probePkg != pkg) {
            probeGen++
            lastFps = null; lastLow1 = null; layerName = null; lastError = ""; lastOkAt = 0
            candidates = emptyList(); layerPkg = ""
            gfxinfoOnly = false; timestatsOnly = false
            gfxinfoTarget = ""; sumPrevTotal = -1; sumPrevAt = 0
            tsPrevTotal = -1; tsPrevLayer = ""
            staleStreak = 0; totalFail = 0; parkUntil = 0L
            intervalMs = 4_000L
            probePkg = pkg
        }
        val gen = probeGen
        if (SystemClock.uptimeMillis() < parkUntil) {
            lastError = "探针连败停探中(剩${(parkUntil - SystemClock.uptimeMillis()) / 1000}秒)"
            return null
        }
        // v0.3.46：减负/熔断不再一刀切停探——FPS 没数时照探保底
        // （8 秒一探、常驻会话），有数且新鲜才暂停减负
        if ((RootShell.suCoolingDown() || RootShell.shedding()) &&
            lastFps != null && SystemClock.uptimeMillis() - lastOkAt <= 20_000) {
            lastError = "减负/熔断暂停探针"
            return null
        }
        if (!RootShell.hasRoot()) { lastError = "无root"; return null }
        if (!ensureProc()) return null
        val t0 = SystemClock.uptimeMillis()
        if (gfxinfoOnly && layerPkg == pkg) {
            val target = gfxinfoTarget.ifEmpty { pkg }
            val gi = runCmd("dumpsys gfxinfo $target framestats", 3_000)
            if (gi == null) killProc() // 超时会话错位，必须重建
            val gfps = gi?.let { parseGfxinfoFps(it, System.nanoTime()) }
            if (gfps != null && gfps > 0) {
                layerName = "gfxinfo:$target"
                return ok(gfps, t0, gen, parseGfxinfoLow1(gi))
            }
            gfxinfoOnly = false; gfxinfoTarget = ""
            candidates = emptyList()
        }
        if (timestatsOnly && layerPkg == pkg) {
            probeTimestats(pkg, t0, gen)?.let { return it }
            // timestats 断了就回 latency 全链重找，不锁死一条路
            timestatsOnly = false
            candidates = emptyList()
        }
        // v0.3.47：没数时每轮重列图层——游戏重建 Surface（切场景/
        // 旋转/登录 SDK）后旧候选全是死层，缓存着试只会一直 —。
        // shell 侧先 grep 包名，全层列表几百上千行不再被 800 行截断。
        if (layerPkg != pkg || candidates.isEmpty() || lastFps == null) {
            val list = runCmd(
                "dumpsys SurfaceFlinger --list | grep -F '$pkg'", 4_000, cap = 2_000)
            if (list == null) {
                lastError = "SF图层列表超时/无输出"
                killProc(); noteFail(t0, gen); return null
            }
            candidates = rankLayers(list, pkg)
            layerPkg = pkg
            layerName = null
            if (candidates.isEmpty()) {
                // v0.3.52 兜底找层：层名只带 Activity 类名不带包名时，
                // 先拿焦点 Activity 再按类名 grep 图层列表。
                val focus = runCmd(
                    "dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'", 3_000)
                val act = focus?.let { parseFocusedActivity(it, pkg) }
                if (act != null) {
                    val byAct = runCmd(
                        "dumpsys SurfaceFlinger --list | grep -F '$act'", 4_000, cap = 2_000)
                    if (byAct != null) candidates = rankLayers(byAct, pkg, act)
                }
                if (candidates.isEmpty()) {
                    lastError = "图层列表无此包（共${list.size}层）"
                }
            }
        }
        var staleZero: Int? = null
        var tried = 0
        for (cand in candidates.take(6)) {
            // 单轮总预算 8 秒：超时放弃剩余候选，不占空比打满
            if (SystemClock.uptimeMillis() - t0 > 8_000) break
            tried++
            // v0.3.52 兜底变体：个别 ROM --latency 只认去掉 #id 的层名
            val names = listOf(cand, cand.replace(Regex("#\\d+$"), "")).distinct()
            var out: List<String>? = null
            for (name in names) {
                val layer = name.replace("'", "'\\''")
                out = runCmd("dumpsys SurfaceFlinger --latency '$layer'", 3_000)
                if (out == null) break
                if (parseSfLatencyFps(out, System.nanoTime()) != null) break
            }
            if (out == null) {
                lastError = "SF latency超时 图层=$cand"
                killProc()
                candidates = emptyList()
                noteFail(t0, gen)
                return null
            }
            val fps = parseSfLatencyFps(out, System.nanoTime())
            if (fps != null && fps > 0) {
                if (gen != probeGen) return null // 已切包，旧层结果作废
                layerName = cand
                staleStreak = 0
                // 赢家晋升首位，下轮不白试死层
                candidates = listOf(cand) + candidates.filter { it != cand }
                return ok(fps, t0, gen, parseSfLatencyLow1(out))
            }
            if (fps == 0) staleZero = 0
            lastError = "图层无新帧 图层=$cand 行数=${out.size}"
        }
        // SF 全失败：先 timestats 兜底（认 packageName，不靠猜层名，
        // Scene/PerfCat 同链），再轮到 gfxinfo
        probeTimestats(pkg, t0, gen)?.let { return it }
        val tsJustOn = timestatsOn && lastError.startsWith("timestats已开启")
        // v0.3.47：gfxinfo 不再每 3 轮才试——没数时每轮都试，
        // timestats 刚开启那轮也靠它垫数，不白等一轮。
        if (!tsJustOn && lastFps != null && totalFail % 3 != 2) {
            lastError = "SF无帧(试${tried}层)，gfxinfo本轮跳过"
            if (++failStreak >= 3) { candidates = emptyList(); failStreak = 0 }
            noteFail(t0, gen)
            return null
        }
        val gi = runCmd("dumpsys gfxinfo $pkg framestats", 3_000)
        if (gi == null) {
            lastError = "SF无帧(试${tried}层)+gfxinfo超时"
            killProc()
            candidates = emptyList()
            noteFail(t0, gen)
            return null
        }
        val gfps = parseGfxinfoFps(gi, System.nanoTime())
        if (gfps != null && gfps > 0) {
            if (gen != probeGen) return null // 已切包，旧结果作废
            layerName = "gfxinfo备用"
            gfxinfoOnly = true // SF 不通记住，下轮直走 gfxinfo
            return ok(gfps, t0, gen, parseGfxinfoLow1(gi))
        }
        // v0.3.52 再加两路兜底（只在前面全没数时跑，防占空比）：
        // ①子进程 gfxinfo framestats（渲染在 pkg:remote 等子进程）
        // ②gfxinfo 摘要 Total frames rendered 差分（需两轮样本）
        if (SystemClock.uptimeMillis() - t0 <= 12_000) {
            val ps = runCmd("ps -A -o NAME | grep -F '$pkg:'", 3_000, cap = 50)
            val subs = ps?.let { parseSubprocessNames(it, pkg) } ?: emptyList()
            for (sub in subs) {
                if (SystemClock.uptimeMillis() - t0 > 14_000) break
                val sgi = runCmd("dumpsys gfxinfo $sub framestats", 3_000) ?: continue
                val sfps = parseGfxinfoFps(sgi, System.nanoTime())
                if (sfps != null && sfps > 0) {
                    if (gen != probeGen) return null
                    layerName = "gfxinfo子进程:$sub"
                    gfxinfoOnly = true; gfxinfoTarget = sub; layerPkg = pkg
                    return ok(sfps, t0, gen, parseGfxinfoLow1(sgi))
                }
            }
            val sum = runCmd(
                "dumpsys gfxinfo $pkg | grep -m 1 'Total frames rendered'", 3_000)
            val total = sum?.let { parseGfxinfoTotalFrames(it) }
            if (total != null) {
                val now = SystemClock.uptimeMillis()
                val prevTotal = sumPrevTotal; val prevAt = sumPrevAt
                sumPrevTotal = total; sumPrevAt = now
                if (prevTotal in 1 until total && now - prevAt in 1_000..30_000) {
                    val f = (total - prevTotal) * 1000.0 / (now - prevAt)
                    if (f in 1.0..240.0) {
                        if (gen != probeGen) return null
                        layerName = "gfxinfo总帧差分"
                        return ok(Math.round(f).toInt(), t0, gen)
                    }
                } else {
                    lastError = "gfxinfo总帧已记首样本，等下一轮差分"
                }
            }
        }
        lastError = if (tsJustOn) "timestats已开启，等下一轮数据"
            else if (lastError.startsWith("gfxinfo总帧已记")) lastError
            else "SF无帧(试${tried}层)+gfxinfo无帧(行数=${gi.size})"
        if (staleZero != null) {
            if (gen != probeGen) return null // 已切包，旧结果作废
            // 陈旧 0 不算成功：连续 3 次清候选重找（游戏重建 Surface 后旧层永陈旧）
            lastFps = 0
            if (++staleStreak >= 3) { candidates = emptyList(); staleStreak = 0 }
            noteFail(t0, gen)
            return 0
        }
        // 连续失败清候选重找图层；旧帧率超 20 秒清掉不装活
        if (++failStreak >= 3) { candidates = emptyList(); failStreak = 0 }
        noteFail(t0, gen)
        return null
    }

    private fun ok(fps: Int, t0: Long, gen: Int, low1: Int? = null): Int? {
        if (gen != probeGen) return null // 切包后旧探针结果作废，不写桌面帧率
        lastFps = fps
        lastLow1 = low1 // v0.3.46 陈旧清零：本轮没算出 Low1 就显 —，不挂旧数
        lastOkAt = SystemClock.uptimeMillis()
        failStreak = 0
        totalFail = 0
        parkUntil = 0L
        lastError = ""
        lastProbeMs = SystemClock.uptimeMillis() - t0
        RootShell.noteExternal("FPS探针", lastProbeMs)
        // 成功直接回落（旧版相对增减，退避到 120 秒后永不回 4 秒）
        intervalMs = if (lastProbeMs > 700) 8_000L else 4_000L // v0.3.47 赢家层单命令便宜，4 秒一探数更跟手
        return fps
    }

    fun onPkgChanged() {
        // v0.3.38 切包清旧数：代次递增作废在飞探针，帧率/图层名/
        // 错误全清，桌面层的名字和数都不许带进游戏
        probeGen++
        probePkg = ""
        lastFps = null
        lastLow1 = null
        layerName = null
        lastError = ""
        lastOkAt = 0
        candidates = emptyList()
        layerPkg = ""
        gfxinfoOnly = false
        gfxinfoTarget = ""; sumPrevTotal = -1; sumPrevAt = 0
        staleStreak = 0
        totalFail = 0
        parkUntil = 0L
        intervalMs = 4_000L
        timestatsOnly = false
        tsPrevTotal = -1; tsPrevLayer = ""
    }

    /** 前台是桌面：桌面层帧率不算游戏帧率，清数停探（v0.3.38）。 */
    fun onDesktop() {
        probeGen++
        probePkg = ""
        lastFps = null
        lastLow1 = null
        layerName = null
        lastOkAt = 0
        candidates = emptyList()
        layerPkg = ""
        gfxinfoOnly = false
        gfxinfoTarget = ""; sumPrevTotal = -1; sumPrevAt = 0
        timestatsOnly = false
        tsPrevTotal = -1; tsPrevLayer = ""
        // v0.3.39：桌面清数一并清停探/退避（旧版不清，桌面攒的
        // 停探 300 秒带进游戏，探针不恢复，Issue #17）
        staleStreak = 0; failStreak = 0; totalFail = 0; parkUntil = 0L
        intervalMs = 4_000L
        lastError = "前台是桌面，不测游戏帧率"
    }

    @Volatile private var lastWakeAt = 0L

    /** 回到游戏前台唤醒探针：停探/退避立即清零（30 秒节流，
     *  防窗口事件风暴把退避刷没）。切包走 onPkgChanged 全清，
     *  同包回前台（弹窗/切 Activity）靠这里恢复。 */
    fun wake() {
        val now = SystemClock.uptimeMillis()
        if (now - lastWakeAt < 5_000) return
        if (parkUntil <= now && totalFail == 0) return
        lastWakeAt = now
        parkUntil = 0L; totalFail = 0; failStreak = 0
        intervalMs = 4_000L
        if (lastError.startsWith("探针连败") || lastError.startsWith("前台是桌面")) {
            lastError = ""
        }
    }

    fun close() {
        // 非阻塞：探针可能堵十几秒，藏窗在主线程绝不等锁
        probeGen++
        probePkg = ""
        lastFps = null
        lastLow1 = null
        layerName = null
        Thread {
            synchronized(this) {
                // 关窗还原：timestats 是全局统计，开了必须关回去
                if (timestatsOn) {
                    try {
                        writer?.write("dumpsys SurfaceFlinger --timestats -disable\n")
                        writer?.flush()
                    } catch (_: Exception) {}
                    timestatsOn = false
                }
                timestatsOnly = false
                tsPrevTotal = -1; tsPrevLayer = ""
                try { writer?.write("exit\n"); writer?.flush() } catch (_: Exception) {}
                killProc()
                layerName = null; layerPkg = ""; candidates = emptyList()
                gfxinfoOnly = false; staleStreak = 0
            }
        }.apply { isDaemon = true; start() }
    }
}

/**
 * 悬浮窗面板（v0.3.34 重构，学 Scene 类监测窗做法只学方法）：
 * 单个原生 View + Canvas 直绘，固定尺寸预测量，更新只 invalidate
 * 不触发 measure/layout；软件层绘制避开 HWUI 管线；文字恒不透明、
 * 底色半透明可调。旧版 LinearLayout+3 TextView 每轮 setText 都
 * 走一遍测量布局，是掉帧嫌疑之一。
 */
private class OverlayView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val scaled = ctx.resources.displayMetrics.scaledDensity
    // v0.3.45：字体弄小、紧凑收窄（13sp→10.5sp，段内边距/缝/条高同收）
    private val segPadH = 6 * density
    private val segGap = 2 * density
    private val barH = 22 * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10.5f * scaled
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    /** 一段浅底里的一截彩字（v0.3.48 定版预览：紧凑版浅底）。 */
    data class Span(val text: String, val color: Int)

    private var segments: List<List<Span>> = emptyList()
    private var alphaPercent = 80

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

    fun setSegments(newSegments: List<List<Span>>) {
        if (newSegments == segments) return
        val oldW = barWidth(segments)
        segments = newSegments
        // 核数/位数让实际宽超过模板时重测窗宽，防长条被裁
        if (kotlin.math.abs(barWidth(segments) - oldW) > 1f) requestLayout()
        invalidate()
    }

    private fun barWidth(segs: List<List<Span>>): Float {
        val use = if (segs.isEmpty()) template else segs
        return use.indices.sumOf {
            maxOf(segWidth(template.getOrElse(it) { use[it] }), segWidth(use[it])).toDouble()
        }.toFloat() + segGap * (use.size - 1).coerceAtLeast(0)
    }

    fun setAlphaPercent(p: Int) {
        if (p == alphaPercent) return
        alphaPercent = p
        invalidate()
    }

    private fun segWidth(spans: List<Span>): Float =
        segPadH * 2 + spans.sumOf { paint.measureText(it.text).toDouble() }.toFloat()

    // 固定尺寸模板：数值位数变化不改窗大小（防跳动/重布局）。
    // v0.3.49 妹妹定版预览 1:1：FPS | CPU 温度 占用 频率 |
    // 编号+逐核频率 | GPU 温度 占用 频率 | 内存，一长条置顶。
    private val template: List<List<Span>> = listOf(
        listOf(Span("FPS ", 0), Span("120", 0)),
        listOf(Span("CPU ", 0), Span("100°C ", 0), Span("100% ", 0), Span("3.0GHz", 0)),
        listOf(Span("0 800MHz 1 800MHz 2 800MHz 3 800MHz 4 800MHz 5 800MHz 6 800MHz 7 800MHz", 0)),
        listOf(Span("GPU ", 0), Span("100°C ", 0), Span("100% ", 0), Span("1500MHz", 0)),
        listOf(Span("内存 ", 0), Span("16.0/16G", 0))
    )

    private var shrink = 1f
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // v0.3.46 横条收缩：竖屏/小屏超宽时整体横向缩放塞进屏宽，不裁段
        val want = barWidth(segments)
        val cap = resources.displayMetrics.widthPixels.toFloat()
        shrink = if (want > cap && cap > 0) cap / want else 1f
        setMeasuredDimension((want * shrink).toInt(), barH.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        if (shrink < 1f) canvas.scale(shrink, 1f)
        val alpha = (alphaPercent.coerceIn(20, 100) * 255 / 100)
        // 浅灰蓝底分段（v0.3.49 定版预览）：灰蓝交替，配白标签/白频率
        val segBgs = intArrayOf(0x5E7F95, 0x55748C, 0x5E7F95, 0x55748C, 0x5E7F95)
        val fm = paint.fontMetrics
        val baseline = barH / 2f - (fm.ascent + fm.descent) / 2f
        var x = 0f
        segments.forEachIndexed { i, spans ->
            val w = maxOf(segWidth(template.getOrElse(i) { spans }), segWidth(spans))
            rect.set(x, 0f, x + w, barH)
            segPaint.color = (alpha shl 24) or (segBgs.getOrElse(i) { 0 })
            canvas.drawRect(rect, segPaint)
            // 段内文字居中（模板宽固定，位数少时不偏左）
            val textW = spans.sumOf { paint.measureText(it.text).toDouble() }.toFloat()
            var tx = x + (w - textW) / 2f
            for (span in spans) {
                paint.color = span.color
                canvas.drawText(span.text, tx, baseline, paint)
                tx += paint.measureText(span.text)
            }
            x += w + segGap
        }
    }
}

/**
 * 监测悬浮窗：只读显示 GPU 真频 / CPU 频率 / GPU·CPU 温度 + 一行
 * 极调自己的档位与后端。1 秒一采样（极播 HUD 的节奏），只在窗口
 * 显示期间采样，关窗即停线程停读。不做曲线、不做统计、不落库。
 * 可拖动；不抢焦点。
 */
class MonitorOverlay(private val service: SchedService) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var root: OverlayView? = null
    @Volatile private var fgPkg: String = ""
    @Volatile private var lastFpsAt: Long = 0
    @Volatile private var lastReading: MonitorSampler.Reading? = null
    private var params: WindowManager.LayoutParams? = null
    private var sampler: MonitorSampler? = null
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    @Volatile private var running = false
    @Volatile private var loopGen = 0
    // v0.3.31 悬浮窗消失自愈：期望显示与实际挂载分开记。系统移除窗口/
    // addView 失败后旧版只更新游离 View、永不重挂，同包事件又被去重挡住，
    // 于是「随时消失且不回来」。现在每秒采样顺带核挂载，掉了自动重建（退避防刷）。
    @Volatile var desiredVisible = false
        private set
    @Volatile var rebuilds = 0
        private set
    @Volatile var lastError: String = ""
        private set
    private var attachBackoffMs = 5_000L
    private var nextAttachAt = 0L
    private var lastAttachAt = 0L
    private var attachWindowStart = 0L
    private var attachWindowCount = 0
    @Volatile var sampleIntervalMs = 2_000L
        private set
    // v0.3.33：采样心跳+最近隐藏原因+窗口类型进诊断，消失能定案
    @Volatile var lastSampleAt = 0L
        private set
    @Volatile var lastHideReason: String = ""
        private set
    @Volatile private var lastStatus: String = ""
    @Volatile private var lastAlpha: Int = 80
    // v0.3.38：桌面（HOME）包名缓存。手动模式窗在桌面也显示，
    // 但桌面层帧率不算游戏帧率——前台是桌面就不探、清旧数，
    // 免得把 Launcher 的 76 帧挂到游戏头上（Issue #16）。
    @Volatile private var homePkg: String? = null
    private fun isHomePkg(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        val cached = homePkg
        if (cached != null) return pkg == cached
        val resolved = runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            service.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        }.getOrNull() ?: ""
        homePkg = resolved
        return pkg == resolved
    }
    @Volatile private var touchThrough: Boolean = true

    val attached: Boolean get() = root?.parent != null
    val sampling: Boolean get() = running

    fun diag(): String =
        "悬浮窗：期望显示=$desiredVisible 已挂载=$attached 采样运行=$running 重建次数=$rebuilds 显示间隔=${sampleIntervalMs}ms root批读间隔=${sampler?.rootBatchIntervalMs ?: 15000}ms 距上次root批读=${sampler?.lastRootBatchAt?.takeIf { it != 0L }?.let { "${(System.currentTimeMillis() - it) / 1000}秒" } ?: "-"}" +
            " 窗口类型=${if (params?.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) "无障碍" else "悬浮"}" +
            " 距上次采样=${if (lastSampleAt == 0L) "-" else "${(SystemClock.uptimeMillis() - lastSampleAt) / 1000}秒"}" +
            " FPS=${FpsProbe.lastFps ?: "-"} 探针包=${FpsProbe.probePkg.ifEmpty { "-" }} 探针=${FpsProbe.intervalMs}ms/${FpsProbe.lastProbeMs}ms 图层=${FpsProbe.layerName ?: "-"}" +
            (if (FpsProbe.lastError.isEmpty()) "" else " FPS原因=${FpsProbe.lastError}") +
            (if (lastHideReason.isEmpty()) "" else " 最近隐藏=$lastHideReason") +
            if (lastError.isEmpty()) "" else " 最近挂载错误=$lastError"

    /** 主线程调用：期望显示但没挂上就重挂。v0.3.33 放宽 v0.3.32 的
     *  过严限频（10 秒间隔+3 次/分退避 30 秒，用户感知就是消失半分钟
     *  不回来）：两次重建至少隔 3 秒；60 秒内重建 ≥5 次退避 15 秒；
     *  挂载失败退避 3→6→12→15 秒封顶。自愈不许变风暴，也不能装死。
     *  悬浮权限被收/挂载被拒时自动降级无障碍窗口类型再挂一次——
     *  无障碍窗不依赖悬浮权限，服务在窗就在。 */
    private fun ensureAttached() {
        if (!desiredVisible) return
        val panel = root ?: return
        if (panel.parent != null) return
        val now = SystemClock.uptimeMillis()
        if (now < nextAttachAt) return
        if (lastAttachAt != 0L && now - lastAttachAt < 3_000) {
            nextAttachAt = lastAttachAt + 3_000
            return
        }
        if (now - attachWindowStart > 60_000) {
            attachWindowStart = now; attachWindowCount = 0
        }
        if (attachWindowCount >= 5) {
            nextAttachAt = now + 15_000
            attachWindowStart = now; attachWindowCount = 0
            lastError = "重建过频，退避15秒"
            return
        }
        // 没悬浮权限直接走无障碍窗，别拿必失败的 APPLICATION_OVERLAY 硬试
        if (!Settings.canDrawOverlays(service)) {
            params?.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
        try {
            wm.addView(panel, params)
            rebuilds++
            attachWindowCount++
            lastAttachAt = now
            lastError = ""
            attachBackoffMs = 3_000L
        } catch (e: Exception) {
            // 悬浮窗类型被拒：降级无障碍窗立刻重试一次
            if (params?.type != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
                params?.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                try {
                    wm.addView(panel, params)
                    rebuilds++
                    attachWindowCount++
                    lastAttachAt = now
                    lastError = "悬浮窗挂载被拒，已降级无障碍窗"
                    attachBackoffMs = 3_000L
                    return
                } catch (_: Exception) {
                }
            }
            lastError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(120)
            nextAttachAt = now + attachBackoffMs
            attachBackoffMs = minOf(attachBackoffMs * 2, 15_000L)
        }
    }

    private fun makeLoop(gen: Int) = object : Runnable {
        override fun run() {
            if (!running || gen != loopGen) return
            try {
                // v0.3.36：心跳在采样开始打点——旧版全跑完才打，
                // 单轮慢（批读排队+探针）必超停摆阈值自激重启
                lastSampleAt = SystemClock.uptimeMillis()
                val r = try {
                    sampler?.sample()
                } catch (_: Exception) {
                    null
                }
                // 帧数探针与采样同线程串行（常驻 su 会话，4 秒一探，
                // 减负/熔断中探针内部直接跳过，不加重掉帧）
                if (SystemClock.uptimeMillis() - lastFpsAt >= FpsProbe.intervalMs) {
                    runCatching { FpsProbe.probe(fgPkg) }
                    lastFpsAt = SystemClock.uptimeMillis() // 间隔从探针结束起算
                }
                lastSampleAt = SystemClock.uptimeMillis()
                mainHandler.post {
                    if (running) {
                        ensureAttached()
                        render(r)
                    }
                }
            } catch (_: Exception) {
                // 采样/渲染任何异常都不许杀死循环，下一轮继续（自愈前提）
            } finally {
                // v0.3.34 两级采样：显示轮常态 2 秒（直读，不起 su；
                // root 批读在采样器内 15 秒一轮）；减负/熔断中显示轮
                // 拉到 4 秒、root 批读全停。窗消失自愈靠每轮
                // ensureAttached+看门狗 10 秒重判，最迟约 10 秒回来
                // （减负期同口径，自愈不走 root）。
                sampleIntervalMs = when {
                    RootShell.suCoolingDown() || RootShell.shedding() -> 4_000L
                    else -> 2_000L
                }
                if (running && gen == loopGen) worker?.postDelayed(this, sampleIntervalMs)
            }
        }
    }

    private fun dp(v: Int): Int = (v * service.resources.displayMetrics.density).toInt()

    /** 点击穿透：FLAG_NOT_TOUCHABLE 全穿透不挡游戏；关=可拖动。 */
    private fun applyTouchFlags() {
        val p = params ?: return
        val want = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            if (touchThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0
        if (p.flags != want) {
            p.flags = want
            val panel = root
            if (panel != null && panel.parent != null) {
                runCatching { wm.updateViewLayout(panel, p) }
            }
        }
    }

    private fun buildView() {
        // v0.3.34 重构：单 View Canvas 直绘、固定尺寸，更新只重绘
        // 不走测量布局；窗口不抢焦点、不模态，合成负担压到最低。
        val panel = OverlayView(service)
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            // v0.3.42 默认位置屏幕上方居中；v0.3.45 置顶贴边 y=0
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        panel.setOnTouchListener { _, ev ->
            val p = params ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = p.x; startY = p.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dm = service.resources.displayMetrics
                    // CENTER_HORIZONTAL 下 x 是相对居中的偏移，向右拖为正
                    p.x = (startX + (ev.rawX - downX).toInt())
                        .coerceIn(-dm.widthPixels / 2, dm.widthPixels / 2)
                    p.y = (startY + (ev.rawY - downY).toInt()).coerceIn(0, dm.heightPixels - dp(60))
                    if (root != null) runCatching { wm.updateViewLayout(panel, p) }
                    true
                }
                else -> false
            }
        }
        root = panel
    }

    /** 必须在主线程调用（无障碍事件与广播都在主线程）。
     *  alphaPercent=底色不透明度百分比；文字恒不透明+黑阴影，调淡底色也不糊字。 */
    fun show(status: String, alphaPercent: Int = 80, pkg: String = "", touchThrough: Boolean = true) {
        // 只有从隐藏切到显示才清重建退避；已期望显示时切应用事件
        // 反复叫 show 不许清退避，否则重建限频被事件风暴绕过
        if (!desiredVisible) nextAttachAt = 0L
        desiredVisible = true
        lastStatus = status
        lastAlpha = alphaPercent
        if (pkg.isNotEmpty() && isHomePkg(pkg)) {
            // 前台桌面：清旧数停探，fgPkg 置空探针入口直接跳过
            if (fgPkg.isNotEmpty()) FpsProbe.onDesktop()
            fgPkg = ""
        } else {
            if (pkg.isNotEmpty() && pkg != fgPkg) FpsProbe.onPkgChanged()
            if (pkg.isNotEmpty()) {
                fgPkg = pkg
                FpsProbe.wake() // 同包回前台也恢复停探（节流内）
            }
        }
        this.touchThrough = touchThrough
        if (root == null) buildView()
        applyTouchFlags()
        root?.setAlphaPercent(alphaPercent)
        render(null)
        ensureAttached()
        if (!running) {
            running = true
            if (sampler == null) sampler = MonitorSampler(service) // v0.3.36 重启保留节流状态
            thread = HandlerThread("jitiao-monitor").apply { start() }
            worker = Handler(thread!!.looper)
            worker!!.post(makeLoop(++loopGen))
        }
    }

    /** 前台切到桌面（自动模式宽限藏窗期间也算）：立刻清帧数停探，
     *  不等 3 秒藏窗——桌面期间显示的必须是 —，不是游戏旧数。 */
    fun noteForeground(pkg: String) {
        if (pkg.isNotEmpty() && isHomePkg(pkg) && fgPkg.isNotEmpty()) {
            FpsProbe.onDesktop()
            fgPkg = ""
        }
    }

    fun hide(reason: String = "隐藏") {
        if (desiredVisible) lastHideReason = reason
        desiredVisible = false
        running = false
        loopGen++
        worker = null
        thread?.quitSafely()
        thread = null
        sampler = null
        FpsProbe.close()
        val panel = root ?: return
        if (panel.parent != null) {
            runCatching { wm.removeView(panel) }
        }
    }

    /** v0.3.33：窗还挂着但采样心跳停了（采样线程死）——重启采样+重挂，
     *  看门狗调用。只在期望显示时动作。 */
    private var lastRestartAt = 0L
    fun restartSampling() {
        if (!desiredVisible) return
        // v0.3.36：60 秒最多重启一次；保留采样器实例（节流状态
        // 不清零，否则每重启一轮批读+普查+HAL dumpsys 全重来）
        val now = SystemClock.uptimeMillis()
        if (now - lastRestartAt < 60_000) return
        lastRestartAt = now
        running = false
        loopGen++
        worker = null
        thread?.quitSafely()
        thread = null
        lastSampleAt = now
        show(lastStatus, lastAlpha, fgPkg, touchThrough)
    }

    private fun render(rIn: MonitorSampler.Reading?) {
        if (rIn != null) lastReading = rIn
        val r = lastReading
        // v0.3.49 妹妹定版预览 1:1：FPS 60 | CPU 49°C 58% 1.2GHz |
        // 0 800MHz 1 800MHz … 7 1.2GHz | GPU 42°C 36% 328MHz | 内存 6.1/11G
        // 编号彩字、频率白字、标签白字、占用保留、浅灰蓝底置顶。
        val label = 0xFFFFFFFF.toInt()          // 标签白字
        val white = 0xFFFFFFFF.toInt()          // 频率白字
        val fps = FpsProbe.lastFps?.toString() ?: "—"
        // 温度缺类兜底：CPU/GPU 温区被挡或 GPU 假温区被抑制时，
        // 用 SoC 温顶上（同 die），不让横条挂 —°C
        val socT = r?.thermals?.get("SoC")
        val cpuT = (r?.thermals?.get("CPU") ?: socT)
            ?.let { "${Math.round(it)}°C" } ?: "—°C"
        val cpuUse = r?.cpuUsage?.let { "$it%" } ?: "—%"
        val cpuFreq = coreMhzText(r?.cpuFreqsKhz?.filterNotNull()?.maxOrNull())
        val gpuT = (r?.thermals?.get("GPU") ?: socT ?: r?.thermals?.get("CPU"))
            ?.let { "${Math.round(it)}°C" } ?: "—°C"
        val gpuUse = r?.gpuUsage?.let { "$it%" } ?: "—%"
        val gpuMhz = r?.gpuFreqMhz?.let { "${it}MHz" } ?: "—MHz"
        val mem = if (r?.memUsedGb != null && r.memTotalGb != null)
            String.format("%.1f/%.0fG", r.memUsedGb, r.memTotalGb) else "—G"
        // 编号 0-7 逐核彩字，频率白字；<1GHz 写 MHz，≥1GHz 写 GHz
        val coreColors = intArrayOf(
            0xFF35C4E8.toInt(), 0xFF3DDC97.toInt(), 0xFFFFD23F.toInt(),
            0xFFFF9F2E.toInt(), 0xFFB388FF.toInt(), 0xFFFF5C8A.toInt(),
            0xFFFF7A59.toInt(), 0xFF4ADE80.toInt()
        )
        val coreSpans = mutableListOf<OverlayView.Span>()
        val cores = r?.cpuFreqsKhz ?: emptyList()
        if (cores.isEmpty()) {
            coreSpans += OverlayView.Span("0 ", coreColors[0])
            coreSpans += OverlayView.Span("—MHz", white)
        } else {
            cores.forEachIndexed { i, khz ->
                val sep = if (i < cores.lastIndex) " " else ""
                coreSpans += OverlayView.Span("$i ", coreColors[i % coreColors.size])
                coreSpans += OverlayView.Span("${coreMhzText(khz)}$sep", white)
            }
        }
        root?.setSegments(
            listOf(
                listOf(
                    OverlayView.Span("FPS ", label),
                    OverlayView.Span(fps, 0xFF4ADE80.toInt())         // 绿
                ),
                listOf(
                    OverlayView.Span("CPU ", label),
                    OverlayView.Span("$cpuT ", 0xFFFFB03A.toInt()),   // 橙温度
                    OverlayView.Span("$cpuUse ", 0xFFFF5C8A.toInt()), // 粉占用
                    OverlayView.Span(cpuFreq, 0xFF35C4E8.toInt())     // 青频率
                ),
                coreSpans,
                listOf(
                    OverlayView.Span("GPU ", label),
                    OverlayView.Span("$gpuT ", 0xFFFFB03A.toInt()),
                    OverlayView.Span("$gpuUse ", 0xFFFF5C8A.toInt()),
                    OverlayView.Span(gpuMhz, 0xFF4ADE80.toInt())      // 绿频率
                ),
                listOf(
                    OverlayView.Span("内存 ", label),
                    OverlayView.Span(mem, 0xFF35C4E8.toInt())         // 青
                )
            )
        )
    }
}

/**
 * 监测窗控制器：手动开关为主；开了自动显示时，给应用配过 GPU 档
 * （= 游戏类应用）进前台自动弹出、退出自动收起。没有悬浮窗权限
 * 就不出窗，只置 permissionMissing 供应用内提示，绝不弹窗打扰。
 */
object GameMonitor {

    private var overlay: MonitorOverlay? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingHide: Runnable? = null

    val desiredVisible: Boolean get() = overlay?.desiredVisible == true
    val attached: Boolean get() = overlay?.attached == true
    /** 采样心跳是否停摆（期望显示+采样运行中+15 秒没新采样）。 */
    val sampleStale: Boolean
        get() {
            val ov = overlay ?: return false
            return ov.desiredVisible && ov.sampling && ov.lastSampleAt != 0L &&
                SystemClock.uptimeMillis() - ov.lastSampleAt > 15_000
        }

    fun restartSampling() {
        overlay?.restartSampling()
    }

    fun diag(): String = (overlay?.diag()
        ?: "悬浮窗：未创建（期望显示=false，进程刚重启或服务未连上）") +
        " 服务存活=${SchedService.alive}"

    fun evaluate(service: SchedService, pkg: String, cfg: SchedStore.Config, screenOff: Boolean) {
        // 总开关关=绝不显示；自动显示只是总开关开时的子选项，不能绕过总开关。
        // 自动显示认「GPU 归管」：只配了 CPU 规则、GPU 按占用率自动的游戏也算，
        // 旧版只认显式 GPU 规则，这类游戏窗永远弹不出/一进就藏。
        val want = !screenOff && pkg != service.packageName && cfg.monitor &&
            (!cfg.monitorAuto || SchedStore.gpuManaged(cfg, pkg))
        if (!want) {
            overlay?.noteForeground(pkg)
            // 关屏/关总开关/回极调自己：立刻藏。其余是切到了没配档的应用——
            // 可能是游戏内登录 SDK、权限弹窗等临时窗口，宽限 3 秒再藏，
            // 期间切回来就取消，治「闪一下就消失」。
            val immediate = screenOff || !cfg.monitor || pkg == service.packageName
            val reason = when {
                screenOff -> "关屏"
                !cfg.monitor -> "监测窗开关关"
                pkg == service.packageName -> "回极调自己"
                else -> "切到没配档应用"
            }
            if (immediate || overlay?.desiredVisible != true) {
                pendingHide?.let { mainHandler.removeCallbacks(it) }
                pendingHide = null
                overlay?.hide(reason)
            } else if (pendingHide == null) {
                val r = Runnable {
                    pendingHide = null
                    overlay?.hide(reason)
                }
                pendingHide = r
                mainHandler.postDelayed(r, 3_000)
            }
            return
        }
        pendingHide?.let { mainHandler.removeCallbacks(it) }
        pendingHide = null
        // v0.3.33：没悬浮权限不再藏窗——降级无障碍窗口照常显示，
        // permissionMissing 只供应用内提示。旧版权限一丢窗就消失不回来。
        val ov = overlay ?: MonitorOverlay(service).also { overlay = it }
        ov.show(service.monitorLine(cfg), cfg.monitorAlpha, pkg, cfg.monitorTouchThrough)
    }

    fun hideAll() {
        pendingHide?.let { mainHandler.removeCallbacks(it) }
        pendingHide = null
        overlay?.hide("关屏")
    }

    fun stop() {
        pendingHide?.let { mainHandler.removeCallbacks(it) }
        pendingHide = null
        overlay?.hide("服务销毁")
        overlay = null
    }
}
