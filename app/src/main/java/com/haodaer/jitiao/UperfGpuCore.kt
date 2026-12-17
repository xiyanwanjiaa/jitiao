package com.haodaer.jitiao

import org.json.JSONObject
import java.security.MessageDigest

/**
 * uperf 接管的纯逻辑层（无 Android / 无 su 依赖，离线 harness 直接编这一份验）：
 * 解析 uperf.json、认路径不认键名找 GPU 旋钮、四档 GPU 上下限映射、回读核验三态、指纹。
 * 设计依据：《极调接管uperf设计稿-2026-12-07》。
 *
 * 写死的三条规矩：
 * 1. 认路径不认键名——只有 modules.sysfs.knob 里解析出的路径含 kgsl-3d0、且以
 *    /min_freq 或 /max_freq 结尾的那一对键才算 GPU 旋钮。两种实物形状都认：
 *    /sys/class/devfreq/<addr>.qcom,kgsl-3d0/min_freq（8 Gen 1 配置实物）与
 *    /sys/class/kgsl/kgsl-3d0/devfreq/min_freq（骁龙 870 一类机型的标准节点）——
 *    v0.3.22 只认前者，后者形状的配置会被误判「没有旋钮」，本版一并认。
 *    （用户 870 实物配置已核：全文无 kgsl，属真没有旋钮，走直钉路线，见 GpuControl。）
 *    CPUllcc*（kgsl-busmon，总线侧）不含 kgsl-3d0，天然被排除。
 * 2. 取值只能取节点 available_frequencies 里的真实档位；单位：配置与节点都是 Hz，
 *    极调 MTK 阶梯内部是 kHz——本文件全程 Hz，不做换算，不许混。
 * 3. 只改 presets，不改 initials。
 */
object UperfGpuCore {

    data class GpuKnobs(val minKey: String, val maxKey: String, val minPath: String, val maxPath: String)

    enum class Verify { MATCH, MISMATCH, NO_EVIDENCE }

    /** 漂移检查②：顶层骨架还是 meta / modules / initials / presets 四件套吗。 */

    fun presetStar(root: JSONObject, mode: String): JSONObject? =
        root.optJSONObject("presets")?.optJSONObject(mode)?.optJSONObject("*")

    /**
     * 读一个 Hz 值：样本里是字符串型（"818000000"），兼容数字型写法；
     * 缺失 / 显式 null / 没见过的形状一律返回 null（按「读不懂」处理，走无证据分支）。
     */
    fun readHz(obj: JSONObject?, key: String): Long? {
        if (obj == null) return null
        val v = obj.opt(key) ?: return null
        if (v === JSONObject.NULL) return null
        return when (v) {
            is String -> v.trim().toLongOrNull()
            is Number -> v.toLong()
            else -> null
        }
    }

    /** 漂移检查④：给定档位的 presets."*" 里那一对 sysfs. 键都在、且值读得懂。 */

    /** 在 presets 各档 "*" 里找 kgsl-3d0 的 min_freq/max_freq 旋钮对；找不到=null。 */
    fun findGpuKnobs(root: JSONObject): GpuKnobs? {
        val presets = root.optJSONObject("presets") ?: return null
        var minKey: String? = null
        var maxKey: String? = null
        val modes = presets.keys()
        while (modes.hasNext()) {
            val star = presets.optJSONObject(modes.next())?.optJSONObject("*") ?: continue
            val keys = star.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (!k.startsWith("sysfs.")) continue
                val path = k.removePrefix("sysfs.")
                if (!path.contains("kgsl-3d0")) continue
                if (path.endsWith("min_freq")) minKey = path
                if (path.endsWith("max_freq")) maxKey = path
            }
        }
        val mn = minKey ?: return null
        val mx = maxKey ?: return null
        return GpuKnobs(mn, mx, mn, mx)
    }

    /** 读全部档位当前的 GPU 上下限（Hz）；任一档读不懂就整体返回 null。 */
    fun currentValues(root: JSONObject, knobs: GpuKnobs, modes: List<String>): Map<String, Pair<Long, Long>>? {
        val out = LinkedHashMap<String, Pair<Long, Long>>()
        for (mode in modes) {
            val star = presetStar(root, mode) ?: return null
            val mn = readHz(star, "sysfs." + knobs.minKey) ?: return null
            val mx = readHz(star, "sysfs." + knobs.maxKey) ?: return null
            out[mode] = mn to mx
        }
        return out
    }

    /** 把目标上下限写进 presets（只动 presets."*" 的那一对键，其余一概不碰）。值写字符串型，与样本形状一致。 */
    fun applyValues(root: JSONObject, knobs: GpuKnobs, values: Map<String, Pair<Long, Long>>) {
        for ((mode, mm) in values) {
            val star = presetStar(root, mode) ?: continue
            star.put("sysfs." + knobs.minKey, mm.first.toString())
            star.put("sysfs." + knobs.maxKey, mm.second.toString())
        }
    }

    /**
     * 节点 available_frequencies（Hz、空格分隔）→ 升序去重表。
     * 门控：至少 4 档且顶档 ≥ 300MHz，否则返回 null（不接管）。
     */
    fun parseAvailFreqs(text: String): List<Long>? {
        val freqs = text.split(Regex("\\s+"))
            .mapNotNull { it.trim().toLongOrNull() }
            .filter { it > 0 }
            .distinct()
            .sorted()
        if (freqs.size < 4) return null
        if (freqs.last() < 300_000_000L) return null
        return freqs
    }

    /** 向上覆盖取档：不低于目标的最小真实档位（与极播 kgsl 分支、离线报告 C 组一致）。 */
    fun ceilPick(freqsHz: List<Long>, frac: Double): Long {
        val top = freqsHz.last()
        val target = (top * frac).toLong()
        return freqsHz.firstOrNull { it >= target } ?: top
    }

    /**
     * 设计稿第 4 节映射表：极调阶梯比例（低 30% / 中 50% / 高 75% / 满血 100%）落到四档 uperf 档位。
     * powersave=低/中、balance=中/高、performance=高/顶、fast=顶/顶（钉死）。
     */

    /**
     * 直钉路线（配置里真没有 GPU 旋钮时极调自己钉 kgsl，不改 uperf.json）：
     * 按应用 GPU 档映射到真实档位 Hz。floor=最低档、low/mid/high=30/50/75% 向上覆盖、
     * top=顶档。写的是 min_freq 地板（top 例外 min=max=顶），与极播 kgsl 执行器同口径。
     */
    fun directTarget(freqsHz: List<Long>, gpuMode: String): Long? = when (gpuMode) {
        "floor" -> freqsHz.first()
        "low" -> ceilPick(freqsHz, 0.30)
        "mid" -> ceilPick(freqsHz, 0.50)
        "high" -> ceilPick(freqsHz, 0.75)
        "top" -> freqsHz.last()
        // v0.3.50 自动四档（占用率控制器专用，手动规则不选）：保底 40/60/75/90%
        "a40" -> ceilPick(freqsHz, 0.40)
        "a60" -> ceilPick(freqsHz, 0.60)
        "a75" -> ceilPick(freqsHz, 0.75)
        "a90" -> ceilPick(freqsHz, 0.90)
        else -> null
    }

    /**
     * 芯片分档参数表（天玑 GPU 保底百分比）：
     * 9400/9400+（mt6989）对标 Zaka 九层调度实物参数——游戏保底 80%、降一档 65%（80-15）、
     * 限频档 60%、下限钳 30%；9300+ 及其他用极调真机验过的阶梯（高75/中50/低30）。
     * floor 恒为最低档（比例 0 表示取表内最低），top 恒为顶档。
     */
    fun isDimensity9400(socModel: String?): Boolean {
        val m = socModel?.lowercase() ?: return false
        return m.contains("9400") || m.contains("mt6989")
    }

    fun gpuFrac(mode: String, socModel: String?): Double? {
        val d9400 = isDimensity9400(socModel)
        return when (mode) {
            "top" -> 1.0
            "high" -> if (d9400) 0.80 else 0.75
            "mid" -> if (d9400) 0.65 else 0.50
            "low" -> if (d9400) 0.60 else 0.30
            "floor" -> 0.0
            // v0.3.50 自动四档保底不分芯片（9400 手动参数表不变）
            "a40" -> 0.40
            "a60" -> 0.60
            "a75" -> 0.75
            "a90" -> 0.90
            else -> null
        }
    }

    /** 按比例取真实档位（floor 比例 0 取最低档，其余向上覆盖）。 */
    fun targetForFrac(freqsHz: List<Long>, frac: Double): Long =
        if (frac <= 0.0) freqsHz.first() else ceilPick(freqsHz, frac)

    /** 直钉回读三态：读不到/读不懂=无证据；读到且等目标=MATCH；读到且不等=MISMATCH。 */
    fun verifyDirect(expectedHz: Long, readbackText: String?): Verify {
        val v = readbackText?.trim()?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
            ?: return Verify.NO_EVIDENCE
        return if (v == expectedHz) Verify.MATCH else Verify.MISMATCH
    }

    /**
     * 回读核验三态：文本读不到 / 解析不出 / 旋钮在回读里认不出来 = 无证据；
     * 值读到了且全对 = MATCH；读到了但有不符 = MISMATCH（真失败）。
     */
    fun verify(
        expected: Map<String, Pair<Long, Long>>,
        rereadText: String?,
        knobs: GpuKnobs,
        modes: List<String>
    ): Verify {
        if (rereadText == null) return Verify.NO_EVIDENCE
        val root = runCatching { JSONObject(rereadText) }.getOrNull() ?: return Verify.NO_EVIDENCE
        val rbKnobs = findGpuKnobs(root) ?: return Verify.NO_EVIDENCE
        if (rbKnobs.minKey != knobs.minKey || rbKnobs.maxKey != knobs.maxKey) return Verify.NO_EVIDENCE
        val cur = currentValues(root, rbKnobs, modes) ?: return Verify.NO_EVIDENCE
        return if (cur == expected) Verify.MATCH else Verify.MISMATCH
    }

    /**
     * 静态判定「这份调度配置带没带 GPU 调度」（用户定版原则：没带→极调接管，带了→避让不写）。
     * 认实物写法不认字段名：kgsl-3d0 的 min/max_freq 或 pwrlevel sysfs 写入（sdm8g1 配置
     * 把它命名成 CPUddr 照样认）、gpufreqv2/fix_target_opp_index、MtkGpuGovernor enable=true。
     * 返回证据说明，null=没带 GPU 调度。脚本型模块配置里看不出来，靠动态巡检避让兜底。
     *
     * v0.3.25 补 CTS 二改开关语义（2026-12-16 三份实物对照，笔记 scheduler-study-2026-12-16.md）：
     * - DisableQcomGpu=false 是「高通 GPU 调度开着」：二进制自己写 kgsl，配置里可以一个
     *   节点路径都不写（CTS5 SDM870 实物）→ 高通判避让。=true 是作者明说不管 GPU
     *   （CTS5 8G2/7G2+/7G3+），哪怕 ini 里还留着 kgsl 路径也判接管。
     * - 同一个开关在天玑配置里是模板残留（CTS5 全部天玑 ini 都是 false，天玑侧根本
     *   不走高通通道）→ 平台是天玑时不算证据。qcom 参数由调用方按实物节点给
     *   （kgsl 在=true，gpufreq 在=false）；没给就看配置 meta 里的芯片名。
     * - DisableGpuBoost（LittleYouran 全芯片只有这一个 GPU 字样）只是关掉厂商
     *   GPU boost，不是频率调度，enable 真假都不算证据 → 判接管。
     * - Feas/EnableFeas=false 两家都没开帧率感知，不算证据。
     */
    fun configGpuEvidence(text: String, qcom: Boolean? = null): String? {
        val root = runCatching { JSONObject(text) }.getOrNull()
        val disableQcomGpu = disableQcomGpuOf(text)
        if (text.contains("fix_target_opp_index") || text.contains("gpufreqv2")) {
            return "配置里写 gpufreqv2 GPU 节点"
        }
        if (root?.optJSONObject("MtkGpuGovernor")?.optBoolean("enable", false) == true) {
            return "MtkGpuGovernor 已启用"
        }
        // MtkGpuGovernor 形状变体：段名后近距离出现 enable:true
        val idx = text.indexOf("MtkGpuGovernor")
        if (idx >= 0) {
            // 只看 MtkGpuGovernor 自己那对花括号内，防下一节的 enable:true 误报
            val end = text.indexOf('}', idx)
            val seg = text.substring(idx, if (end > idx) end else minOf(text.length, idx + 200))
            if (Regex("\"enable\"\\s*:\\s*true").containsMatchIn(seg)) return "MtkGpuGovernor 已启用"
        }
        // 作者明说不管高通 GPU：残留的 kgsl 路径不算数（CTS5 7G2+ 实物）
        if (disableQcomGpu == true) return null
        if (root != null && findGpuKnobs(root) != null) return "配置里有 kgsl-3d0 GPU 旋钮"
        if (text.contains("kgsl-3d0") &&
            (text.contains("min_freq") || text.contains("max_freq") ||
                text.contains("min_pwrlevel") || text.contains("max_pwrlevel"))
        ) return "配置里写 kgsl-3d0 GPU 节点"
        if (disableQcomGpu == false) {
            val isQcom = qcom ?: platformHintQcom(text)
            // 高通或平台不明：开关开着就避让（不明时宁可让，动态巡检再兜底）；
            // 明知天玑：模板残留，不算。
            if (isQcom != false) return "DisableQcomGpu=false，高通 GPU 调度开着"
        }
        return null
    }

    /** DisableQcomGpu 开关值：ini 直写、json 布尔、json 对象 enable 三种形状都认。 */
    private fun disableQcomGpuOf(text: String): Boolean? {
        Regex("""DisableQcomGpu\s*=\s*(true|false)""", RegexOption.IGNORE_CASE)
            .find(text)?.let { return it.groupValues[1].equals("true", true) }
        Regex(""""DisableQcomGpu"\s*:\s*(true|false)""")
            .find(text)?.let { return it.groupValues[1] == "true" }
        val idx = text.indexOf("DisableQcomGpu")
        if (idx >= 0) {
            val end = text.indexOf('}', idx)
            val seg = text.substring(idx, if (end > idx) end else minOf(text.length, idx + 200))
            Regex(""""enable"\s*:\s*(true|false)""").find(seg)
                ?.let { return it.groupValues[1] == "true" }
        }
        return null
    }

    /** 配置 meta 芯片名猜平台：骁龙/SDM=true，天玑/MTK/Helio=false，认不出=null。 */
    private fun platformHintQcom(text: String): Boolean? {
        val head = text.take(600)
        val mtk = head.contains("天玑") || head.contains("MTK", true) ||
            head.contains("Helio", true) || head.contains("Dimensity", true)
        val qcom = head.contains("骁龙") || head.contains("SDM", true) ||
            head.contains("Snapdragon", true)
        return when {
            qcom && !mtk -> true
            mtk && !qcom -> false
            else -> null
        }
    }

    fun sha256(text: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }
}
