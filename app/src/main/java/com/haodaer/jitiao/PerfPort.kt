package com.haodaer.jitiao

import java.io.File

/**
 * 性能读取层：整段移植自极播（com.haodaer.cinema.core），不另写解析。
 * 出处逐段标注在每块上方的原注释里；与原版的全部差异只有三类：
 *  1. 符号改名：PureParse.calibrateFreqMhz 在本文件内同居，省去前缀；
 *     DiagLog.log 改走极调自己的 MonitorLog（签名一致 (tag, msg)）。
 *  2. RootReader.Batch 是极播的传输结构，这里拆成普通参数
 *     （gpuStatus / gpuFreqByPath / devfreq），函数体逐字不变。
 *  3. gpuFreqMhzFromBatch 里 gpufreq_var_dump 一项改走专用解析器
 *     parseV1RealFreqMhz——极播 sample() 的普查口径对该转储只用
 *     专用解析（通用数值启发式会抓转储尾部的任意数字），属有意偏离，
 *     已记入验证记录。
 * 平台口径：gpufreqv2 机器 GPU 真频只认 gpufreq_status 的
 * FmeterFreq（devfreq 是假数）；高通走 GpuBoost 普查发现的
 * kgsl-3d0 devfreq 节点 + 节点自身频率表校准。读不到一律 null，
 * 界面显示「—」，绝不编造。
 */
object PerfPort {

    // showed stack numbers (never above ~800) for days. On
    // gpufreqv2 devices the ONLY truthful freq source is the
    // FmeterFreq field of gpuStatus, handled separately.
    val GPU_FREQ_PATHS: List<String> = listOf(
        // v0.3.50: gpufreq-v1 (Dimensity 800/1100/1200 class) live
        // freq lives in this debug dump's "(real) freq" field — the
        // sampler extracts it with a dedicated parser. It MUST rank
        // first: on Dimensity 1200 /sys/class/devfreq/gpufreq/cur_freq
        // also exists and reports a parked 350000 forever (dummy
        // governor fiction, same family as the gpufreqv2 devfreq
        // lie). 极播 settles this by census winner (var_dump won
        // 10/10 on Note 10 Pro); 极调 has no census, so presence of
        // var_dump is the v1 gate, mirroring the gpufreqv2 gate.
        "/proc/gpufreq/gpufreq_var_dump",
        "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq",
        "/sys/class/devfreq/gpufreq/cur_freq",
        "/sys/kernel/gpu/gpu_clock"
    )

    // v0.14 thermal-zone classification (DevCheck-style sweep:
    // read every zone's type + temp, bucket by type name, show
    // what's readable, hide what isn't — never fabricate).
    //
    // zone type (raw)                -> class
    //   contains "gpu"               -> GPU   (mtktsgpu, gpu-thermal…)
    //   contains "cpu"/"cluster"/"cpuss" -> CPU (mtktscpu, cpu-thermal…)
    //   contains "skin"/"shell"/"front"  -> 外壳 (skin-thermal…)
    //   contains "soc"/"tsens"/"mtktsap" -> SoC (soc-thermal, tsens…)
    //   contains "battery"/"batt"/"charger"  -> (skipped: BatteryManager owns it)
    //   anything else                -> (skipped)
    // Several zones in one class: the HOTTEST wins (the class is
    // only as cool as its hottest sensor).
    // --------------------------------------------------------------
    fun thermalClassOf(type: String): String? {
        val t = type.lowercase()
        return when {
            t.contains("battery") || t.contains("batt") || t.contains("charger") -> null
            t.contains("gpu") -> "GPU"
            t.contains("cpu") || t.contains("cluster") || t.contains("cpuss") -> "CPU"
            t.contains("skin") || t.contains("shell") || t.contains("front") -> "外壳"
            // v0.15.43: Qualcomm's BCL driver registers the
            // BATTERY percentage as thermal zones named soc /
            // socd — not temperatures at all (kernel-source
            // verified; field cases: soc pinned 99–100 = full
            // battery, socd 20.0 ≈ 20 % charge). Excluded by
            // identity. MTK's soc_max is a genuine LVTS max
            // aggregate and is NOT matched by these exact names.
            t == "soc" || t == "socd" || t.startsWith("bcl") -> null
            t.contains("soc") || t.contains("tsens") || t.contains("mtktsap") -> "SoC"
            else -> null
        }
    }

    /** Zone temps arrive as millidegrees on most SoCs (some use
     * decidegrees or plain degrees); normalize by magnitude and
     * sanity-gate. v0.15.50 (audit F4): an exact "0" is now
     * rejected (a live zone never reports exactly zero; a
     * dead one does, and 0.0 °C used to flow downstream and
     * could help convict a healthy SoC zone), and the top
     * gate drops to 130 (a millidegree 1500 misread as
     * decidegree landed on 150.0 °C; no die zone sustains
     * anywhere near either). Genuine sub-zero readings
     * (a cold battery) still pass. */
    fun parseThermalTemp(raw: String): Float? {
        val f = raw.trim().toFloatOrNull() ?: return null
        if (f == 0f) return null
        val c = when {
            f > 2000f -> f / 1000f
            f > 200f -> f / 10f
            else -> f
        }
        return if (c in -20f..130f) c else null
    }

    /** Fold (type, rawTemp) pairs into class -> hottest °C. */
    fun foldThermals(pairs: List<Pair<String, String>>): Map<String, Float> {
        val out = mutableMapOf<String, Float>()
        for ((type, rawTemp) in pairs) {
            val cls = thermalClassOf(type) ?: continue
            val t = parseThermalTemp(rawTemp) ?: continue
            out[cls] = maxOf(out[cls] ?: t, t)
        }
        return out
    }

    /**
     * v0.14.2 Frozen recipe (proven on this exact device by the
     * Frozen monitor app, which reads the same nodes as root):
     * do NOT let a whole class of zones compete by hottest —
     * the SoC vendor's OWN zones are decisive. After the fold,
     * the first zone (in enumeration order) whose type carries
     * the vendor prefix OVERRIDES its class: CPU ← mtktscpu
     * (else any cpu… prefix), SoC ← soc_max (else soc…),
     * GPU ← mtktsgpu (else gpu…). Zone types are stable per
     * device, so the lock lands on the same zone every sample;
     * the direct path additionally caches the zone enumeration
     * itself (thermalZones), which is the path-level cache.
     */
    fun lockThermals(
        pairs: List<Pair<String, String>>,
        folded: Map<String, Float>
    ): Map<String, Float> {
        if (pairs.isEmpty()) return folded
        val out = folded.toMutableMap()
        fun firstByPrefix(vararg prefixes: String): Float? {
            for ((type, raw) in pairs) {
                val t = type.lowercase()
                // v0.15.43: never lock onto a BCL battery-% zone
                // (see thermalClassOf) — the bare "soc" prefix
                // would otherwise grab soc/socd on Qualcomm.
                if (t == "soc" || t == "socd" || t.startsWith("bcl")) continue
                if (prefixes.any { t.startsWith(it) }) {
                    parseThermalTemp(raw)?.let { return it }
                }
            }
            return null
        }
        firstByPrefix("mtktscpu", "cpu")?.let { out["CPU"] = it }
        firstByPrefix("soc_max", "soc")?.let { out["SoC"] = it }
        firstByPrefix("mtktsgpu", "gpu")?.let { out["GPU"] = it }
        return out
    }

    /** devfreq devices that drive a GPU (by device name). */
    fun isGpuDevfreq(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("mali") || n.contains("gpu") || n.contains("ged") || n.contains("gpufreq")
    }

    fun readText(path: String): String? = try {
        File(path).readText().trim().ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    private fun parseFreqMhz(raw: String): Int? {
        val nums = raw.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
            .mapNotNull { it.toLongOrNull() }
        if (nums.isEmpty()) return null
        // GED current_freqency carries the live value as the last field.
        val v = nums.last()
        val mhz = when {
            v >= 1_000_000_000L -> (v / 1_000_000L).toInt()   // Hz
            v >= 100_000L -> (v / 1_000L).toInt()             // kHz
            v > 0L -> v.toInt()                               // already MHz
            else -> return null
        }
        // v0.15.18 sanity clamp: no shipping GPU runs above
        // 3 GHz; a heuristic misread (the LG's "5150000 MHz")
        // now reads as 不可读 instead of a confident fake number.
        return mhz.takeIf { it in 1..3_000 }
    }


    private val gpuFreqTableCache = mutableMapOf<String, List<Long>>()

    @Volatile private var calibLogged = false

    /** The sibling available_frequencies table of a devfreq
     * cur_freq path (same native unit as cur_freq); cached. */
    private fun freqTableFor(curPath: String): List<Long> {
        synchronized(gpuFreqTableCache) {
            gpuFreqTableCache[curPath]?.let { return it }
        }
        val dir = curPath.substringBeforeLast('/')
        val text = readText("$dir/available_frequencies")
        val table = text?.split(Regex("[^0-9]+"))?.filter { it.isNotEmpty() }
            ?.mapNotNull { it.toLongOrNull() }?.filter { it > 0L } ?: emptyList()
        if (table.isNotEmpty()) synchronized(gpuFreqTableCache) { gpuFreqTableCache[curPath] = table } // 空表不缓存
        return table
    }

    /** v0.15.18: table-calibrated parse first (PureParse),
     * magnitude heuristic as the fallback. */
    fun parseFreqMhzCalibrated(raw: String, curPath: String): Int? {
        val nums = raw.split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
            .mapNotNull { it.toLongOrNull() }
        val v = nums.lastOrNull() ?: return null
        val cal = calibrateFreqMhz(v, freqTableFor(curPath))
        if (cal != null) {
            if (!calibLogged) {
                calibLogged = true
                MonitorLog.log(
                    "性能",
                    "GPU 频率单位校准：$curPath 原始值 $v 经本机频率表校准 = ${cal}MHz" +
                        "（纯量级启发式读 ${parseFreqMhz(raw) ?: "不可读"}）"
                )
            }
            return cal
        }
        return parseFreqMhz(raw)
    }


    /** v0.15.18: calibrate a devfreq node's raw frequency against
    * the node's OWN frequency table (same native unit as the raw
    * value). Kernel authors ship cur_freq in Hz (Qualcomm devfreq)
    * or kHz (MTK) with no marker; the old magnitude heuristic read
    * a 515 MHz QC clock as "5150000 MHz" (LG Q910 field photo).
    * Divisors 1 / 1e3 / 1e6 are tried in turn; one is accepted when
    * the whole table lands in a sane GPU band (top rung 150..2600
    * MHz) AND the raw value rests on a rung (2% tolerance for
    * meter-style readings). MHz, or null when nothing fits — the
    * caller then falls back to the magnitude heuristic. */
    fun calibrateFreqMhz(raw: Long, tableRaw: List<Long>): Int? {
    if (raw <= 0L || tableRaw.isEmpty()) return null
    for (d in longArrayOf(1L, 1_000L, 1_000_000L)) {
    val tableMhz = tableRaw.map { it / d}.filter { it in 40L..3_000L}
    if (tableMhz.isEmpty()) continue
    val top = tableMhz.maxOrNull()?: continue
    if (top !in 150L..2_600L) continue
    val mhz = raw / d
    if (mhz !in 40L..3_000L) continue
    if (tableMhz.any { kotlin.math.abs(it - mhz) <= maxOf(2L, it / 50)}) return mhz.toInt()
    }
    return null
    }

    fun gpuFreqMhzFromBatch(
        gpuStatus: String,
        gpuFreqByPath: Map<String, String>,
        devfreq: List<Triple<String, String, String>>
    ): Int? {
        // v0.15.12: GPUFreq v2's hardware frequency meter is the
        // ONLY truthful GPU clock on those kernels. GED's
        // current_freqency reports the STACK rail's number — the
        // infamous "572 MHz" the HUD branded as 真值 while the
        // GPU itself metered 1116 MHz in the 0.15.11 field log —
        // and devfreq cur_freq is the dummy governor's fiction.
        // Meter first; the legacy sources below serve older
        // kernels only.
        if (gpuStatus.isNotEmpty()) {
            val khz = Regex("FmeterFreq:\\s*(\\d+)").find(gpuStatus)
                ?.groupValues?.get(1)?.toLongOrNull()
            // v0.15.47: floor raised 10k → 100k. The 26 MHz
            // clock-gated artifact passed the old floor and was
            // recorded as a genuine sample by Bench, the power
            // log and the arbiter (only the display layer
            // filtered it). Gated now reads as "no reading this
            // round" at the source, like the v1 parser's floor.
            if (khz != null && khz in 100_000L..2_500_000L) {
                return (khz / 1_000L).toInt()
            }
            // v0.15.27: the status file EXISTS on this device, so
            // this is a gpufreqv2 platform and the meter is the only
            // truthful clock. An unparsable status means "no honest
            // reading this round" — never fall through to legacy
            // nodes that report another rail's number.
            return null
        }
        // v0.3.50: var_dump present = gpufreq-v1 platform; its
        // "(real) freq" is the only truthful clock (极播 census
        // winner). Unparsable/gated = no honest reading this
        // round — never fall through to devfreq/gpufreq cur_freq,
        // which parks at 350MHz on Dimensity 1200 while the GPU
        // actually runs to 853MHz (field-verified vs 极播).
        gpuFreqByPath["/proc/gpufreq/gpufreq_var_dump"]?.let { raw ->
            return parseV1RealFreqMhz(raw)
        }
        for (path in GPU_FREQ_PATHS) {
            val raw = gpuFreqByPath[path] ?: continue
            val v = parseFreqMhz(raw)
            if (v != null) return v
        }
        for ((name, curFreq, _) in devfreq) {
            if (!isGpuDevfreq(name)) continue
            val v = parseFreqMhzCalibrated(curFreq, "/sys/class/devfreq/$name/cur_freq")
            if (v != null) return v
        }
        return null
    }

    // ---------- GPU thermal zone rule (v0.14.5) ----------

    /** v0.15.43: extract the live GPU frequency (MHz) from a
     * /proc/gpufreq/gpufreq_var_dump body. The "(real) freq: N"
     * field is the PLL-measured clock (field sample: nominal
     * 350000 vs real 349984); the leading "idx: I, freq: N" pair
     * (the current OPP's nominal rung) is the fallback. Values
     * are kHz in the file. */
    fun parseV1RealFreqMhz(raw: String): Int? {
        // v0.15.50 (audit F5): each dialect is an independent
        // candidate and the first IN-RANGE one wins — the old
        // elvis chain let an out-of-range hit in an early
        // dialect veto the fallbacks behind it.
        val khz = listOfNotNull(
            Regex("""\(real\)\s*freq:\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toLongOrNull(),
            Regex("""idx:\s*\d+,\s*freq:\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toLongOrNull(),
            // v0.15.45: the OLDER v1 driver (Dimensity 800 /
            // Android 10, field: ZTE 9000N) writes a different
            // dialect — "Freq: 0 (564000), Vgpu: 0, …".
            // v0.15.46: the live field reads 0 while the GPU is
            // power-gated, which starved the census (1 live
            // round in 10 on the ZTE — below the 5-round winner
            // gate). The parenthetical carries the OPP the
            // driver currently has selected: present-tense
            // configuration from the same struct, the same
            // semantics kgsl's cur_freq carries on Qualcomm.
            parseZteV1FreqKhz(raw)
        ).firstOrNull { it in 100_000L..2_500_000L } ?: return null
        return (khz / 1_000L).toInt()
    }

    /** Old-dialect var_dump frequency (see parseV1RealFreqMhz).
     * v0.15.47: the dump carries TWO "Freq:" sections (field:
     * "Freq: 0 (626000), Vgpu: 0, …" then "Freq: 585000
     * (585000), Vgpu: 61250, …") — one per rail, and the FIRST
     * section can be the gated one while the second runs. The
     * 0.15.45/46 first-match read the gated section's parked
     * number (626) while the GPU actually ran 585. Scan them
     * all: the first section with a live in-range clock wins;
     * only when every section is gated does the first in-range
     * parenthetical (that section's selected OPP) speak. */
    private fun parseZteV1FreqKhz(raw: String): Long? {
        var parked: Long? = null
        for (m in Regex("""Freq:\s*(\d+)\s*\((\d+)\)""").findAll(raw)) {
            val live = m.groupValues[1].toLongOrNull()
            if (live != null && live in 100_000L..2_500_000L) return live
            if (parked == null) {
                val p = m.groupValues[2].toLongOrNull()
                if (p != null && p in 100_000L..2_500_000L) parked = p
            }
        }
        return parked
    }

    /** Parse `dumpsys thermalservice` output into (type, rawTemp)
     * pairs shaped for PerfSampler.foldThermals: type strings are
     * pre-classified ("hal-cpu" / "hal-gpu" / "hal-skin" /
     * "hal-soc") so the existing substring classifier buckets
     * them. Two dump formats are recognised: the Java HAL class
     * toString `Temperature{mValue=.., mType=<int>, mName=..}`
     * (mType: 0=CPU 1=GPU 2=BATTERY 3=SKIN) and the AIDL text
     * style `value: .., type: CPU, name: ..`. Battery readings are
     * dropped (BatteryManager owns battery temperature); unknown
     * types fall back to name heuristics. Best-effort by design —
     * a format we don't recognise simply yields no pairs. */
    fun parseHalThermals(lines: List<String>): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val reJava = Regex("""Temperature\{mValue=(-?[\d.]+),\s*mType=(-?\d+),\s*mName=([^,}\s]+)""")
        val reAidl = Regex("""value[:=]\s*(-?[\d.]+).*?type[:=]\s*([A-Za-z_]+).*?name[:=]\s*([^\s,}]+)""")
        val reAidlRev = Regex("""type[:=]\s*([A-Za-z_]+).*?name[:=]\s*([^\s,}]+).*?value[:=]\s*(-?[\d.]+)""")
        fun classify(typeInt: Int?, typeName: String?, name: String): String? {
            when (typeInt) {
                0 -> return "hal-cpu"
                1 -> return "hal-gpu"
                3 -> return "hal-skin"
                2 -> return null // battery: BatteryManager owns it
            }
            when (typeName?.uppercase()) {
                "CPU" -> return "hal-cpu"
                "GPU" -> return "hal-gpu"
                "SKIN" -> return "hal-skin"
            }
            val n = name.lowercase()
            return when {
                n.contains("batt") -> null
                n.contains("gpu") -> "hal-gpu"
                n.contains("skin") || n.contains("shell") || n.contains("front") -> "hal-skin"
                n.contains("soc") || n.contains("tsens") || n.contains("tsap") -> "hal-soc"
                n.contains("cpu") || n.contains("cluster") || n.contains("cpuss") -> "hal-cpu"
                else -> null
            }
        }
        for (line in lines) {
            val mj = reJava.find(line)
            if (mj != null) {
                val cls = classify(mj.groupValues[2].toIntOrNull(), null, mj.groupValues[3])
                if (cls != null) out += cls to mj.groupValues[1]
                continue
            }
            if (!line.contains("emperature")) continue
            val ma = reAidl.find(line)
            if (ma != null) {
                val cls = classify(null, ma.groupValues[2], ma.groupValues[3])
                if (cls != null) out += cls to ma.groupValues[1]
                continue
            }
            val mr = reAidlRev.find(line)
            if (mr != null) {
                val cls = classify(null, mr.groupValues[1], mr.groupValues[2])
                if (cls != null) out += cls to mr.groupValues[3]
            }
        }
        return out
    }

    // v0.15.18: Qualcomm devfreq nodes are named like
    // "soc:qcom,kgsl-3d0" — the colon (and '@' on some kernels)
    // must pass, or the census filters out every QC node and
    // boost silently reports 未找到节点 (LG Q910 field find).
    // v0.15.19: ':' admitted (QC names like 1d84000.ufshc…:kgsl);
    // v0.15.20: ',' admitted too — the SD845 GPU node is
    // literally "soc:qcom,kgsl-3d0", and the 0.15.18 field log
    // showed census still blind on the LG for exactly this.
    private val NODE_PATH = Regex("^/sys/class/devfreq/[A-Za-z0-9._:@,-]+$")

    data class NodeInfo(
        val path: String,
        val governor: String,
        val governors: List<String>,
        val minFreq: Long,
        val maxFreq: Long,
        val curFreq: Long
    )

    private fun scoreOf(path: String): Int = when {
        path.endsWith("/gpufreq") -> 3
        // The kgsl 3d0 device node IS the GPU clock domain on
        // Qualcomm; busmon/gpubw siblings stay at the gpu tier.
        path.contains("kgsl-3d0", ignoreCase = true) -> 3
        path.contains("gpu", ignoreCase = true) ||
            path.contains("mali", ignoreCase = true) ||
            path.contains("kgsl", ignoreCase = true) -> 2
        else -> 1
    }


    /** GpuBoost.census() 的普查脚本原文（运输由调用方负责）。 */
    fun censusScript(): String {
        return "for d in /sys/class/devfreq/*/; do p=\${d%/}; echo \"NODE \$p\"; " +
            "for f in governor available_governors min_freq max_freq cur_freq; do " +
            "printf '%s=' \"\$f\"; cat \"\$p/\$f\" 2>/dev/null || echo '?'; done; done"
    }

    /** GpuBoost.census() 的解析半段原文（去掉 su 调用与 recon 一行）。 */
    fun parseCensus(out: String): NodeInfo? {
        var best: NodeInfo? = null
        val seenPaths = mutableListOf<String>()
        var fields: MutableMap<String, String>? = null
        var path: String? = null
        fun flush() {
            val m = fields ?: return
            val p = path ?: return
            val gov = m["governor"]?.trim().orEmpty()
            val govs = m["available_governors"]
                ?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: emptyList()
            val min = m["min_freq"]?.trim()?.toLongOrNull() ?: 0L
            val max = m["max_freq"]?.trim()?.toLongOrNull() ?: 0L
            val cur = m["cur_freq"]?.trim()?.toLongOrNull() ?: 0L
            if (NODE_PATH.matches(p) && gov.isNotEmpty() && max > 0) {
                val info = NodeInfo(p, gov, govs, min, max, cur)
                val prev = best
                if (prev == null || scoreOf(p) > scoreOf(prev.path)) best = info
            }
        }
        for (line in out.lines()) {
            when {
                line.startsWith("NODE ") -> {
                    flush()
                    path = line.removePrefix("NODE ").trim()
                    seenPaths += path!!
                    fields = mutableMapOf()
                }
                line.contains('=') -> fields?.put(
                    line.substringBefore('='), line.substringAfter('=')
                )
            }
        }
        flush()
        if (best == null && seenPaths.isNotEmpty()) {
            // v0.15.20: a blind census must say WHAT it saw — the
            // next unsupported name shape becomes a log line, not
            // another silent "未找到".
            // v0.15.41: an EMPTY devfreq dir leaves the shell glob
            // unexpanded ("*") — that is zero nodes, not one; say
            // so instead of reporting a phantom "*" node (field:
            // Dimensity 1100 has no devfreq nodes at all).
            val realSeen = seenPaths.filter { !it.contains('*') }
            if (realSeen.isNotEmpty()) {
                MonitorLog.log("性能", "GPU 普查：看到 ${realSeen.size} 个 devfreq 节点但无一合格：${realSeen.joinToString(", ") { it.substringAfterLast('/') }}")
            } else {
                MonitorLog.log("性能", "GPU 普查：devfreq 目录为空（无节点）")
            }
        }
        return best
    }
}
