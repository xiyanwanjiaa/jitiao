package com.haodaer.jitiao

/**
 * 调度后端实物识别（v0.3.11，设计稿《极调调度切换交接协议设计稿-2026-12-07》）。
 *
 * 原则：后端状态只认实物，不认设置、不认记忆。三重证据——模块在场
 * （目录在、无 remove/disable 标记、module.prop 对得上）＋守护进程存活
 * ＋配置文件形状合法——三证齐全才算「在跑」。识别不了、证据矛盾，
 * 一律不接管：不写任何一家的配置，不动 GPU 旋钮，只给引导文案。
 * 极调永不执行模块安装/卸载/删除，不为切换杀进程。
 *
 * 本文件上半是纯函数（证据→判定、配置形状），离线 harness
 * 编同一份验；下半是证据采集（走极调既有 root 通道，一次 su 批读）。
 */
object BackendId {

    /** 一家的三重证据（原始事实，未判定）。 */
    data class House(
        val dirPresent: Boolean,
        val propOk: Boolean,
        val removeMarked: Boolean,
        val disableMarked: Boolean,
        val processAlive: Boolean,
        val configPresent: Boolean,
        val configOk: Boolean
    )

    enum class HouseState { RUNNING, INSTALLED_NOT_RUNNING, MARKED_REMOVED, ABSENT }

    enum class Verdict { CS_RUNNING, UPERF_RUNNING, BOTH_RUNNING, INSTALLED_NOT_RUNNING, UNRECOGNIZED }

    data class Result(
        val verdict: Verdict,
        val cs: HouseState,
        val uperf: HouseState,
        val readable: Boolean,
        val csConfigBroken: Boolean,
        val uperfConfigBroken: Boolean,
        val csEvidence: House?,
        val uperfEvidence: House?,
        /** CS 切档文件实物路径：MW 系 config.txt，LittleYouran 二改 mode.txt。 */
        val csModePath: String? = null,
        /** CS 配置静态 GPU 判定证据（非 null=带 GPU 调度避让，null=没带极调接管）。 */
        val csGpuEvidence: String? = null,
        /** 判定过程诊断（导出日志用）：各文件在场、形状判定原因、平台节点。不含配置内容。 */
        val detail: String = ""
    ) {
        /** 接管对象：只有恰好一家在跑时才有；其余判定一律 null（不接管）。 */
        fun activeKind(): Backends.Kind? = when (verdict) {
            Verdict.CS_RUNNING -> Backends.Kind.CTS
            Verdict.UPERF_RUNNING -> Backends.Kind.UPERF
            else -> null
        }
    }

    fun houseState(h: House): HouseState {
        if (h.removeMarked && h.dirPresent) return HouseState.MARKED_REMOVED
        if (!h.dirPresent || !h.propOk) return HouseState.ABSENT
        if (h.disableMarked) return HouseState.INSTALLED_NOT_RUNNING
        return if (h.processAlive && h.configOk) HouseState.RUNNING
        else HouseState.INSTALLED_NOT_RUNNING
    }

    /** 配置形状坏了：在场、无标记、进程在，但配置读不出合法形状（§7 单列文案）。 */
    fun configBroken(h: House): Boolean =
        h.dirPresent && h.propOk && !h.removeMarked && !h.disableMarked &&
            h.processAlive && h.configPresent && !h.configOk

    fun judge(
        cs: House?, uperf: House?, readable: Boolean,
        csModePath: String? = null, csGpuEvidence: String? = null, detail: String = ""
    ): Result {
        if (!readable || cs == null || uperf == null) {
            return Result(
                Verdict.UNRECOGNIZED,
                cs?.let { houseState(it) } ?: HouseState.ABSENT,
                uperf?.let { houseState(it) } ?: HouseState.ABSENT,
                readable, false, false, cs, uperf, csModePath, csGpuEvidence, detail
            )
        }
        val csS = houseState(cs)
        val upS = houseState(uperf)
        val verdict = when {
            csS == HouseState.RUNNING && upS == HouseState.RUNNING -> Verdict.BOTH_RUNNING
            csS == HouseState.RUNNING -> Verdict.CS_RUNNING
            upS == HouseState.RUNNING -> Verdict.UPERF_RUNNING
            csS == HouseState.INSTALLED_NOT_RUNNING ||
                upS == HouseState.INSTALLED_NOT_RUNNING -> Verdict.INSTALLED_NOT_RUNNING
            else -> Verdict.UNRECOGNIZED
        }
        // v0.3.26 修：此前这条正常路径漏传 csModePath/csGpuEvidence，
        // CS 切档文件路径与 GPU 避让证据在识别结果里恒为 null。
        return Result(
            verdict, csS, upS, true, configBroken(cs), configBroken(uperf),
            cs, uperf, csModePath, csGpuEvidence, detail
        )
    }

    // ---------- 配置形状（纯函数，字符串进、布尔出） ----------

    val CS_MODES = setOf("powersave", "balance", "performance", "fast")

    /**
     * CS 配置形状：档位文件是四档之一，且配置认得形态——
     * ini 系（MW/CTS5）有 [function] 段；json 系（LittleYouran 二改）有
     * meta＋Function/Switch 骨架。两种二改形态都认（2026-12-16 实物）。
     */
    fun csConfigOk(configTxt: String?, configText: String?): Boolean {
        val mode = configTxt?.trim()?.lowercase() ?: return false
        if (mode !in CS_MODES) return false
        val cfg = configText ?: return false
        if (cfg.lines().any { it.trim().equals("[function]", ignoreCase = true) }) return true
        val root = runCatching { org.json.JSONObject(cfg) }.getOrNull() ?: return false
        return root.optJSONObject("meta") != null &&
            (root.optJSONObject("Function") != null || root.optJSONObject("Switch") != null)
    }

    fun csConfigPresent(configTxt: String?, configIni: String?): Boolean =
        configTxt != null || configIni != null

    /** CS module.prop 的 id：MW 原版或 LittleYouran 二改（防同名目录误认）。 */
    fun csPropOk(propText: String?): Boolean {
        val t = propText ?: return false
        return t.lines().any {
            it.trim() == "id=MW_CpuTurboScheduler" || it.trim() == "id=LittleYouran"
        }
    }

    /** uperf module.prop 只要求在且有 id 行（设计稿：module.prop 在）。 */
    fun uperfPropOk(propText: String?): Boolean {
        val t = propText ?: return false
        return t.lines().any { it.trim().startsWith("id=") }
    }

    /**
     * uperf cur_powermode.txt 官方合法档全集（v1.0.8b 实物核：powercfg_main.sh
     * 只写 powersave/balance/performance/fast/auto，presets 另有 crazy 第五档；
     * pedestal/init 是命令不是档位值）。极调写档仍只写四档，auto/crazy 只认不写。
     * v0.3.28 前漏 auto，888 机新形状配置被误判「配置读不懂」（Issue #5）。
     */
    val UPERF_LEGAL_MODES = setOf("powersave", "balance", "performance", "fast", "auto", "crazy")

    /** uperf cur_powermode.txt 内容必须是合法档位名。 */

    /**
     * uperf 配置形状判定（纯函数，顶层键集合进、结论+原因出）。
     * 两种实物形状都认：
     * - 新形状（uperf 游戏增强版各芯片配置）：meta/modules/initials/presets 四件套；
     * - 老形状（865_870.json 一类）：CpuGovernor + FileWriter/ThreadSchedOpt/MtkGpuGovernor。
     * v0.3.26 前只认新形状，老形状配置在 870 机上被误判「配置读不懂」。
     * 档位文件合法档见 UPERF_LEGAL_MODES（含 auto/crazy），极调写档仍只写四档。
     */
    fun uperfConfigVerdict(
        topKeys: Set<String>?, jsonPresent: Boolean, jsonParseOk: Boolean,
        powermode: String?, legalModes: Set<String>
    ): Pair<Boolean, String> {
        if (!jsonPresent) return false to "uperf.json 不存在"
        if (!jsonParseOk || topKeys == null) return false to "uperf.json 不是合法 JSON"
        val shape = when {
            setOf("meta", "modules", "initials", "presets").all { it in topKeys } ->
                "新形状（meta/modules/initials/presets 四件套）"
            "CpuGovernor" in topKeys &&
                ("FileWriter" in topKeys || "ThreadSchedOpt" in topKeys || "MtkGpuGovernor" in topKeys) ->
                "老形状（CpuGovernor 系）"
            else -> return false to "顶层键不认：${topKeys.sorted().joinToString(",")}"
        }
        val m = powermode?.trim()?.lowercase()
        if (m == null) return false to "$shape，但 cur_powermode.txt 不存在"
        if (m !in legalModes) return false to "$shape，但 cur_powermode 值「$m」不是合法档位"
        return true to "$shape，cur_powermode=$m"
    }

    /** 主页小卡状态字（纯函数）：配置坏单列，不与识别卡「在跑但读不懂」矛盾。 */
    fun houseRowText(
        state: HouseState?, configBroken: Boolean, dirResidual: Boolean, readable: Boolean,
        disableMarked: Boolean = false
    ): String = when {
        !readable -> "识别不了"
        state == HouseState.RUNNING -> "在跑"
        configBroken -> "在跑·配置读不懂"
        // v0.3.33：模块被关明说禁用，不与「已装没跑」混为一谈
        disableMarked && state == HouseState.INSTALLED_NOT_RUNNING -> "已禁用"
        state == HouseState.INSTALLED_NOT_RUNNING -> "已装没跑"
        state == HouseState.MARKED_REMOVED -> "已标记卸载"
        dirResidual -> "仅残留目录"
        else -> "没找到"
    }

    /** 通知当前档文案：没认出调度时标明仅 GPU，不拿回落档冒充在干活（v0.3.28）。 */
    fun noteCurrentText(label: String, modeLabel: String, hasSched: Boolean): String =
        if (hasSched) "当前：$label · $modeLabel" else "当前：$label · 仅 GPU（无调度）"

    // ---------- 界面文案（纯函数，界面只负责显示） ----------

    fun verdictText(r: Result, managerName: String? = null): String = when {
        !r.readable -> "没有 root，识别不了。"
        r.verdict == Verdict.CS_RUNNING -> "当前在跑：CS（识别结果）"
        r.verdict == Verdict.UPERF_RUNNING -> "当前在跑：uperf（识别结果）"
        r.verdict == Verdict.BOTH_RUNNING ->
            "CS 和 uperf 都在跑，卸掉一家再重启。"
        r.csConfigBroken ->
            "CS 在跑，但配置读不懂，先不接管。"
        r.uperfConfigBroken ->
            "uperf 在跑，但配置读不懂，先不接管。"
        r.cs == HouseState.MARKED_REMOVED && r.uperf == HouseState.MARKED_REMOVED ->
            "CS 和 uperf 都已标记卸载，重启后生效。"
        r.cs == HouseState.MARKED_REMOVED -> "CS 已标记卸载，重启后生效。"
        r.uperf == HouseState.MARKED_REMOVED -> "uperf 已标记卸载，重启后生效。"
        r.verdict == Verdict.INSTALLED_NOT_RUNNING -> {
            val mgr = managerName ?: "Magisk"
            val csDisabled = r.csEvidence?.disableMarked == true &&
                r.cs == HouseState.INSTALLED_NOT_RUNNING
            val upDisabled = r.uperfEvidence?.disableMarked == true &&
                r.uperf == HouseState.INSTALLED_NOT_RUNNING
            // v0.3.33：disable 标记在场明说「已在 Magisk 禁用」，
            // 不再笼统「已装但没在跑，重启试试」误导用户盲重启
            when {
                csDisabled && upDisabled ->
                    "CS 和 uperf 已在 $mgr 禁用，去 $mgr 打开模块后重启。"
                csDisabled -> "CS 已在 $mgr 禁用，去 $mgr 打开模块后重启。"
                upDisabled -> "uperf 已在 $mgr 禁用，去 $mgr 打开模块后重启。"
                else -> {
                    val who = when {
                        r.cs == HouseState.INSTALLED_NOT_RUNNING &&
                            r.uperf == HouseState.INSTALLED_NOT_RUNNING -> "CS 和 uperf"
                        r.cs == HouseState.INSTALLED_NOT_RUNNING -> "CS"
                        else -> "uperf"
                    }
                    "$who 已装但没在跑，重启试试。"
                }
            }
        }
        else -> "没认出任何调度。装一家再回来。"
    }

    /**
     * 切换引导（只给文案步骤，极调不代劳装卸）。target: "uperf" / "cts"。
     * root 管理器显示识别到的真名（Magisk/KernelSU/APatch），不用泛称；
     * 识别不到才并列写 Magisk/KernelSU。
     */
    fun switchGuide(target: String, managerName: String? = null): String {
        val mgr = managerName ?: "Magisk/KernelSU"
        return if (target == "uperf") {
            "换 uperf：在 $mgr 里卸 CS → 装 uperf → 重启，回来自动接管。"
        } else {
            "换 CS：在 $mgr 里卸 uperf → 装 CS → 重启，回来自动接管。"
        }
    }

    /** 三证明细行（界面对账用）。 */
    fun evidenceLines(name: String, h: House?): List<String> {
        if (h == null) return listOf("$name：证据没读到")
        fun yn(b: Boolean) = if (b) "✓" else "✗"
        return listOf(
            "$name 模块在场 ${yn(h.dirPresent && h.propOk && !h.removeMarked && !h.disableMarked)}" +
                (if (h.removeMarked) "（已标记卸载）" else "") +
                (if (h.disableMarked) "（已禁用）" else ""),
            "$name 进程存活 ${yn(h.processAlive)}",
            "$name 配置形状 ${yn(h.configOk)}"
        )
    }
}

/**
 * 证据采集（运行时）：一次 su 批读全部证据——模块目录/标记/进程、
 * 两家 module.prop 与配置文件，分段标记切分。没 root 时模块目录这重
 * 证据拿不到，readable=false，按「识别不了」处理，不许猜。
 */
object BackendProbe {
    private const val MODULES = "/data/adb/modules"
    private const val CS_DIR = "/storage/emulated/0/Android/MW_CpuSpeedController"
    // LittleYouran 二改运行时目录（/sdcard/Android/CTS 的等价路径）
    private const val CS2_DIR = "/storage/emulated/0/Android/CTS"
    private const val UPERF_DIR = "/data/media/0/Android/yc/uperf"
    private const val MARK = "__JITIAO_SECTION__"

    fun collect(): BackendId.Result {
        if (!RootShell.hasRoot()) {
            return BackendId.judge(null, null, readable = false)
        }
        // 文件清单：分段名 to 路径。HAS_ 标记区分「文件不存在」与「空文件」。
        val files = listOf(
            "CSPROP" to "$MODULES/MW_CpuTurboScheduler/module.prop",
            "CS2PROP" to "$MODULES/LittleYouran/module.prop",
            "UPPROP" to "$MODULES/uperf/module.prop",
            "CSTXT" to "$CS_DIR/config.txt",
            "CSINI" to "$CS_DIR/config.ini",
            "CSMODE" to "$CS2_DIR/mode.txt",
            "CSJSON" to "$CS2_DIR/config.json",
            "UPMODE" to "$UPERF_DIR/cur_powermode.txt",
            "UPJSON" to "$UPERF_DIR/uperf.json"
        )
        val script = buildString {
            append("echo BEGIN\n")
            append("test -d $MODULES && echo MODULES_OK 1\n")
            for ((h, prop) in listOf(
                "MW_CpuTurboScheduler" to "cs", "LittleYouran" to "cs2", "uperf" to "up"
            )) {
                append("d=$MODULES/$h; ")
                append("if [ -d \$d ]; then echo DIR_$prop 1; ")
                append("[ -f \$d/remove ] && echo REMOVE_$prop 1; ")
                append("[ -f \$d/disable ] && echo DISABLE_$prop 1; ")
                append("[ -f \$d/module.prop ] && echo PROPF_$prop 1; fi\n")
            }
            append("echo PIDCS \$(pidof MW_CpuSpeedController) \$(pidof Littleyouran)\n")
            append("test -d /sys/class/kgsl/kgsl-3d0 && echo KGSL 1\n")
            append("test -e /proc/gpufreqv2/fix_target_opp_index && echo GPFREQ 1\n")
            append("echo PIDUP \$(pidof uperf)\n")
            for ((name, path) in files) {
                append("[ -f $path ] && echo HAS_$name 1\n")
            }
            for ((name, path) in files) {
                append("printf '\\n$MARK$name\\n'; cat $path 2>/dev/null\n")
            }
            append("printf '\\n${MARK}END\\n'\n")
        }
        val out = RootShell.suOut(script)
        if (out == null || !out.lines().any { it.trim() == MARK + "END" }) {
            return BackendId.judge(null, null, readable = false)
        }
        val flags = HashSet<String>()
        val sections = HashMap<String, String>()
        var pidCs = false
        var pidUp = false
        var cur: String? = null
        val buf = StringBuilder()
        fun flush() {
            cur?.let { sections[it] = buf.toString().removeSuffix("\n") }
            buf.setLength(0)
        }
        for (line in out.lines()) {
            val t = line.trim()
            if (t.startsWith(MARK)) {
                flush()
                cur = t.removePrefix(MARK).takeIf { it != "END" }
                continue
            }
            if (cur != null) {
                buf.append(line).append('\n')
                continue
            }
            when {
                t.startsWith("PIDCS") -> pidCs = t.removePrefix("PIDCS").trim().isNotEmpty()
                t.startsWith("PIDUP") -> pidUp = t.removePrefix("PIDUP").trim().isNotEmpty()
                t.isNotEmpty() -> flags += t.substringBefore(' ')
            }
        }
        flush()
        val readable = "MODULES_OK" in flags
        fun file(name: String): String? =
            if ("HAS_$name" in flags) sections[name] ?: "" else null

        val csTxt = file("CSTXT")
        val csIni = file("CSINI")
        val csMode = file("CSMODE")
        val csJson = file("CSJSON")
        // 两种二改形态：MW 系 config.txt+config.ini，LittleYouran mode.txt+config.json。
        // 哪套形状成立用哪套的切档文件与 GPU 判定；都成立优先 MW（旧行为）。
        val mwOk = BackendId.csConfigOk(csTxt, csIni)
        val lyOk = BackendId.csConfigOk(csMode, csJson)
        val csModePath = when {
            mwOk -> "$CS_DIR/config.txt"
            lyOk -> "$CS2_DIR/mode.txt"
            else -> null
        }
        val csCfgText = when {
            mwOk -> csIni
            lyOk -> csJson
            else -> csIni ?: csJson
        }
        val qcom = when {
            "KGSL" in flags -> true
            "GPFREQ" in flags -> false
            else -> null
        }
        val csGpuEvidence = csCfgText?.let { UperfGpuCore.configGpuEvidence(it, qcom) }
        val cs = BackendId.House(
            dirPresent = "DIR_cs" in flags || "DIR_cs2" in flags,
            propOk = BackendId.csPropOk(file("CSPROP")) ||
                BackendId.csPropOk(file("CS2PROP")),
            removeMarked = ("DIR_cs" in flags && "REMOVE_cs" in flags) ||
                ("DIR_cs2" in flags && "REMOVE_cs2" in flags),
            disableMarked = ("DIR_cs" in flags && "DISABLE_cs" in flags) ||
                ("DIR_cs2" in flags && "DISABLE_cs2" in flags),
            processAlive = pidCs,
            configPresent = BackendId.csConfigPresent(csTxt, csIni) ||
                BackendId.csConfigPresent(csMode, csJson),
            configOk = mwOk || lyOk
        )

        val upMode = file("UPMODE")
        val upJsonText = file("UPJSON")
        val upRoot = upJsonText?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
        val upTopKeys = upRoot?.let { r ->
            val s = HashSet<String>(); val it = r.keys()
            while (it.hasNext()) s += it.next()
            s
        }
        val (upConfigOk, upReason) = BackendId.uperfConfigVerdict(
            topKeys = upTopKeys,
            jsonPresent = upJsonText != null,
            jsonParseOk = upRoot != null,
            powermode = upMode,
            legalModes = BackendId.UPERF_LEGAL_MODES
        )
        val up = BackendId.House(
            dirPresent = "DIR_up" in flags,
            propOk = BackendId.uperfPropOk(file("UPPROP")),
            removeMarked = "REMOVE_up" in flags,
            disableMarked = "DISABLE_up" in flags,
            processAlive = pidUp,
            configPresent = upMode != null || upJsonText != null,
            configOk = upConfigOk
        )

        // 诊断详情（导出日志判案用）：只记在场/形状/结论，不记配置内容。
        fun yn(b: Boolean) = if (b) "有" else "无"
        val detail = buildString {
            appendLine("平台节点：kgsl-3d0=${yn("KGSL" in flags)}，gpufreqv2=${yn("GPFREQ" in flags)}")
            appendLine(
                "CS 文件：MW module.prop=${yn(file("CSPROP") != null)}，LittleYouran module.prop=${yn(file("CS2PROP") != null)}，" +
                    "config.txt=${yn(csTxt != null)}（值=${csTxt?.trim()?.take(20) ?: "-"}），config.ini=${yn(csIni != null)}，" +
                    "mode.txt=${yn(csMode != null)}（值=${csMode?.trim()?.take(20) ?: "-"}），config.json=${yn(csJson != null)}"
            )
            appendLine("CS 形状：MW系=${if (mwOk) "成立" else "不成立"}，LittleYouran系=${if (lyOk) "成立" else "不成立"}，切档文件=${csModePath ?: "-"}")
            appendLine("CS GPU 静态判定：${csGpuEvidence ?: "没带 GPU 调度（极调接管）"}")
            appendLine(
                "uperf 文件：module.prop=${yn(file("UPPROP") != null)}，" +
                    "cur_powermode.txt=${yn(upMode != null)}（值=${upMode?.trim()?.take(20) ?: "-"}），" +
                    "uperf.json=${yn(upJsonText != null)}（${upJsonText?.length ?: 0} 字符）"
            )
            appendLine("uperf 形状判定：${if (upConfigOk) "成立" else "不成立"}——$upReason")
            appendLine(
                "uperf GPU 静态判定：" + when {
                    upJsonText == null -> "配置读不到，无判定"
                    else -> UperfGpuCore.configGpuEvidence(upJsonText, qcom)
                        ?: "没带 GPU 调度（极调接管）"
                }
            )
        }.trimEnd()

        return BackendId.judge(cs, up, readable, csModePath, csGpuEvidence, detail)
    }
}
