package com.haodaer.jitiao

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 规则存储：与 UI 同进程同 SharedPreferences，改完即生效（服务每次判定现读）。 */
object SchedStore {
    data class Config(val enabled: Boolean, val def: String, val rules: Map<String, String>, val screenOff: Boolean = true, val gpuRules: Map<String, String> = emptyMap(), val gpuEnabled: Boolean = true, val monitor: Boolean = false, val monitorAuto: Boolean = true, val showNote: Boolean = true, val monitorAlpha: Int = 80, val thermalOverride: Boolean = false, val monitorTouchThrough: Boolean = true)

    private const val PREF = "jitiao"
    private const val KEY = "config_json"
    val MODES = listOf("powersave", "balance", "performance", "fast")
    val MODE_LABELS = mapOf("powersave" to "省电", "balance" to "均衡", "performance" to "游戏", "fast" to "极速")
    val GPU_MODES = listOf("top", "high", "mid", "low", "floor")
    // a40/a60/a75/a90 是 v0.3.50 占用率自动四档（保底百分比），只进标签不进
    // GPU_MODES：手动规则/备份校验认不出它们，不会被存成手动覆盖档。
    val GPU_LABELS = mapOf("top" to "拉满", "high" to "高", "mid" to "中", "low" to "低", "floor" to "最低",
        "a40" to "自动40%", "a60" to "自动60%", "a75" to "自动75%", "a90" to "自动90%")

    /**
     * v0.3.35 GPU 解绑 CPU 档（用户令）：CPU 档只管 CPU 切档，
     * GPU 不再按 CPU 四档映射跟随（游戏设均衡≠GPU 保底五成）。
     * v0.3.39 逻辑纠正（用户令）：调度没带 GPU 时极调就应该管，
     * 不等用户配规则——GPU 总开关开时前台应用默认按占用率自动
     * 接管（桌面不钉）；显式 GPU 规则=手动覆盖档；显式选
     * 「不管」(off)=不碰。调度带了 GPU 时钉档层避让（applyLocked
     * 的 ctsYield/直钉路线判定），自动控制器只采样不写节点。
     */
    fun effectiveGpuMode(cfg: Config, pkg: String): String? =
        cfg.gpuRules[pkg]?.takeIf { it in GPU_MODES }

    /** 监测窗自动弹出认的「游戏类」：配过 CPU/GPU 规则的应用。
     *  默认接管后所有前台都归管，但窗不能到处弹，此口径不变。 */
    fun gpuManaged(cfg: Config, pkg: String): Boolean =
        cfg.gpuRules.containsKey(pkg) || cfg.rules.containsKey(pkg)

    fun load(ctx: Context): Config {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return Config(false, "balance", emptyMap())
        return runCatching {
            val o = JSONObject(raw)
            val rules = mutableMapOf<String, String>()
            val r = o.optJSONObject("rules")
            if (r != null) {
                val it = r.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = r.optString(k)
                    if (v in MODES) rules[k] = v
                }
            }
            val gpuRules = mutableMapOf<String, String>()
            val gr = o.optJSONObject("gpuRules")
            if (gr != null) {
                val git = gr.keys()
                while (git.hasNext()) {
                    val k = git.next()
                    val v = gr.optString(k)
                    if (v in GPU_MODES || v == "off") gpuRules[k] = v
                }
            }
            Config(
                o.optBoolean("enabled", false),
                o.optString("default", "balance").takeIf { it in MODES } ?: "balance",
                rules,
                o.optBoolean("screenOff", true),
                gpuRules,
                o.optBoolean("gpuEnabled", true),
                o.optBoolean("monitor", false),
                o.optBoolean("monitorAuto", true),
                o.optBoolean("showNote", true),
                o.optInt("monitorAlpha", 80).coerceIn(20, 100),
                o.optBoolean("thermalOverride", false),
                o.optBoolean("monitorTouchThrough", true)
            )
        }.getOrElse { Config(false, "balance", emptyMap()) }
    }

    fun save(ctx: Context, cfg: Config) {
        val r = JSONObject()
        cfg.rules.forEach { (k, v) -> r.put(k, v) }
        val gr = JSONObject()
        cfg.gpuRules.forEach { (k, v) -> gr.put(k, v) }
        val o = JSONObject()
            .put("enabled", cfg.enabled)
            .put("default", cfg.def)
            .put("rules", r)
            .put("screenOff", cfg.screenOff)
            .put("gpuRules", gr)
            .put("gpuEnabled", cfg.gpuEnabled)
            .put("monitor", cfg.monitor)
            .put("monitorAuto", cfg.monitorAuto)
            .put("showNote", cfg.showNote)
            .put("monitorAlpha", cfg.monitorAlpha.coerceIn(20, 100))
            .put("thermalOverride", cfg.thermalOverride)
            .put("monitorTouchThrough", cfg.monitorTouchThrough)
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).apply()
    }

    /**
     * 备份格式 v2：单个 JSON 文件，含全部用户设置——
     * config（enabled/default/rules/screenOff/gpuRules/gpuEnabled/
     * monitor/monitorAuto/showNote/monitorAlpha/thermalOverride/monitorTouchThrough）+ ui（theme_id 主题选择、dark 明暗档）。
     * 不备份 root 状态、识别结果（last_recognized）、uperf 运行状态等
     * 机器相关数据。
     */
    fun exportJson(ctx: Context): String {
        val cfgRaw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, null)
        val cfg = runCatching { JSONObject(cfgRaw ?: "{}") }.getOrDefault(JSONObject())
        cfg.remove("backend") // v0.3.24 起无期望后端，旧存量字段不带出
        cfg.put("monitorAlpha", load(ctx).monitorAlpha) // 旧存量没这字段也带出默认值
        val uiPrefs = ctx.getSharedPreferences("jitiao_ui", Context.MODE_PRIVATE)
        val ui = JSONObject()
            .put("theme_id", uiPrefs.getInt("theme_id", 0))
            .put("dark", uiPrefs.getBoolean("dark", false))
        return JSONObject()
            .put("app", "jitiao")
            .put("backupVersion", 2)
            .put("exportedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            .put("config", cfg)
            .put("ui", ui)
            .toString(2)
    }

    /** 校验一份 config 对象是否合法（类型与枚举），不合法返回 null。 */
    private fun validateConfig(o: JSONObject): JSONObject? {
        var badType = false
        fun boolOrNull(k: String): Boolean? {
            if (!o.has(k)) return null
            if (o.opt(k) !is Boolean) { badType = true; return null }
            return o.optBoolean(k)
        }
        val enabled = boolOrNull("enabled") ?: false
        val screenOff = boolOrNull("screenOff") ?: true
        val gpuEnabled = boolOrNull("gpuEnabled") ?: true
        val monitor = boolOrNull("monitor") ?: false
        val monitorAuto = boolOrNull("monitorAuto") ?: true
        val showNote = boolOrNull("showNote") ?: true
        val thermalOverride = boolOrNull("thermalOverride") ?: false
        val monitorTouchThrough = boolOrNull("monitorTouchThrough") ?: true
        if (badType) return null
        // 悬浮窗不透明度（百分比）：旧备份没有=默认 80（现行底色 0xCC）
        val monitorAlpha = if (!o.has("monitorAlpha")) 80 else {
            val v = o.opt("monitorAlpha")
            if (v !is Number) return null
            val iv = v.toInt()
            if (iv !in 20..100 || v.toDouble() != iv.toDouble()) return null
            iv
        }
        val def = o.optString("default", "balance")
        if (def !in MODES) return null
        // 旧备份里的 backend（期望后端）v0.3.24 起忽略，不校验不保留
        fun rulesOrNull(k: String, modes: List<String>): JSONObject? {
            if (!o.has(k)) return JSONObject()
            val r = o.optJSONObject(k) ?: return null
            val out = JSONObject()
            val it = r.keys()
            while (it.hasNext()) {
                val pkg = it.next()
                val v = r.opt(pkg)
                if (v !is String || v !in modes) return null
                out.put(pkg, v)
            }
            return out
        }
        val rules = rulesOrNull("rules", MODES) ?: return null
        val gpuRules = rulesOrNull("gpuRules", GPU_MODES + "off") ?: return null
        return JSONObject()
            .put("enabled", enabled)
            .put("default", def)
            .put("rules", rules)
            .put("screenOff", screenOff)
            .put("gpuRules", gpuRules)
            .put("gpuEnabled", gpuEnabled)
            .put("monitor", monitor)
            .put("monitorAuto", monitorAuto)
            .put("showNote", showNote)
            .put("monitorAlpha", monitorAlpha)
            .put("thermalOverride", thermalOverride)
            .put("monitorTouchThrough", monitorTouchThrough)
    }

    /**
     * 恢复：先全量校验（格式/版本/类型/枚举），坏文件直接拒绝、
     * 不动现有设置；校验通过才一次性写入。兼容旧版裸 config 备份。
     */
    fun importJson(ctx: Context, raw: String): Boolean = runCatching {
        val root = JSONObject(raw)
        val cfgObj: JSONObject
        var themeId: Int? = null
        var dark: Boolean? = null
        if (root.has("backupVersion")) {
            require(root.optString("app") == "jitiao")
            require(root.optInt("backupVersion", -1) in 1..2)
            cfgObj = root.optJSONObject("config") ?: return@runCatching false
            root.optJSONObject("ui")?.let { ui ->
                if (ui.has("theme_id")) {
                    val t = ui.opt("theme_id")
                    require(t is Int && t in JitiaoThemes.all.indices)
                    themeId = t
                }
                if (ui.has("dark")) {
                    val d = ui.opt("dark")
                    require(d is Boolean)
                    dark = d
                }
            }
        } else {
            // 旧版备份：裸 config 对象
            require(root.has("rules") || root.has("enabled") || root.has("default"))
            cfgObj = root
        }
        val clean = validateConfig(cfgObj) ?: return@runCatching false
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY, clean.toString()).apply()
        if (themeId != null || dark != null) {
            val e = ctx.getSharedPreferences("jitiao_ui", Context.MODE_PRIVATE).edit()
            themeId?.let { e.putInt("theme_id", it) }
            dark?.let { e.putBoolean("dark", it) }
            e.apply()
        }
        true
    }.getOrElse { false }
}

/** root 写通道：有 root 时用 su 写 CTS 配置（不依赖文件权限）；没有时回落直写。 */
object RootShell {
    @Volatile
    private var cached: Boolean? = null
    // v0.3.30 诊断：su 耗时统计（卡死判案：su 是不是被拖死/超时多少次）
    @Volatile var suCount = 0; private set
    @Volatile var suTimeouts = 0; private set
    @Volatile var suLastMs = 0L; private set
    @Volatile var suMaxMs = 0L; private set
    // v0.3.32 保守熔断（Issue #10：20:50 su 无输出、init SIGABRT、桌面 ANR，
    // su 最近 2124ms/最慢 5032ms）：单次超时熔断 120 秒、连续 2 次失败
    // （无输出/非零）熔断 90 秒、单次慢 su（≥3 秒，短命令）熔断 60 秒。
    // 熔断期 GPU 不钉新档、已钉放手一次、CPU 写档/识别对账/监测 root
    // 采样全部停手，只许放手那一次 su。宁可不接管，不拖垮系统。
    @Volatile var suCooldownUntil = 0L; private set
    @Volatile var suCooldownReason: String = ""; private set
    @Volatile var suCooldownCount = 0; private set
    @Volatile var suFailStreak = 0; private set
    @Volatile var suSlowCount = 0; private set
    fun suCoolingDown(): Boolean = System.currentTimeMillis() < suCooldownUntil
    fun suCooldownRemainSec(): Long =
        maxOf(0L, suCooldownUntil - System.currentTimeMillis()) / 1000

    // v0.3.34 减负（888 机实锤：开 GPU 调度卡得飞起、「那么多轮检测」）：
    // ①近一分钟 su 次数记账，诊断段直接看减负是否生效；
    // ②全局 su 串行门——巡检/悬浮窗采样/写档/识别此前各起各的 su，
    //   热机上并发 fork 堆叠互相拖慢（su 最慢 5.3 秒实证），现在同一
    //   时刻只跑一条，排队等待不计入 su 耗时统计；
    // ③减负态：热限频/su 慢/su 熔断触发，周期性 root 活动（巡检读、
    //   悬浮窗 root 批读、模块巡查、对账）全部暂停，钉档放手，
    //   退避指数拉长（同类触发间隔<5 分钟翻倍，封顶 10 分钟），
    //   冷却期满后巡检按热状态确认再逐步接回。减负态比熔断软：
    //   用户切应用的 CPU 写档照常（那是事件不是轮询），GPU 新钉暂停。
    private val suGate = java.util.concurrent.Semaphore(1, true)
    private val suTimes = ArrayDeque<Long>()
    @Volatile var suQueueMaxMs = 0L; private set
    // v0.3.36 冲突审查：串行门此前 acquire() 无上限——热机上一条 su
    // 拖 14 秒，后面周期请求全排队、过期了还挨个执行（排队最久
    // 13.4 秒实证），排队本身又占线程互相拖。现在排队有上限：
    // 可丢弃的周期读等 1.2 秒拿不到门就丢（下一轮再读，数旧一点
    // 无妨）；普通请求等 8 秒封顶丢弃过期请求，绝不无限排。
    // 放手/恢复原值类走 queueWaitMs=-1 不丢（安全动作必须落地）。
    @Volatile var suDropped = 0; private set
    @Volatile var suQueueDepth = 0; private set
    @Volatile var suQueueDepthMax = 0; private set
    // 每类 su 耗时分布（诊断段）：哪类在吃 su 一眼定案
    class SuTagStat { var count = 0; var totalMs = 0L; var maxMs = 0L; var dropped = 0 }
    private val suTagStats = mutableMapOf<String, SuTagStat>()
    fun suTagDiag(): String = synchronized(this) {
        if (suTagStats.isEmpty()) return "su分类：无"
        "su分类：" + suTagStats.entries.sortedByDescending { it.value.totalMs }
            .joinToString("；") { (tag, s) ->
                "$tag ${s.count}次 均${if (s.count > 0) s.totalMs / s.count else 0}ms " +
                    "最慢${s.maxMs}ms" + if (s.dropped > 0) " 丢${s.dropped}" else ""
            } + " 排队峰值=${suQueueDepthMax} 丢弃共=${suDropped}次"
    }
    /** FPS 探针 dumpsys 入同一本账（不占门，只记账，诊断同表排序） */
    fun noteExternal(tag: String, ms: Long) {
        synchronized(this) {
            suTagStats.getOrPut(tag) { SuTagStat() }.apply {
                count++; totalMs += ms; if (ms > maxMs) maxMs = ms
            }
        }
    }
    private fun inferSuTag(cmd: String): String = when {
        cmd == "id -u" -> "探root"
        "dumpsys" in cmd || "logcat" in cmd || "exit-info" in cmd -> "诊断dumpsys"
        "pidof" in cmd -> "查活"
        "cur_powermode" in cmd || "MW_CpuSpeedController/config" in cmd -> "CPU写档"
        "min_freq" in cmd || "thermal_pwrlevel" in cmd || "gpufreq" in cmd ||
            "kgsl" in cmd || "devfreq" in cmd -> "GPU钉放"
        "JM " in cmd || "thermal_zone" in cmd -> "监测批读"
        "settings " in cmd -> "无障碍"
        "module.prop" in cmd || "disable" in cmd || "/data/adb" in cmd -> "模块巡查"
        "log.txt" in cmd && "printf" in cmd -> "写日志"
        "cat " in cmd -> "读文件"
        else -> "其他"
    }
    fun suLastMinute(): Int = synchronized(this) {
        val cut = System.currentTimeMillis() - 60_000
        while (suTimes.isNotEmpty() && suTimes.first() < cut) suTimes.removeFirst()
        suTimes.size
    }

    @Volatile var shedUntil = 0L; private set
    @Volatile var shedReason: String = ""; private set
    @Volatile var shedCount = 0; private set
    @Volatile private var shedLevel = 0
    @Volatile private var lastShedEndAt = 0L
    fun shedding(): Boolean = System.currentTimeMillis() < shedUntil
    fun shedRemainSec(): Long =
        maxOf(0L, shedUntil - System.currentTimeMillis()) / 1000

    /** 进入/延长减负态。baseSec 为首触发退避秒数，5 分钟内再触发翻倍封顶 600 秒。 */
    fun enterShed(reason: String, baseSec: Long) {
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (now >= shedUntil) {
                shedLevel = if (now - lastShedEndAt < 300_000 && lastShedEndAt != 0L)
                    minOf(shedLevel + 1, 3) else 0
                shedCount++
            }
            val dur = minOf(baseSec shl shedLevel, 600L)
            val until = now + dur * 1000
            if (until > shedUntil) {
                shedUntil = until
                shedReason = reason
                lastShedEndAt = until
            }
        }
    }

    fun shedDiag(): String =
        "减负态=${if (shedding()) "开" else "关"} 退避剩余=${shedRemainSec()}秒 " +
            "原因=${shedReason.ifEmpty { "-" }} 累计减负=${shedCount}次 近一分钟su=${suLastMinute()}次"

    fun hasRoot(): Boolean {
        cached?.let { return it }
        val ok = suOut("id -u", 3)?.trim() == "0"
        cached = ok
        return ok
    }

    fun reset() { cached = null }

    /** 用 root 写档并追加一行 [JITIAO] 日志。mode 来自枚举、pkg 是系统包名，均可安全拼串。 */
    fun writeMode(
        mode: String, pkg: String, ts: String,
        modePath: String = "/storage/emulated/0/Android/MW_CpuSpeedController/config.txt"
    ): Boolean {
        val dir = "/storage/emulated/0/Android/MW_CpuSpeedController"
        val modeDir = modePath.substringBeforeLast('/')
        val cmd = "mkdir -p $dir $modeDir; printf %s '$mode' > $modePath; " +
            "printf '%s\n' '[$ts] JITIAO: $pkg -> $mode' >> $dir/log.txt"
        return suOut(cmd, 3) != null
    }

    /**
     * uperf 写档：往 cur_powermode.txt 写档位名并回读核验。
     * 回读三态：读到的就是目标档=落地；读到且是另一个合法档=真失败（返回 false，调用方按写败处理）；
     * 读不到/读不懂=无证据——写入命令本身已成功，按旧行为算成功，只在日志里注明没核验到，绝不当成值不对。
     * 对账日志仍追加到 CTS 目录的 log.txt（那是极调自己的日志、与后端无关，日志页照常读）。
     */
    fun writeModeUperf(mode: String, pkg: String, ts: String): Boolean {
        val dir = Backends.CTS_DIR
        // 写档＋回读＋按回读结果写日志，一条 su 全做；回读值仍回传 Kotlin
        // 按三态判定成败（读到目标=落地、读到别的合法档=真失败、读不到=无据算成功）。
        // v0.3.29 修（888 机卡死链一环）：日志追加绝不能决定写档成败——
        // 没装 CS 的机器上 CTS 目录不存在，追加必失败、退出码非零，
        // 此前每次 uperf 写档都被误判失败（档其实写进去了），lastMode
        // 永不落、每切一次应用重写一次＋守护查活，su 风暴。追加一律
        // || true，成败只看写入＋回读三态。写法照 uperf 官方 echo 带换行。
        val cmd = "printf '%s\\n' '$mode' > ${Backends.UPERF_FILE} || exit 1; " +
            "rb=\$(cat ${Backends.UPERF_FILE} 2>/dev/null); printf %s \"\$rb\"; " +
            "if [ \"\$rb\" = '$mode' ]; then " +
            "printf '%s\\n' '[$ts] JITIAO: $pkg -> $mode (uperf)' >> $dir/log.txt 2>/dev/null || true; " +
            "else case \"\$rb\" in powersave|balance|performance|fast) " +
            "printf '%s\\n' '[$ts] JITIAO: $pkg -> $mode (uperf) 回读不符:\$rb' >> $dir/log.txt 2>/dev/null || true;; " +
            "*) printf '%s\\n' '[$ts] JITIAO: $pkg -> $mode (uperf,回读无据)' >> $dir/log.txt 2>/dev/null || true;; esac; fi; true"
        val out = suOut(cmd) ?: return false
        val rb = out.trim()
        return rb == mode || rb !in SchedStore.MODES
    }

    /**
     * 跑一条 su 并拿输出。读输出放子线程、主线程 waitFor 超时——
     * su 挂死时超时真生效并强杀，不再被 readText 永久拖死。
     */
    @Volatile private var suSlowStreak = 0
    @Volatile private var suSlowStreakAt = 0L

    /**
     * @param droppable 周期读/写日志类：门忙等 1.2 秒就丢，下一轮再来。
     * @param queueWaitMs 排队上限；-1=不丢（放手/恢复原值等安全动作）。
     * 丢弃返回 null 且不计失败连击——是自己主动丢的，不是系统挣扎。
     */
    fun suOut(
        cmd: String, timeoutSec: Long = 5, tag: String? = null,
        droppable: Boolean = false, queueWaitMs: Long = if (droppable) 1_200 else 8_000
    ): String? {
        val suTag = tag ?: inferSuTag(cmd)
        // v0.3.36 速率门：风暴本身要熔断——近一分钟 su≥10 时
        // 可丢弃周期读直接跳过（旧版 18 条快 su 永不触发减负）
        if (droppable && suLastMinute() >= 10) {
            synchronized(this) {
                suDropped++
                suTagStats.getOrPut(suTag) { SuTagStat() }.dropped++
            }
            return null
        }
        val q0 = System.currentTimeMillis()
        synchronized(this) {
            suQueueDepth++
            if (suQueueDepth > suQueueDepthMax) suQueueDepthMax = suQueueDepth
        }
        val got = try {
            if (queueWaitMs < 0) { suGate.acquire(); true }
            else suGate.tryAcquire(queueWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        } finally {
            synchronized(this) { suQueueDepth-- }
        }
        if (!got) {
            synchronized(this) {
                suDropped++
                suTagStats.getOrPut(suTag) { SuTagStat() }.dropped++
            }
            return null
        }
        val queueMs = System.currentTimeMillis() - q0
        // 排队期间进了减负/熔断：周期读放弃，不泄洪
        if (droppable && (shedding() || suCoolingDown())) {
            suGate.release()
            synchronized(this) {
                suDropped++
                suTagStats.getOrPut(suTag) { SuTagStat() }.dropped++
            }
            return null
        }
        val t0 = System.currentTimeMillis()
        val r = try {
            suOutInner(cmd, timeoutSec, droppable, queueWaitMs < 0)
        } finally {
            suGate.release()
        }
        val ms = System.currentTimeMillis() - t0
        synchronized(this) {
            suCount++; suLastMs = ms; if (ms > suMaxMs) suMaxMs = ms
            suTagStats.getOrPut(suTag) { SuTagStat() }.apply {
                count++; totalMs += ms; if (ms > maxMs) maxMs = ms
            }
            if (queueMs > suQueueMaxMs) suQueueMaxMs = queueMs
            suTimes.addLast(System.currentTimeMillis())
            while (suTimes.isNotEmpty() &&
                suTimes.first() < System.currentTimeMillis() - 60_000
            ) suTimes.removeFirst()
            val timedOut = r == null && ms >= timeoutSec * 1000 - 200
            fun trip(sec: Long, why: String) {
                val until = System.currentTimeMillis() + sec * 1000
                if (until > suCooldownUntil) {
                    suCooldownUntil = until
                    suCooldownReason = why
                    suCooldownCount++
                }
                // 熔断必然伴随减负：周期 root 全停，退避同长起步
                enterShed(why, sec)
            }
            when {
                timedOut -> {
                    suTimeouts++; suFailStreak++
                    trip(120, "su超时${ms}ms(上限${timeoutSec}s)")
                }
                r == null && ms >= 1_000 -> {
                    // 慢失败才算系统挣扎；快速非零多是节点/文件不存在
                    // （pidof 没进程、cat 缺文件），不误伤熔断
                    suFailStreak++
                    if (suFailStreak >= 2) trip(90, "su连续慢失败${suFailStreak}次(最近${ms}ms)")
                }
                r == null -> Unit // 快速失败：无证据，不计数不清零
                ms >= 3_000 && timeoutSec <= 5 && cmd != "id -u" -> {
                    suSlowCount++; suFailStreak = 0
                    trip(60, "su过慢${ms}ms")
                }
                else -> suFailStreak = 0
            }
            // v0.3.34 软减负：短 su 连续两次 ≥1.2 秒（还没到熔断线，
            // 但系统明显挣扎）就进减负态停周期检测，不等拖到超时。
            // 长命令（导出 dumpsys/logcat，timeout>5）不算。
            if (timeoutSec <= 5 && cmd != "id -u") {
                if (ms >= 1_200) {
                    val now = System.currentTimeMillis()
                    suSlowStreak = if (now - suSlowStreakAt < 60_000) suSlowStreak + 1 else 1
                    suSlowStreakAt = now
                    if (suSlowStreak >= 2 && !suCoolingDown()) {
                        suSlowStreak = 0
                        enterShed("su连续偏慢(最近${ms}ms)", 60)
                    }
                } else if (ms < 600) {
                    suSlowStreak = 0
                }
            }
        }
        return r
    }

    // v0.3.41 常驻 su 会话（学 CT 常驻守护的落点，只学方法）：此前每条
    // 命令 fork 一次 su -c，888 机单条 100–378ms，游戏里 14 条/分钟，
    // LMK Supercritical 内存压力下 fork＋Magisk＋phantom 追踪放大卡顿
    // （Issue #19：钉放 28 次、丢弃 8 次、进程连环被杀）。短命令改走
    // 一条常驻 root shell：子 shell 包裹（exit 只退子 shell）、唯一标记
    // 带退出码、读到标记算完。会话死/超时就杀掉重建；安全动作
    // （放手/恢复，queueWaitMs<0）会话失败再走旧 exec 兜底一次，
    // 可丢弃周期读不重试。长命令（安装/导出，timeout>5）仍旧 exec。
    private var suProc: Process? = null
    private var suWriter: java.io.BufferedWriter? = null
    @Volatile private var suLines = java.util.concurrent.LinkedBlockingQueue<String>()
    @Volatile private var suSeq = 0

    private fun killSuSession() {
        runCatching { suWriter?.close() }
        runCatching { suProc?.destroyForcibly() }
        suProc = null; suWriter = null
        suLines = java.util.concurrent.LinkedBlockingQueue()
    }

    private fun suSession(): java.io.BufferedWriter? {
        suWriter?.let { if (suProc?.isAlive == true) return it }
        killSuSession()
        val p = runCatching { Runtime.getRuntime().exec(arrayOf("su")) }.getOrNull()
            ?: return null
        suProc = p
        // v0.3.43 每会话独立队列：旧读线程的 EOF 只落进旧队列，
        // 不串进新会话误杀（审查新风险1）
        val lines = java.util.concurrent.LinkedBlockingQueue<String>()
        suLines = lines
        Thread {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { lines.put(it) }
            }
            lines.put("\u0000EOF")
        }.apply { isDaemon = true; name = "jitiao-su-reader"; start() }
        // stderr 丢弃式排空：长驻会话下 readBytes 会无界囤内存（审查新风险2）
        Thread {
            runCatching {
                val buf = ByteArray(4096)
                while (p.errorStream.read(buf) >= 0) { /* 读了就扔 */ }
            }
        }.apply { isDaemon = true; start() }
        val w = p.outputStream.bufferedWriter()
        suWriter = w
        return w
    }

    /** 常驻会话跑一条；返回 null=失败/超时/非零（与旧语义一致）。 */
    private fun suSessionOut(cmd: String, timeoutSec: Long): String? {
        val w = suSession() ?: return null
        val lines = suLines
        // 标记带随机后缀，命令输出恰含同名行也撞不上（审查新风险4）
        val marker = "JM_SU_END_${++suSeq}_${(System.nanoTime() and 0xFFFFFF).toString(16)}"
        return try {
            lines.clear()
            // 子 shell 包裹：命令里的 exit/cd 不污染常驻会话；
            // ec 记退出码，标记行回传，语义与 exec 版一致
            w.write("($cmd); ec=\$?; echo; echo $marker:\$ec\n")
            w.flush()
            val deadline = System.currentTimeMillis() + timeoutSec * 1000
            val out = mutableListOf<String>()
            var overflow = false
            while (true) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) { killSuSession(); return null }
                val line = lines.poll(remain, java.util.concurrent.TimeUnit.MILLISECONDS)
                    ?: run { killSuSession(); return null }
                if (line == "\u0000EOF") { killSuSession(); return null }
                if (line.startsWith("$marker:")) {
                    val ec = line.substringAfter(':').trim().toIntOrNull()
                    if (ec != 0) return null
                    // 输出超 4000 行被截过：宁可判失败也不给残缺输出
                    // 让调用方按错数据决策（审查新风险3）
                    if (overflow) return null
                    // 标记前是我们 echo 的空行，去掉恰好一行
                    if (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
                    return if (out.isEmpty()) "" else out.joinToString("\n") + "\n"
                }
                if (out.size < 4000) out += line else overflow = true
            }
            @Suppress("UNREACHABLE_CODE") null
        } catch (_: Exception) {
            killSuSession()
            null
        }
    }

    private fun suExecOut(cmd: String, timeoutSec: Long): String? = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        var out: String? = null
        val reader = Thread {
            out = runCatching { p.inputStream.bufferedReader().readText() }.getOrNull()
        }
        reader.isDaemon = true
        reader.start()
        // stderr 同步排空，免得管道塞满把 su 堵死
        Thread { runCatching { p.errorStream.readBytes() } }.apply { isDaemon = true; start() }
        if (!p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly()
            null
        } else {
            reader.join(1000)
            if (p.exitValue() == 0) out ?: "" else null
        }
    }.getOrNull()

    private fun suOutInner(
        cmd: String, timeoutSec: Long, droppable: Boolean, safety: Boolean
    ): String? {
        if (timeoutSec > 5) return suExecOut(cmd, timeoutSec)
        val r = suSessionOut(cmd, timeoutSec)
        if (r != null) return r
        // 会话失败：安全动作与不可丢弃命令（切档写/GPU 钉放）旧 exec
        // 兜底一次，绝不因会话偶发死亡丢动作再等下一轮纠正放大卡顿；
        // 可丢弃周期读不重试。写类命令幂等，重复执行无碍（审查新风险5）
        return if (safety || !droppable) suExecOut(cmd, timeoutSec) else null
    }

    /** root 列全部第三方包名：绕开 HyperOS 对普通应用的「应用列表」拦截。 */
    fun listThirdPartyPackages(): List<String>? {
        val out = suOut("pm list packages -3") ?: return null
        return out.lineSequence()
            .map { it.trim().removePrefix("package:") }
            .filter { it.isNotEmpty() }
            .toList()
    }

    /**
     * root 自我重装：侧载应用被 Android 13+「受限设置」拦住无障碍（手动开也灰）。
     * 经 shell（pm install）装的包不受此限——把自己的 apk 复制出来用 pm 重装一次即可解除，数据保留。
     * 返回 pm 的输出（Success 代表成功）；重装过程中本应用进程可能被系统重启。
     */
    fun reinstallSelf(ctx: Context): String? = runCatching {
        val src = ctx.applicationInfo.sourceDir
        val cmd = "cp '$src' /data/local/tmp/jitiao-reinstall.apk && pm install -r -i com.android.shell /data/local/tmp/jitiao-reinstall.apk"
        suOut(cmd, 30)?.trim()?.ifEmpty { null }
    }.getOrNull()

    /** root 一键开启本应用的无障碍服务（往 secure 设置里追加自己，保留已有的）。 */
    fun enableOwnAccessibility(ctx: Context): Boolean {
        val flat = ctx.packageName + "/" + ctx.packageName + ".SchedService"
        val cur = suOut("settings get secure enabled_accessibility_services")?.trim()
            ?.takeIf { it != "null" } ?: ""
        if (flat in cur) return suOut("settings put secure accessibility_enabled 1") != null
        val joined = if (cur.isEmpty()) flat else "$cur:$flat"
        return suOut("settings put secure enabled_accessibility_services '$joined'; settings put secure accessibility_enabled 1") != null
    }

    /** v0.3.33：无障碍开关开着但服务没连上（进程被系统杀后没重绑，
     *  Issue #12 实证：服务未运行、悬浮窗未创建）——root 把自己从
     *  enabled 列表摘下再挂回，逼系统重新绑定，不用用户手动关开。 */
    fun rebindOwnAccessibility(ctx: Context): Boolean {
        val flat = ctx.packageName + "/" + ctx.packageName + ".SchedService"
        val cur = suOut("settings get secure enabled_accessibility_services")?.trim()
            ?.takeIf { it != "null" } ?: ""
        if (flat !in cur) return enableOwnAccessibility(ctx)
        val without = cur.split(":").filter { it.isNotEmpty() && it != flat }
            .joinToString(":")
        val off = if (without.isEmpty()) "settings put secure enabled_accessibility_services ''"
        else "settings put secure enabled_accessibility_services '$without'"
        return suOut(
            "$off; sleep 1; settings put secure enabled_accessibility_services '$cur'; " +
                "settings put secure accessibility_enabled 1"
        ) != null
    }
}

/**
 * 调度后端：CTS（写 MW_CpuSpeedController/config.txt）与 uperf（写 cur_powermode.txt）。
 * 谁在跑只认实物识别（BackendId 三重证据），没有期望选项、没有「盲选一家」
 * 这条路：识别不出就不接管。
 * 极调内部档位名（powersave/balance/performance/fast）与 uperf 的合法档位名恰好一一对应，写档无需转码：
 * 省电=powersave、均衡=balance、游戏（性能）=performance、极速（最高档）=fast。
 * uperf 自己的 perapp_powermode.txt 是它的原生分应用规则，极调不碰，只写 cur_powermode.txt。
 */
object Backends {
    enum class Kind { CTS, UPERF }

    const val UPERF_FILE = "/data/media/0/Android/yc/uperf/cur_powermode.txt"
    const val CTS_DIR = "/storage/emulated/0/Android/MW_CpuSpeedController"

    fun label(kind: Kind): String = if (kind == Kind.UPERF) "uperf" else "CTS"
}

/**
 * 实物识别的持有者：事件触发（服务启动／打开界面／设置页手动「重新识别」），
 * 不常驻轮询。接管动作执行前若缓存过期（5 分钟），就在当前后台线程现认一遍，
 * 不许拿过期结果动手。识别结果同时存一份「上次识别结果」到 prefs，唯一用途
 * 是下次识别时对照、提示差异——不驱动任何写入或启停动作（v0.3.9 的交接已退役）。
 */
object Recognition {
    @Volatile var current: BackendId.Result? = null
        private set
    @Volatile private var atMs = 0L
    private val lock = Any()
    private const val LAST_KEY = "last_recognized"

    fun recognize(ctx: Context): BackendId.Result = synchronized(lock) {
        // v0.3.36 单飞合并：锁内先查缓存新鲜度，N 个等待者只探一次
        val cur0 = current
        if (cur0 != null && cur0.readable &&
            System.currentTimeMillis() - atMs < 60_000) return@synchronized cur0
        val r = BackendProbe.collect()
        // v0.3.30：探针瞬时读不到（卡顿时 su 超时/无 END 标记）是无证据，
        // 不是「没装调度」——不许覆盖上次可读结论，否则切档口径与识别
        // 结论打架（888 机 uperf 在跑却记「没认出调度」实证）。保留旧
        // 结论并刷新时间戳节流重探；从没读到过才如实报识别不了。
        val prevResult = current
        if (!r.readable && prevResult != null && prevResult.readable) {
            // v0.3.36：不可读不刷新 atMs，过期结论不许永不过期
            return@synchronized prevResult
        }
        current = r
        atMs = System.currentTimeMillis()
        val prefs = ctx.getSharedPreferences("jitiao", Context.MODE_PRIVATE)
        val prev = prefs.getString(LAST_KEY, null)
        if (prev != null && prev != r.verdict.name) {
            MonitorLog.log("识别", "后端状态与上次不同（$prev → ${r.verdict.name}），以实物为准")
        }
        prefs.edit().putString(LAST_KEY, r.verdict.name).apply()
        r
    }


    @Volatile private var lastNullProbeAt = 0L

    /** 接管动作前的现解：认出在跑的结论缓存 60 秒（v0.3.33 从 5 分钟
     *  缩短，模块中途被关能及时发现）；没认出的结论只缓存
     *  10 秒就重探——进程重启后首探瞬时读不到/uperf 恰在重启，旧版把
     *  null 缓存满 5 分钟，切档一直记「没认出调度」而识别页现探是
     *  uperf 在跑（Issue #9 实证：su 共 12 次+lastMode 空=进程刚重启）。
     *  null = 不接管，不许动手。 */
    fun kindForAction(ctx: Context): Backends.Kind? {
        val c = current
        val now = System.currentTimeMillis()
        if (c != null && c.activeKind() != null && now - atMs < 60_000) return c.activeKind()
        // su 熔断中不重探识别（探针是一整批 su），用缓存结论/不接管
        if (RootShell.suCoolingDown()) return c?.activeKind()
        if (c != null && c.activeKind() == null && now - lastNullProbeAt < 10_000) return null
        val r = recognize(ctx)
        if (r.activeKind() == null) lastNullProbeAt = System.currentTimeMillis()
        return r.activeKind()
    }
}

/**
 * uperf 接管（第一期，设计稿《极调接管uperf设计稿-2026-12-07》；
 * v0.3.11 按《极调调度切换交接协议设计稿》修正：接管前提是实物识别
 * 认出 uperf 在跑，运行时交接已退役，极调不代劳任何后端的启停装卸）。
 *
 * 本期三件事：①读状态（当前档 / 存活 / uperf_log 尾巴，界面可见）；
 * ②启停守护（事件触发查活，借 libuperf.sh 的 uperf_start/uperf_stop，不轮询）；
 * ③高通 GPU 上下限一个旋钮打通全链（解析→存原值→写入→重启→回读核验→回滚/降级）。
 * 纯逻辑在 UperfGpuCore（离线 harness 编同一份验）；MTK 的 GpuControl 一字未动。
 * 没有 uperf 的机器：resolve 不是 UPERF 就直接返回，行为与 v0.3.8 一致（静默不生效、不报错）。
 */
object UperfGpu {
    private const val USER_DIR = "/data/media/0/Android/yc/uperf"
    private const val CONFIG = "$USER_DIR/uperf.json"
    private const val UPERF_LOG = "$USER_DIR/uperf_log.txt"
    private const val MODULE_PROP = "/data/adb/modules/uperf/module.prop"
    private const val LIBUPERF = "/data/adb/modules/uperf/script/libuperf.sh"
    private const val LOG = "/storage/emulated/0/Android/MW_CpuSpeedController/log.txt"
    private const val STATE_KEY = "uperf_gpu_state"

    private val lock = Any()
    @Volatile private var lastReconcileAt = 0L

    /**
     * 直钉路线开关：uperf 在跑但配置里没有可接管的 GPU 旋钮（或键不全/骨架变了）时为 true，
     * GpuControl 改走 kgsl 直钉（按应用 GPU 档写 min_freq 地板，不改 uperf.json）。
     * 配置旋钮接管成功时为 false，两条路永不同时动手，免得和 uperf 抢写同一节点。
     */
    @Volatile var directPinActive: Boolean = false
        private set

    /** 进程刚起、还没对账时，先按上次落盘的降级状态预置直钉开关，免得首个切应用事件走错路。 */
    fun primeDirectFlag(ctx: Context) {
        val st0 = loadState(ctx)
        directPinActive = st0.route == "direct" || st0.degraded != null
    }

    /** 直钉真动作记进「最近动作」（降级说明本身不算动作，不许再往这里写）。 */
    fun noteDirectAction(ctx: Context, what: String) {
        // 不拿 Uperf 锁：调用方 GpuControl 正持自己的锁，而 reconcile 持 Uperf 锁时
        // 会反过来叫 GpuControl.releaseKgsl，两边都拿就是死锁。prefs 读写竞态
        // 最多丢一行「最近动作」，可接受。
        val st = loadState(ctx)
        st.lastAction = what
        saveState(ctx, st)
    }

    private class State {
        var versionCode: Int = -1
        var orig: Map<String, Pair<Long, Long>>? = null      // YC 原值，first-write-wins
        var written: Map<String, Pair<Long, Long>>? = null   // 极调上次写入的阶梯值
        var fileSha: String? = null                          // 上次处理后 uperf.json 的指纹
        var knobMin: String? = null
        var knobMax: String? = null
        var degraded: String? = null
        var route: String = ""                               // direct=极调接管 / config_gpu_yield=配置带GPU避让
        var pending: Boolean = false                         // 无证据待查
        var lastAction: String = ""
    }

    private fun State.knobs(): UperfGpuCore.GpuKnobs? {
        val mn = knobMin ?: return null
        val mx = knobMax ?: return null
        // 对账只需要键名（认路径的解析在写入路径上做），路径位留空
        return UperfGpuCore.GpuKnobs(mn, mx, "", "")
    }

    private fun pairsToJson(m: Map<String, Pair<Long, Long>>): JSONObject {
        val o = JSONObject()
        for ((k, v) in m) o.put(k, JSONObject().put("min", v.first).put("max", v.second))
        return o
    }

    private fun pairsFromJson(o: JSONObject?): Map<String, Pair<Long, Long>>? {
        if (o == null) return null
        val out = LinkedHashMap<String, Pair<Long, Long>>()
        for (mode in SchedStore.MODES) {
            val e = o.optJSONObject(mode) ?: return null
            val mn = e.optLong("min", -1)
            val mx = e.optLong("max", -1)
            if (mn <= 0 || mx <= 0) return null
            out[mode] = mn to mx
        }
        return out
    }

    private fun loadState(ctx: Context): State {
        val st = State()
        val raw = ctx.getSharedPreferences("jitiao", Context.MODE_PRIVATE).getString(STATE_KEY, null)
            ?: return st
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return st
        st.versionCode = o.optInt("versionCode", -1)
        st.orig = pairsFromJson(o.optJSONObject("orig"))
        st.written = pairsFromJson(o.optJSONObject("written"))
        st.fileSha = o.optString("fileSha").takeIf { it.isNotEmpty() }
        st.knobMin = o.optString("knobMin").takeIf { it.isNotEmpty() }
        st.knobMax = o.optString("knobMax").takeIf { it.isNotEmpty() }
        st.degraded = o.optString("degraded").takeIf { it.isNotEmpty() }
        st.route = o.optString("route")
        st.pending = o.optBoolean("pending", false)
        st.lastAction = o.optString("lastAction")
        return st
    }

    private fun saveState(ctx: Context, st: State) {
        val o = JSONObject()
            .put("versionCode", st.versionCode)
            .put("fileSha", st.fileSha ?: "")
            .put("knobMin", st.knobMin ?: "")
            .put("knobMax", st.knobMax ?: "")
            .put("degraded", st.degraded ?: "")
            .put("route", st.route)
            .put("pending", st.pending)
            .put("lastAction", st.lastAction)
        st.orig?.let { o.put("orig", pairsToJson(it)) }
        st.written?.let { o.put("written", pairsToJson(it)) }
        ctx.getSharedPreferences("jitiao", Context.MODE_PRIVATE).edit()
            .putString(STATE_KEY, o.toString()).apply()
    }

    private fun logLine(what: String) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        RootShell.suOut("printf '%s\\n' '[$ts] JITIAO: uperf GPU -> $what' >> $LOG")
    }

    fun alive(): Boolean = RootShell.suOut("pidof uperf")?.trim()?.isNotEmpty() == true

    /**
     * 借 uperf 自己的 libuperf.sh 启停，极调不自创启动命令。
     * $0 设成脚本自身路径（libuperf.sh 靠 $0 定位 pathinfo.sh）；start 整体后台跑（脚本内带 sleep），随后 pidof 对账。
     */
    private fun startUperf(): Boolean {
        RootShell.suOut("nohup sh -c '. \$0; uperf_start' $LIBUPERF >/dev/null 2>&1 &")
        for (i in 0 until 12) {
            if (alive()) return true
            Thread.sleep(500)
        }
        return alive()
    }

    private fun stopUperf(): Boolean {
        RootShell.suOut("sh -c '. \$0; uperf_stop' $LIBUPERF")
        Thread.sleep(300)
        return !alive()
    }

    private fun restartUperf(): Boolean {
        stopUperf()
        return startUperf()
    }

    @Volatile private var versionCodeCache: Int? = null
    private fun readVersionCode(): Int? {
        // 模块版本号进程内只读一次（对账每轮重读是白起 su）
        versionCodeCache?.let { return it }
        val vc = RootShell.suOut("grep '^versionCode=' $MODULE_PROP")
            ?.substringAfter("versionCode=")?.trim()?.toIntOrNull()
        if (vc != null) versionCodeCache = vc
        return vc
    }

    /** 写配置：先落极调自己的地盘，再 root 拷成同目录临时文件、改名替换，不让守护进程读到写一半的文件。 */
    private fun writeConfigAtomic(ctx: Context, newText: String): Boolean {
        val tmp = File(ctx.filesDir, "uperf_json_new")
        runCatching { tmp.writeText(newText) }.getOrElse { return false }
        val out = RootShell.suOut(
            "cp '${tmp.absolutePath}' $USER_DIR/.jitiao.tmp && mv $USER_DIR/.jitiao.tmp $CONFIG && echo OK"
        )
        return out?.trim() == "OK"
    }

    private enum class WriteOutcome { MATCH, MISMATCH_ROLLED, MISMATCH_UNROLLED, NO_EVIDENCE }

    /**
     * 写入链：改 presets → 原子替换 → 借脚本重启 → 回读核验三态。
     * 读到且不符=真失败：有 rollbackTo 就回滚并重启；读不到/读不懂=无证据：不回滚，调用方记待查。
     */
    private fun writeChainLocked(
        ctx: Context, st: State, root: JSONObject,
        knobs: UperfGpuCore.GpuKnobs,
        target: Map<String, Pair<Long, Long>>,
        rollbackTo: Map<String, Pair<Long, Long>>?
    ): WriteOutcome {
        UperfGpuCore.applyValues(root, knobs, target)
        val newText = root.toString()
        if (!writeConfigAtomic(ctx, newText)) return WriteOutcome.NO_EVIDENCE
        restartUperf()
        val rb = RootShell.suOut("cat $CONFIG")
        return when (UperfGpuCore.verify(target, rb, knobs, SchedStore.MODES)) {
            UperfGpuCore.Verify.MATCH -> {
                st.fileSha = UperfGpuCore.sha256(newText)
                WriteOutcome.MATCH
            }
            UperfGpuCore.Verify.NO_EVIDENCE -> {
                st.fileSha = UperfGpuCore.sha256(newText)
                WriteOutcome.NO_EVIDENCE
            }
            UperfGpuCore.Verify.MISMATCH -> {
                if (rollbackTo == null || rb == null) {
                    WriteOutcome.MISMATCH_UNROLLED
                } else {
                    val rbRoot = runCatching { JSONObject(rb) }.getOrNull()
                        ?: return WriteOutcome.MISMATCH_UNROLLED
                    UperfGpuCore.applyValues(rbRoot, knobs, rollbackTo)
                    val rbText = rbRoot.toString()
                    if (!writeConfigAtomic(ctx, rbText)) {
                        WriteOutcome.MISMATCH_UNROLLED
                    } else {
                        restartUperf()
                        st.fileSha = UperfGpuCore.sha256(rbText)
                        WriteOutcome.MISMATCH_ROLLED
                    }
                }
            }
        }
    }

    /** 放手：把 presets 的 GPU 旋钮恢复成存下的 YC 原值（旧版改写残留清理）。恢复没落地就保留 written 标记，下次再试。 */
    private fun restoreLocked(ctx: Context, st: State, why: String) {
        val orig = st.orig
        if (orig == null) {
            st.written = null
            saveState(ctx, st)
            return
        }
        val text = RootShell.suOut("cat $CONFIG")
        val root = text?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (text == null || root == null) {
            st.pending = true
            st.lastAction = "放手（$why）：读不到配置，待查"
            saveState(ctx, st)
            return
        }
        val knobs = UperfGpuCore.findGpuKnobs(root) ?: st.knobs()
        if (knobs == null) {
            st.written = null
            st.fileSha = UperfGpuCore.sha256(text)
            st.pending = false
            st.lastAction = "放手（$why）：配置已无 GPU 旋钮，按已恢复处理"
            saveState(ctx, st)
            logLine(st.lastAction)
            return
        }
        if (UperfGpuCore.currentValues(root, knobs, SchedStore.MODES) == orig) {
            st.written = null
            st.fileSha = UperfGpuCore.sha256(text)
            st.pending = false
            st.lastAction = "放手（$why）：已是 YC 原值"
            saveState(ctx, st)
            return
        }
        when (writeChainLocked(ctx, st, root, knobs, orig, null)) {
            WriteOutcome.MATCH -> {
                st.written = null
                st.pending = false
                st.lastAction = "放手（$why）：已恢复 YC 原值并回读确认"
                logLine(st.lastAction)
            }
            WriteOutcome.MISMATCH_ROLLED, WriteOutcome.MISMATCH_UNROLLED -> {
                st.pending = false
                st.lastAction = "放手（$why）：恢复回读不符，报警"
                logLine(st.lastAction)
            }
            WriteOutcome.NO_EVIDENCE -> {
                st.pending = true
                st.lastAction = "放手（$why）：已写入原值但回读无据，待查"
                logLine(st.lastAction)
            }
        }
        saveState(ctx, st)
    }

    /**
     * 主入口（事件触发：服务启动 / 切应用 / 开关切换），内部起线程。
     * 定版原则：配置没带 GPU 调度→极调接管直钉 kgsl；带了→避让不写 GPU 节点、
     * 不改 uperf.json。旧版改写 presets 的存量 written 先恢复 YC 原值。
     */
    private val reconcileRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    fun reconcile(ctx: Context, trigger: String) {
        // v0.3.29：单飞＋节流前置。此前每次切应用都起一个线程排队等锁，
        // 锁里还要跑整套识别 su 批读；su 慢时线程无限堆积、过期对账挨个执行。
        // v0.3.34：apply 对账节流 30 秒→180 秒（一次对账=识别批读+
        // 读配置等多条 su，切应用频繁时是隐藏大头）；减负/熔断中跳过
        if (trigger == "apply" &&
            System.currentTimeMillis() - lastReconcileAt < 180_000
        ) return
        if (trigger == "apply" && (RootShell.suCoolingDown() || RootShell.shedding())) return
        if (!reconcileRunning.compareAndSet(false, true)) return
        Thread {
            try {
                synchronized(lock) { reconcileLocked(ctx, trigger) }
            } finally {
                reconcileRunning.set(false)
            }
        }.start()
    }

    private fun reconcileLocked(ctx: Context, trigger: String) {
        val now = System.currentTimeMillis()
        if (trigger == "apply" && now - lastReconcileAt < 180_000) return
        // 节流时间戳先落：不是 uperf 在跑也算对过账，否则每次切应用
        // 都重跑整套识别批读（此前时间戳在判定之后才落）。
        lastReconcileAt = now
        val cfg = SchedStore.load(ctx)
        val rec = Recognition.recognize(ctx)
        if (rec.verdict != BackendId.Verdict.UPERF_RUNNING) return
        if (!RootShell.hasRoot()) return
        // 存活复用刚识别的证据（同一批 su 已 pidof 过），不再单独起 su 查活
        if (cfg.enabled && rec.uperfEvidence?.processAlive != true && !alive()) {
            val ok = startUperf()
            logLine(if (ok) "守护：uperf 没在跑，已借脚本拉起" else "守护：uperf 没在跑，借脚本拉起失败")
        }
        val st = loadState(ctx)
        directPinActive = st.route == "direct" || st.degraded != null
        if (!cfg.enabled || !cfg.gpuEnabled) {
            if (st.written != null) {
                restoreLocked(ctx, st, if (!cfg.enabled) "总开关关闭" else "GPU 总开关关闭")
            }
            GpuControl.releaseKgsl(ctx, if (!cfg.enabled) "off" else "gpu_off", sync = true)
            return
        }
        val text = RootShell.suOut("cat $CONFIG")
        if (text == null) {
            st.pending = true
            st.lastAction = "读不到 uperf.json，待查"
            saveState(ctx, st)
            return
        }
        val vc = readVersionCode()
        if (vc != null) st.versionCode = vc
        val evidence = UperfGpuCore.configGpuEvidence(text)
        if (evidence != null) {
            directPinActive = false
            GpuControl.releaseKgsl(ctx, "config_gpu_yield", sync = true)
            if (st.written != null) restoreLocked(ctx, st, "配置带 GPU 调度，极调避让")
            if (st.route != "config_gpu_yield") {
                logLine("这份 uperf 配置带 GPU 调度（$evidence），极调避让不写 GPU 节点")
            }
            st.route = "config_gpu_yield"
            st.degraded = null
            st.pending = false
            if (st.lastAction.startsWith("已降级：")) st.lastAction = ""
            saveState(ctx, st)
            return
        }
        if (st.written != null) restoreLocked(ctx, st, "改走直钉接管")
        if (st.route != "direct") {
            logLine("这份 uperf 配置没带 GPU 调度，极调接管直钉 kgsl（按应用 GPU 档，不改 uperf.json）")
        }
        st.route = "direct"
        st.degraded = "这份配置没有 kgsl GPU 旋钮"
        st.pending = false
        if (st.lastAction.startsWith("已降级：")) st.lastAction = ""
        directPinActive = true
        saveState(ctx, st)
    }


    private val guardianRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var lastGuardianAt = 0L

    /** 切档写败时的守护触发点：查一次活，死了借脚本拉起。单飞＋60 秒冷却，不陪写败一起刷 su。 */
    fun onModeWriteFailed(ctx: Context) {
        if (RootShell.suCoolingDown()) return
        val now = System.currentTimeMillis()
        if (now - lastGuardianAt < 60_000) return
        if (!guardianRunning.compareAndSet(false, true)) return
        lastGuardianAt = now
        Thread {
            try {
            synchronized(lock) {
                if (!RootShell.hasRoot()) return@synchronized
                val cfg = SchedStore.load(ctx)
                if (Recognition.current?.verdict != BackendId.Verdict.UPERF_RUNNING || !cfg.enabled) return@synchronized
                if (!alive()) {
                    val ok = startUperf()
                    logLine(
                        if (ok) "守护：切档失败后查活，uperf 没在跑，已拉起"
                        else "守护：切档失败后查活，uperf 没在跑，拉起失败"
                    )
                }
            }
            } finally {
                guardianRunning.set(false)
            }
        }.start()
    }

    data class UiStatus(
        val alive: Boolean,
        val mode: String?,
        val takeover: String,
        val lastAction: String,
        val logTail: String
    )

    /** 界面状态行（只读）：uperf 存活、当前档、GPU 接管状态、最近动作、uperf 自己的日志尾巴。 */
    fun uiStatus(ctx: Context): UiStatus {
        val st = loadState(ctx) // 只读：不回写 directPinActive（与 reconcile 竞态）
        // v0.3.34：存活+当前档+日志尾巴一条 su 全读（原 3 条）
        val merged = if (RootShell.hasRoot()) RootShell.suOut(
            "pidof uperf; echo ---; cat ${Backends.UPERF_FILE} 2>/dev/null; echo ---; tail -n 3 $UPERF_LOG 2>/dev/null; true"
        ) else null
        val parts = merged?.split("---")
        val isAlive = parts?.getOrNull(0)?.trim()?.isNotEmpty() == true
        val mode = parts?.getOrNull(1)?.trim()?.takeIf { it in SchedStore.MODES }
            ?: runCatching { File(Backends.UPERF_FILE).readText().trim() }.getOrNull()
                ?.takeIf { it in SchedStore.MODES }
        val cfg = SchedStore.load(ctx)
        val takeover = when {
            !cfg.gpuEnabled -> "未接管（GPU 总开关关）"
            st.route == "config_gpu_yield" ->
                "这份 uperf 配置带 GPU 调度，极调避让（不写 GPU 节点）"
            st.route == "direct" || st.degraded != null ->
                "这份 uperf 配置没带 GPU 调度，极调接管（按应用 GPU 档直钉 kgsl，不改配置）"
            st.written != null && st.pending -> "已写入，待对账确认"
            st.written != null -> "已接管（四档 GPU 边界按阶梯改写）"
            else -> "未接管"
        }
        val tail = parts?.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() } ?: ""
        // 存量去重：旧版把降级句写进了 lastAction，与 takeover 重复，显示层再挡一遍
        val last = if (st.lastAction.startsWith("已降级：")) "" else st.lastAction
        return UiStatus(isAlive, mode, takeover, last, tail)
    }
}

/**
 * GPU 钉档（天玑 gpufreqv2）：机制照极播 GpuBoost 的实证路径独立实现——
 * 读 gpu_working_opp_table 阶梯、按目标频率比例换算 idx、写 fix_target_opp_index 并回读核验。
 * 回读三态：读到且不符=真失败（回滚放手）；读不到=无证据（照旧记账，不冒充落地）。
 * 拉满时另把 GED custom_upbound/custom_boost 抬到顶档 level（原值先存、放手时还原）。
 * PPM/PEAK_POWER 围栏一概不碰。极播在前台时调用方直接放手让路。
 */
object GpuControl {
    private const val FIX = "/proc/gpufreqv2/fix_target_opp_index"
    private const val TABLE = "/proc/gpufreqv2/gpu_working_opp_table"
    private const val LOG = "/storage/emulated/0/Android/MW_CpuSpeedController/log.txt"
    private val lock = Any()
    @Volatile private var ladder: Map<Int, Long>? = null // idx -> kHz
    @Volatile private var ladderAbsent: Boolean = false
    @Volatile private var pinnedIdx: Int? = null

    // kgsl 直钉状态（uperf 配置没带 GPU 调度时）：原值持久化，进程被杀也能放手恢复
    @Volatile private var kgslPinnedMode: String? = null
    @Volatile private var kgslPinnedTarget: Long = 0
    @Volatile private var kgslPinnedMax: Long = 0 // 自己写的 max（巡检一并盯，thermal 改上限也算打架让开）
    @Volatile private var pinFailStreak = 0
    // v0.3.30：厂商热限频中（thermal_pwrlevel>0）不直钉——min_freq 地板
    // 顶着 thermal 的上限抢写是 888 机 v0.3.29 仍卡死的主嫌疑。限频中
    // 放手避让，巡检等 thermal 归零再按期望档接回。
    @Volatile private var thermalBlocked = false
    @Volatile private var thermalLogged = false
    // v0.3.32：热限频冷却期——限频一出现就放手并冷却 90 秒，冷却期内
    // 即使 thermal 归零也不重试钉档（Issue #8/#9：thermal 4→0→4 反复，
    // 归零瞬间接回等于追着限频打）。冷却期满且热状态确认清零才接回。
    @Volatile private var thermalCooldownUntil = 0L
    @Volatile private var thermalReason: String = ""
    @Volatile private var lastThermalState: String = "-"
    @Volatile private var lastReleaseReason: String = ""
    @Volatile private var suReleaseForCooldown = 0L
    @Volatile private var shedReleaseFor = 0L
    @Volatile private var shedLogFor = 0L
    private fun thermalCooling(): Boolean =
        System.currentTimeMillis() < thermalCooldownUntil
    private fun thermalRemainSec(): Long =
        maxOf(0L, thermalCooldownUntil - System.currentTimeMillis()) / 1000

    // v0.3.34：热避让冷却指数拉长——90→180→360→600 秒封顶，
    // 10 分钟无热事件才复位。888 实证 thermal 4→7→9 反复，固定
    // 90 秒冷却等于每分半钟把 676MHz 地板（顶频 840 的 80%）钉回去
    // 再热一轮；热机宁可不接管，冷却越久越不雪上加霜。
    @Volatile private var thermalStreak = 0
    @Volatile private var lastThermalAt = 0L

    /** 进入热避让：记原因、开冷却、已钉立即放手（只放一次）。 */
    private fun enterThermalBlock(ctx: Context, tag: String, reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastThermalAt > 600_000) thermalStreak = 0
        // 同一轮热事件内重复进入不叠加连击（冷却中本就不再探）
        if (!thermalCooling()) thermalStreak = minOf(thermalStreak + 1, 4)
        lastThermalAt = now
        val coolSec = minOf(90L shl (thermalStreak - 1).coerceAtLeast(0), 600L)
        thermalBlocked = true
        thermalReason = reason
        thermalCooldownUntil = maxOf(thermalCooldownUntil, now + coolSec * 1000)
        // 热限频同时进减负态：周期 root 检测全停，不止停钉档
        RootShell.enterShed("热限频避让：$reason", coolSec)
        if (!thermalLogged) {
            thermalLogged = true
            kgslLog(ctx, tag, "高通热避让：$reason，已放手并冷却${coolSec}秒（减负态，周期检测暂停），冷却期内不钉档")
            UperfGpu.noteDirectAction(ctx, "高通热限频/热状态不明，GPU 直钉避让冷却")
        }
        if (kgslPinnedMode != null) {
            lastReleaseReason = "热避让：$reason"
            releaseKgslLocked(ctx, tag)
        }
        setCurrent(null)
    }

    // ---------- 热限频接管（v0.3.35，用户定：不顶就和系统打架） ----------
    // 开关默认关，用户开才顶。顶法：写 thermal_pwrlevel=0 + max_pwrlevel=0
    // 抬回上限，再钉 min 地板；厂商改回就巡检重写（限频合并一条 su）。
    // 温度红线保命：GPU≥90℃ 或任一可信温区≥95℃ 立即放手+恢复 thermal
    // 原值+冷却 180 秒；温度读不到不顶（无据不冒险）。关开关即恢复避让。
    @Volatile private var thermalOverrideOn: Boolean = false
    @Volatile private var origThermalPwr: Long? = null
    @Volatile private var thermalWritten: Boolean = false
    @Volatile private var redlineUntil: Long = 0
    @Volatile private var lastTempC: Float = -1f
    @Volatile private var thermalFightCount: Int = 0
    private var tempZones: List<Pair<String, String>>? = null // path -> class

    fun setThermalOverride(on: Boolean, ctx: Context?) {
        thermalOverrideOn = on
        if (!on && thermalWritten && ctx != null) {
            Thread {
                synchronized(lock) {
                    restoreThermalLocked(ctx, "thermal_override_off")
                    // 关开关恢复避让：正钉着就放手，下轮按避让口径判
                    if (kgslPinnedMode != null) {
                        lastReleaseReason = "热限频接管已关，恢复避让放手"
                        releaseKgslLocked(ctx, "thermal_override_off")
                        setCurrent(null)
                    }
                }
            }.apply { isDaemon = true; start() }
        }
        if (on) {
            // 开开关清热避让冷却，按期望档立刻重试（顶）
            thermalCooldownUntil = 0
            thermalBlocked = false
            thermalLogged = false
            val m = desiredMode
            if (m != null) apply(m, desiredTag, desiredCtx ?: ctx)
        }
    }

    private fun thermalOverrideEnabled(ctx: Context?): Boolean {
        if (ctx != null) {
            thermalOverrideOn = SchedStore.load(ctx).thermalOverride
        }
        return thermalOverrideOn
    }

    /** 直读可信温区最高温（GPU/CPU/SoC），不起 su；读不到=null。 */
    private fun readMaxTempC(): Float? {
        val zones = tempZones ?: run {
            val found = mutableListOf<Pair<String, String>>()
            runCatching {
                File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }
                    ?.forEach { dir ->
                        val type = PerfPort.readText("${dir.absolutePath}/type") ?: return@forEach
                        val cls = PerfPort.thermalClassOf(type) ?: return@forEach
                        found += "${dir.absolutePath}/temp" to cls
                    }
            }
            if (found.isNotEmpty()) tempZones = found
            found
        }
        var best: Float? = null
        var gpuBest: Float? = null
        for ((path, cls) in zones) {
            val raw = PerfPort.readText(path) ?: continue
            val c = PerfPort.parseThermalTemp(raw) ?: continue
            if (best == null || c > best!!) best = c
            if (cls == "GPU" && (gpuBest == null || c > gpuBest!!)) gpuBest = c
        }
        if (best != null) lastTempC = best!!
        // 红线口径：GPU≥90 或任一温区≥95；返回值编码为触发值，
        // 未触发返回最高温（<90 时）或 89（90-94 的 CPU 温不误杀）
        return when {
            gpuBest != null && gpuBest!! >= 90f -> gpuBest
            best != null && best!! >= 95f -> best
            best == null -> null
            best!! >= 90f -> 89f
            else -> best
        }
    }


    /**
     * 尝试顶热限频。返回 true=已顶/可继续钉档；false=不顶（开关关/
     * 红线/温度无据），调用方走原避让。curThermal=当前 thermal_pwrlevel。
     */
    private fun tryThermalOverride(ctx: Context, tag: String, curThermal: Long?): Boolean {
        if (!thermalOverrideEnabled(ctx)) return false
        if (System.currentTimeMillis() < redlineUntil) return false
        val temp = readMaxTempC()
        if (temp == null) {
            kgslLog(ctx, tag, "热限频接管：温度读不到，不顶（无据不冒险）")
            return false
        }
        if (temp >= 90f) {
            redlineUntil = System.currentTimeMillis() + 180_000
            kgslLog(ctx, tag, "温度红线：${temp}℃，放手保命并冷却180秒")
            restoreThermalLocked(ctx, tag)
            return false
        }
        if (origThermalPwr == null && curThermal != null && curThermal > 0) {
            origThermalPwr = curThermal
        }
        // 打架熔断：只数「已顶过、厂商又改回后被迫重顶」的次数，
        // 正常巡检反复调用不计数，免误判打架停顶（审查新风险7）
        val nowMs = System.currentTimeMillis()
        val retop = thermalWritten && curThermal != null && curThermal > 0
        while (thermalTopTimes.isNotEmpty() && thermalTopTimes.first() < nowMs - 300_000) {
            thermalTopTimes.removeFirst()
        }
        if (retop && thermalTopTimes.size >= 2) {
            redlineUntil = nowMs + 180_000
            thermalTopTimes.clear()
            kgslLog(ctx, tag, "热限频接管：5分钟内重顶多次与厂商打架，停顶冷却180秒走避让（温度${temp}℃）")
            restoreThermalLocked(ctx, tag)
            return false
        }
        if (retop) thermalTopTimes.addLast(nowMs)
        val out = RootShell.suOut(
            "echo 0 > /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel 2>/dev/null; " +
                "echo 0 > /sys/class/kgsl/kgsl-3d0/max_pwrlevel 2>/dev/null; " +
                "cat /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel 2>/dev/null; echo ---; " +
                "cat /sys/class/kgsl/kgsl-3d0/max_gpuclk 2>/dev/null"
        )
        val thermRb = out?.split("---")?.getOrNull(0)?.trim()?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
        val capRb = out?.split("---")?.getOrNull(1)?.trim()?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
        thermalWritten = true
        lastOwnWriteAt = System.currentTimeMillis()
        if (thermRb == 0L) {
            thermalFightCount = 0
            kgslLog(ctx, tag, "热限频接管：thermal_pwrlevel 已顶到0（温度${temp}℃，上限回读=${capRb ?: "?"}）")
        } else {
            thermalFightCount++
            kgslLog(ctx, tag, "热限频接管：thermal 节点写不进/被改回（回读=${thermRb ?: "无据"}，第${thermalFightCount}次，温度${temp}℃），地板照钉顶住")
        }
        thermalBlocked = false
        thermalLogged = false
        return true
    }

    private fun restoreThermalLocked(ctx: Context, tag: String) {
        if (!thermalWritten) return
        thermalWritten = false
        val orig = origThermalPwr
        if (orig != null && orig > 0) {
            RootShell.suOut(
                "echo $orig > /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel 2>/dev/null; true",
                queueWaitMs = -1
            )
            kgslLog(ctx, tag, "热限频接管放手：thermal_pwrlevel 恢复原值 $orig")
        }
        origThermalPwr = null
    }

    // v0.3.41 热顶打架熔断：5 分钟内重顶 ≥3 次（厂商反复改回）就
    // 停顶冷却 180 秒走避让，不与厂商 thermal  daemon 无限抢写
    // （Issue #19：81.3℃ 顶 0、5 秒恢复 2、再顶再恢复）。
    private val thermalTopTimes = ArrayDeque<Long>()

    /** 放手时热恢复延迟：前台跳变造成的瞬时放手不立刻恢复
     *  thermal（45 秒内重钉直接续顶，少一轮顶/恢复抢写）；
     *  关屏/关开关/模块禁用等真放手立刻恢复。 */
    private fun restoreThermalDeferred(ctx: Context, tag: String) {
        if (!thermalWritten) return
        if (tag in setOf("screen_off", "off", "gpu_off", "module_disabled",
                "thermal_override_off")) {
            restoreThermalLocked(ctx, tag)
            return
        }
        Thread {
            Thread.sleep(45_000)
            synchronized(lock) {
                if (thermalWritten && kgslPinnedMode == null && desiredMode == null) {
                    restoreThermalLocked(ctx, tag)
                }
            }
        }.apply { isDaemon = true; name = "jitiao-thermal-restore"; start() }
    }

    @Volatile private var kgslNode: String? = null
    @Volatile private var loggedNoRoute: Boolean = false

    // ---------- GPU 避让（其他调度也在管 GPU 时极调让开） ----------
    // 钉档后记住自己写的值，巡检回读：读到且与自己写的不符才算证据（读不到=无据不判定），
    // 连续两次不符判定外部调度在管，极调停止写该节点并提示；手动重新识别、GPU 开关
    // 重开、或外部值稳定 5 分钟后接回。天玑 fix_target_opp_index 与高通 kgsl min_freq
    // 两条通道同规矩。极调自己的写入（切档/关屏/极播让路）记账排除：写入后 6 秒宽限、
    // 切新档清零 strike。
    @Volatile private var yielded: Boolean = false
    @Volatile private var yieldedAt: Long = 0
    @Volatile private var externalStrikes: Int = 0
    @Volatile private var lastOwnWriteAt: Long = 0
    @Volatile private var desiredMode: String? = null
    // v0.3.33：调度模块中途被关（disable 标记）——钉档放手且阻断重钉，
    // 直到识别确认模块重新在跑。防巡检/切应用立刻把地板钉回去打架。
    @Volatile var moduleDisabledBlock: Boolean = false
        private set

    fun setModuleDisabledBlock(block: Boolean, ctx: Context?) {
        if (block == moduleDisabledBlock) {
            if (block) apply(null, "module_disabled", ctx)
            return
        }
        moduleDisabledBlock = block
        if (block) {
            lastReleaseReason = "调度模块被禁用，放手"
            apply(null, "module_disabled", ctx)
        }
    }

    @Volatile private var desiredTag: String = ""
    @Volatile private var desiredCtx: Context? = null
    @Volatile private var yieldedNode: String? = null // 避让期间巡检的 kgsl 节点（原值记录已丢弃，单独记路径）
    @Volatile private var opp1PinnedMode: String? = null // 天玑老 gpufreq 通道钉档状态
    @Volatile private var opp1PinnedTarget: Long = 0
    private val patrolRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var patrolSuFails = 0
    @Volatile private var lastReapplyAt = 0L

    /** 手动重新识别 / GPU 开关重开时清避让并按当前期望档接回。 */
    fun clearYield(reason: String) {
        if (!yielded) return
        yielded = false
        yieldedNode = null
        externalStrikes = 0
        GpuYieldState.hint = null
        // 日志直写文件，不起 su（主线程调用不卡 UI）
        desiredCtx?.let { kgslLog(it, desiredTag.ifEmpty { "yield" }, "GPU 避让解除（$reason），接回") }
        val m = desiredMode
        if (m != null) apply(m, desiredTag, desiredCtx)
    }

    private fun enterYield(ctx: Context?, channel: String, ownValue: String, seenValue: String, nodeOverride: String? = null) {
        yielded = true
        yieldedAt = System.currentTimeMillis()
        externalStrikes = 0
        // 让开就不再写该节点：清钉档标记；kgsl 原值记录一并丢弃（外部值已是新基线，
        // 留着会在放手时写恢复去和外部打架），GED 原值同样不再回写。
        pinnedIdx = null
        gedSaved = null
        opp1PinnedMode = null; opp1PinnedTarget = 0
        yieldedNode = if (channel == "kgsl") (nodeOverride ?: kgslNode) else null
        kgslPinnedMode = null; kgslPinnedTarget = 0; kgslNode = null
        if (ctx != null) saveKgslState(ctx, null)
        setCurrent(null)
        GpuYieldState.hint = "GPU 已有其他调度接管，极调让开（手动重新识别或重开 GPU 开关可接回）"
        val what = "GPU 避让：$channel 节点被外部改动（极调写 $ownValue，巡检读到 $seenValue，连续两次），" +
            "判定其他调度在管 GPU，极调停止写该节点"
        if (ctx != null) {
            kgslLog(ctx, desiredTag, what)
            UperfGpu.noteDirectAction(ctx, "GPU 已有其他调度接管，极调让开")
        } else {
            RootShell.suOut(logCmd(desiredTag, what), tag = "写日志", droppable = true)
        }
    }

    /** 巡检线程：只在有期望 GPU 档（钉着或避让中）时跑，退出应用即停，不常驻。 */
    private fun startPatrol() {
        if (!patrolRunning.compareAndSet(false, true)) return
        Thread {
            try {
                var stableCount = 0
                var lastSeen: String? = null
                while (desiredMode != null) {
                    // v0.3.34 减负巡检：常态 20 秒一轮 root 读（原 5 秒，
                    // 12 次/分→3 次/分）；系统繁忙（su 慢）45 秒；避让中
                    // 60 秒；减负态暂停巡检读、只等退避期满。睡眠分片
                    // 2 秒醒一次只看内存标记（不起 su），减负一触发
                    // 能及时放手钉档，不等满一轮。
                    val busy = RootShell.suCoolingDown() || RootShell.suLastMs >= 1_000
                    var sleepMs = when {
                        RootShell.shedding() -> minOf(60_000L, RootShell.shedRemainSec() * 1000 + 1_000)
                        yielded -> 60_000L
                        busy -> 45_000L
                        else -> 20_000L
                    }
                    while (sleepMs > 0 && desiredMode != null) {
                        val chunk = minOf(sleepMs, 2_000L)
                        Thread.sleep(chunk)
                        sleepMs -= chunk
                        if (RootShell.shedding() &&
                            (kgslPinnedMode != null || pinnedIdx != null || opp1PinnedMode != null)
                        ) break
                    }
                    if (desiredMode == null) break
                    // 减负态：已钉放手一次（同一减负期只试一次），其余
                    // 巡检读全停；退避期满走下方热避让接回判定逐步接回
                    if (RootShell.shedding()) {
                        if ((kgslPinnedMode != null || pinnedIdx != null || opp1PinnedMode != null) &&
                            shedReleaseFor != RootShell.shedUntil
                        ) {
                            shedReleaseFor = RootShell.shedUntil
                            synchronized(lock) {
                                val c = desiredCtx
                                thermalBlocked = true
                                thermalCooldownUntil = maxOf(
                                    thermalCooldownUntil, RootShell.shedUntil
                                )
                                thermalReason = "减负态：${RootShell.shedReason}"
                                lastReleaseReason = "减负放手：${RootShell.shedReason}"
                                if (c != null) kgslLog(c, desiredTag,
                                    "减负态（${RootShell.shedReason}，退避剩${RootShell.shedRemainSec()}秒），放手钉档并暂停周期检测")
                                releaseLocked(desiredTag)
                                if (c != null) {
                                    releaseKgslLocked(c, desiredTag)
                                    releaseOpp1Locked(c, desiredTag)
                                }
                                setCurrent(null)
                            }
                        }
                        continue
                    }
                    if (System.currentTimeMillis() - lastOwnWriteAt < 6_000) continue
                    if (!RootShell.hasRoot()) continue
                    // su 熔断中还钉着：放手一次（同一熔断期只试一次，
                    // 不许巡检每轮都起 su 重试放手挤系统）
                    if (RootShell.suCoolingDown() && kgslPinnedMode != null &&
                        suReleaseForCooldown != RootShell.suCooldownUntil
                    ) {
                        suReleaseForCooldown = RootShell.suCooldownUntil
                        synchronized(lock) {
                            val c = desiredCtx
                            if (c != null && kgslPinnedMode != null) {
                                thermalBlocked = true
                                thermalCooldownUntil = maxOf(
                                    thermalCooldownUntil, RootShell.suCooldownUntil
                                )
                                lastReleaseReason =
                                    "su熔断放手：${RootShell.suCooldownReason}"
                                kgslLog(c, desiredTag,
                                    "su 熔断（${RootShell.suCooldownReason}，剩${RootShell.suCooldownRemainSec()}秒），放手避让等系统恢复")
                                releaseKgslLocked(c, desiredTag)
                                setCurrent(null)
                            }
                        }
                        continue
                    }
                    // 读当前节点值与自己写的值（哪条通道钉着读哪条）
                    val own: String?
                    val seen: String?
                    val channel: String
                    when {
                        pinnedIdx != null -> {
                            channel = "gpufreqv2"
                            own = pinnedIdx.toString()
                            seen = RootShell.suOut("cat $FIX")?.let { parseFix(it)?.toString() }
                        }
                        kgslPinnedMode != null && kgslNode != null -> {
                            channel = "kgsl"
                            own = "$kgslPinnedTarget/$kgslPinnedMax"
                            val minF = if (kgslNode!!.contains("devfreq")) "min_freq" else "min_pwrlevel"
                            val maxF = if (kgslNode!!.contains("devfreq")) "max_freq" else "max_pwrlevel"
                            val rb = RootShell.suOut(
                                "cat $kgslNode/$minF; echo ---; cat $kgslNode/$maxF; echo ---; " +
                                    "cat /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel 2>/dev/null; echo ---; " +
                                    "cat /sys/class/kgsl/kgsl-3d0/throttling 2>/dev/null; echo ---; " +
                                    "cat /sys/class/kgsl/kgsl-3d0/max_gpuclk 2>/dev/null"
                            )
                            if (rb == null) {
                                // su 无输出：单次超时（已熔断）立即放手；
                                // 普通无输出连续两次也放手。不许钉着地板
                                // 装没事（Issue #10）
                                if (++patrolSuFails >= 2 || RootShell.suCoolingDown()) {
                                    patrolSuFails = 0
                                    synchronized(lock) {
                                        val c = desiredCtx
                                        if (c != null && kgslPinnedMode != null) {
                                            thermalBlocked = true
                                            thermalCooldownUntil = maxOf(
                                                thermalCooldownUntil,
                                                System.currentTimeMillis() + 90_000
                                            )
                                            thermalReason = "巡检su无输出"
                                            lastReleaseReason = "巡检su无输出放手"
                                            kgslLog(c, desiredTag, "巡检 su 无输出（${RootShell.suCooldownReason.ifEmpty { "连续失败" }}），放手避让并冷却等系统恢复")
                                            releaseKgslLocked(c, desiredTag)
                                            setCurrent(null)
                                        }
                                    }
                                }
                                continue
                            }
                            patrolSuFails = 0
                            val a = rb?.split("---")?.getOrNull(0)?.trim()
                                ?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
                            val b = rb?.split("---")?.getOrNull(1)?.trim()
                                ?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
                            val therm = rb?.split("---")?.getOrNull(2)?.trim()
                                ?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
                            val thr = rb?.split("---")?.getOrNull(3)?.trim()
                                ?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
                            val capNow = rb.split("---").getOrNull(4)?.trim()
                                ?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
                            lastThermalState =
                                "thermal_pwrlevel=${therm ?: "?"} throttling=${thr ?: "?"} max_gpuclk=${capNow ?: "?"}"
                            // 地板高于当前上限、或上限已被压到钉档时上限之下
                            // （max_gpuclk 被压），都立即放手进冷却
                            val floorOverCap = capNow != null && capNow > 0 &&
                                kgslNode!!.contains("devfreq") && kgslPinnedTarget > capNow
                            val capPressed = capNow != null && capNow > 0 &&
                                kgslNode!!.contains("devfreq") &&
                                kgslPinnedMax > 0 && capNow < kgslPinnedMax
                            if ((therm ?: 0) > 0 || (thr ?: 0) != 0L || floorOverCap || capPressed) {
                                synchronized(lock) {
                                    val c = desiredCtx
                                    if (c != null && kgslPinnedMode != null) {
                                        // 热接管开：厂商改回就重顶（巡检一轮一次），
                                        // 温度红线才放手；关开关走原避让。
                                        if (!tryThermalOverride(c, desiredTag, therm)) {
                                            enterThermalBlock(c, desiredTag,
                                                "$lastThermalState 地板=$kgslPinnedTarget 钉档时上限=$kgslPinnedMax")
                                        }
                                    }
                                }
                                continue
                            }
                            // v0.3.32：devfreq 只比 min 地板（max 从没写过，
                            // thermal 改上限不算外部打架）；pwrlevel 成对
                            seen = if (kgslNode!!.contains("devfreq")) {
                                if (a == null) null else "$a/$kgslPinnedMax"
                            } else if (a == null || b == null) null else "$a/$b"
                        }
                        opp1PinnedMode != null -> {
                            channel = "gpufreq"
                            own = opp1PinnedTarget.toString()
                            val raw = RootShell.suOut("cat /proc/gpufreq/gpufreq_opp_freq")
                            val nums = raw?.let { Regex("\\d+").findAll(it).mapNotNull { m -> m.value.toLongOrNull() }.toList() }
                            seen = when {
                                nums.isNullOrEmpty() -> null
                                opp1PinnedTarget in nums -> own
                                else -> nums.first().toString()
                            }
                        }
                        yielded -> {
                            // 避让中：只看外部值是否长期稳定（停手 5 分钟接回）
                            val node = yieldedNode
                            seen = when {
                                node != null -> RootShell.suOut(
                                    "cat $node/" + if (node.contains("devfreq")) "min_freq" else "min_pwrlevel"
                                )?.trim()
                                    ?.lines()?.firstOrNull()?.trim()
                                else -> RootShell.suOut("cat $FIX")?.let { parseFix(it)?.toString() }
                            }
                            if (seen == null) continue // 无据不判定
                            if (seen == lastSeen) {
                                stableCount++
                                // 60 秒一轮×5≈外部停手 5 分钟（原 30 秒×10 同口径）
                                if (stableCount >= 5) {
                                    stableCount = 0; lastSeen = null
                                    clearYield("外部停手约5分钟")
                                }
                            } else {
                                lastSeen = seen; stableCount = 0
                            }
                            continue
                        }
                        else -> {
                            // 热避让接回三条件全满足才接：冷却期满＋su 不熔断
                            // ＋thermal/throttling 确认归零（读不到继续等，
                            // 且不许在冷却期内反复起 su 探热状态）
                            // H2：期望档在但没钉上（apply 被拒/过期丢弃）巡检补下令，30 秒节流
                            if (!thermalBlocked && desiredMode != null && !yielded &&
                                kgslPinnedMode == null && pinnedIdx == null && opp1PinnedMode == null &&
                                !RootShell.suCoolingDown() &&
                                System.currentTimeMillis() - lastReapplyAt > 30_000
                            ) {
                                lastReapplyAt = System.currentTimeMillis()
                                apply(desiredMode, desiredTag, desiredCtx)
                            }
                            if (thermalBlocked && desiredMode != null &&
                                !thermalCooling() && !RootShell.suCoolingDown()
                            ) {
                                val t = readQcThermal()
                                if (t != null) {
                                    lastThermalState =
                                        "thermal_pwrlevel=${t.first} throttling=${t.second} max_gpuclk=${t.third ?: "?"}"
                                }
                                // v0.3.34：接回还要上限完全恢复——thermal
                                // 归零但 max_gpuclk 还压着（608<840）时
                                // 钉回去必再触发热避让，白起一串 su
                                val capStillPressed = t?.third != null && t.third!! > 0 &&
                                    kgslPinnedMax > 0 && t.third!! < kgslPinnedMax
                                if (t != null && t.first <= 0L && t.second == 0L && !capStillPressed) {
                                    thermalBlocked = false
                                    thermalLogged = false
                                    desiredCtx?.let { c ->
                                        kgslLog(c, desiredTag, "高通热限频解除且冷却期满（$lastThermalState），按期望档接回直钉")
                                    }
                                    apply(desiredMode, desiredTag, desiredCtx)
                                } else if (t != null && (t.first > 0 || t.second != 0L || capStillPressed)) {
                                    // 冷却满了热还没退：再冷却一轮，不追打
                                    thermalCooldownUntil =
                                        System.currentTimeMillis() + 90_000
                                    thermalReason = "热限频未退 $lastThermalState"
                                }
                            }
                            continue
                        }
                    }
                    if (seen == null) continue // 读不到=无证据，绝不判定
                    if (seen == own) {
                        externalStrikes = 0
                    } else {
                        externalStrikes++
                        if (externalStrikes >= 2) {
                            synchronized(lock) {
                                // 锁内复核仍钉着同一值，防与切档写入竞态误判
                                val stillOwn = if (channel == "kgsl") {
                                    if (kgslPinnedMode != null) "$kgslPinnedTarget/$kgslPinnedMax" else null
                                } else pinnedIdx?.toString()
                                if (stillOwn == own && desiredMode != null) {
                                    enterYield(desiredCtx, channel, own!!, seen)
                                } else {
                                    externalStrikes = 0
                                }
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) {
            } finally {
                patrolRunning.set(false)
                if (desiredMode != null) startPatrol()
            }
        }.apply { isDaemon = true; start() }
    }

    /** 现行 GPU 档（Q 版联动三处的唯一来源）；null=不管/放手，显示睡姿。 */
    @Volatile var currentMode: String? = null
        private set

    private fun setCurrent(m: String?) {
        if (currentMode == m) return
        currentMode = m
        GpuChibi.mode = m
        // 切档当场刷新通知大图形象（与主题色联动并行）
        SchedService.refreshNote()
    }

    /** 覆盖安装/进程重启后恢复显示档：内核钉档还在，currentMode 却归零，
     *  通知会误显睡姿。仅同一次开机内恢复（调用方核 BOOT_COUNT），不触发钉档动作。 */
    fun restoreMode(m: String?) {
        currentMode = m
        GpuChibi.mode = m
    }


    // ---------- GPU 占用率自动控制器（v0.3.35 解绑 CPU 档） ----------
    // 前台应用默认走这里（v0.3.39 不等配规则）：3 秒直读占用率节点（不起 su），
    // 手动 GPU 规则不走这里（覆盖）。热限频/减负/熔断沿用 applyLocked
    // 保守门，控制器在减负期只采样不下令。
    //
    // v0.3.50 四档升档（用户+妹妹定版）：归一化占用（绝对负载）判档——
    //   绝对负载 = 占用% × 当前频率 / 顶频
    // 占用是相对当前频率的：保底抬高后同负载占用立刻变低，拿原始占用
    // 判档会自己跟自己打架（抬→占用掉→降→占用冲→抬）。归一化后抬档
    // 不改变绝对负载，振荡根源没了，迟滞只作保险。频率比读不到时退回
    // 原始占用判档（无据不编造，诊断行标明）。
    //   升线：绝对负载 ≥30/50/70/85 → 保底 40/60/75/90%（a40/a60/a75/a90）
    //   降线低一截：a90<75、a75<60、a60<40、a40<20 才往下掉（迟滞）
    //   升快降慢：升连续 2 次确认+驻留 6 秒，降连续 4 次+驻留 20 秒
    //   游戏最低保底 40%：配过规则的应用（游戏待遇）占用再低也不放手，
    //   买帧内突发余量；没配规则的普通应用低负载放手给系统。
    //   热分级压上限（不做二值开关）：≥82℃ 保底上限 75%，≥87℃ 上限
    //   60%，红线（GPU≥90/任一温区≥95，同 readMaxTempC 口径）全放手；
    //   降温 2℃ 才解除对应一级，防边界抖。热降档不走慢降确认，立刻下。
    @Volatile private var autoPkg: String? = null
    @Volatile private var autoCtx: Context? = null
    @Volatile private var autoTier: String? = null
    @Volatile private var autoBusyEma: Double = -1.0 // 归一化绝对负载 EMA
    @Volatile private var autoBusyRaw: Int = -1
    @Volatile private var autoAbsRaw: Double = -1.0
    @Volatile private var autoFreqRatio: Double = -1.0 // 当前频/顶频，-1=读不到
    @Volatile private var autoGame: Boolean = false
    @Volatile private var autoHeatCap: String = "-" // 热分级上限档，-=不限
    @Volatile private var autoSource: String = "-"
    @Volatile private var autoNoSourceLogged: Boolean = false
    private val autoRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var autoGen: Int = 0

    fun startAuto(pkg: String, ctx: Context, game: Boolean = false) {
        if (autoPkg == pkg && autoRunning.get()) {
            autoCtx = ctx.applicationContext; autoGame = game; return
        }
        autoPkg = pkg
        autoCtx = ctx.applicationContext
        autoGame = game
        autoTier = null
        autoBusyEma = -1.0
        autoBusyRaw = -1
        autoAbsRaw = -1.0
        autoFreqRatio = -1.0
        autoHeatCap = "-"
        autoGen++
        if (!autoRunning.compareAndSet(false, true)) return
        val gen = autoGen
        Thread {
            var upStreak = 0
            var downStreak = 0
            var lastChangeAt = 0L
            var appliedTier: String? = "__init__" // 哨兵：首轮必下令，旧钉档先放手
            var firstDecision = true
            var samples = 0
            var cfgCheckAt = 0L
            var heatCapState = 4 // 热分级上限 rank：4不限/3=a75/2=a60/0红线放手
            try {
                while (autoPkg != null && gen == autoGen) {
                    // 每 30 秒复核配置：规则删了/改手动覆盖就停自动
                    if (System.currentTimeMillis() - cfgCheckAt > 30_000) {
                        cfgCheckAt = System.currentTimeMillis()
                        val c = autoCtx; val p = autoPkg
                        if (c != null && p != null) {
                            val cfg = SchedStore.load(c)
                            autoGame = cfg.rules.containsKey(p)
                            // v0.3.39：默认接管不要求配规则；只在关开关/
                            // 手动覆盖/显式不管时停自动
                            if (!cfg.enabled || !cfg.gpuEnabled ||
                                cfg.gpuRules.containsKey(p)
                            ) {
                                stopAuto("config_changed")
                                // v0.3.36 冲突审查：GPU 关时绝不反手钉手动档
                                if (!cfg.enabled || !cfg.gpuEnabled) apply(null, "gpu_off", c)
                                else apply(SchedStore.effectiveGpuMode(cfg, p), p, c)
                                break
                            }
                        }
                    }
                    val busy = readGpuBusy()
                    if (busy == null) {
                        if (!autoNoSourceLogged) {
                            autoNoSourceLogged = true
                            autoCtx?.let {
                                kgslLog(it, autoPkg ?: "auto",
                                    "GPU 占用率节点读不到，自动模式不接管（手动 GPU 规则仍可用）")
                            }
                        }
                        Thread.sleep(2_000)
                        continue
                    }
                    samples++
                    if (samples > 2) firstDecision = false
                    autoBusyRaw = busy
                    // v0.3.50 归一化：绝对负载=占用×当前频/顶频。频率比
                    // 读不到退回原始占用（旧口径），诊断行标来源。
                    val ratio = readGpuFreqRatio()
                    autoFreqRatio = ratio ?: -1.0
                    val abs = if (ratio != null) busy * ratio else busy.toDouble()
                    autoAbsRaw = abs
                    autoBusyEma = if (autoBusyEma < 0) abs
                        else autoBusyEma * 0.5 + abs * 0.5
                    val ema = autoBusyEma
                    // 热分级上限（带 2℃ 解除迟滞）：红线全放手。
                    // readMaxTempC 编码：GPU≥90/任一≥95 返回≥90，
                    // CPU 90–94 返回 89 不误杀；lastTempC 是真实最高温。
                    val tempEnc = readMaxTempC()
                    val temp = lastTempC
                    val heatCapRank = when {
                        tempEnc == null -> heatCapState // 温度无据：维持上一级，不冒充凉快
                        tempEnc >= 90f -> 0 // 红线放手
                        heatCapState == 2 && temp >= 85f -> 2
                        temp >= 87f -> 2 // 上限 a60
                        heatCapState >= 3 && temp >= 80f -> 3
                        temp >= 82f -> 3 // 上限 a75
                        else -> 4
                    }
                    // 红线态降到 87 以下才解除，防红线边界反复钉放
                    heatCapState = if (heatCapState == 0 && temp >= 87f &&
                        !(tempEnc != null && tempEnc >= 90f)
                    ) 2 else heatCapRank
                    autoHeatCap = when (heatCapState) {
                        0 -> "红线放手"; 2 -> "a60"; 3 -> "a75"; else -> "-"
                    }
                    // 目标档：升线 30/50/70/85，降线低一截（迟滞）
                    val cur = autoTier
                    var target: String? = when {
                        ema >= 85 -> "a90"
                        ema >= 70 -> if (cur == "a90" && ema >= 75) "a90" else "a75"
                        ema >= 50 -> if (cur == "a75" && ema >= 60) "a75" else "a60"
                        ema >= 30 -> if (cur == "a60" && ema >= 40) "a60" else "a40"
                        ema >= 20 -> if (cur != null) "a40" else null
                        else -> null
                    }
                    // 游戏最低保底 40%：占用再低也不放手（突发余量）
                    if (autoGame && target == null) target = "a40"
                    val rank = mapOf<String?, Int>(
                        null to 0, "a40" to 1, "a60" to 2, "a75" to 3, "a90" to 4)
                    // 热分级压上限：超上限直接压到上限档（红线=放手）
                    var heatForced = false
                    if ((rank[target] ?: 0) > heatCapState) {
                        target = rank.entries.firstOrNull { it.value == heatCapState }?.key
                        heatForced = (rank[target] ?: 0) < (rank[cur] ?: 0)
                    }
                    if (target == cur) {
                        upStreak = 0; downStreak = 0
                    } else if ((rank[target] ?: 0) > (rank[cur] ?: 0)) {
                        upStreak++; downStreak = 0
                    } else {
                        downStreak++; upStreak = 0
                    }
                    val now = System.currentTimeMillis()
                    val goingUp = (rank[target] ?: 0) > (rank[cur] ?: 0)
                    // 升快降慢：升 2 次确认/驻留 6 秒，降 4 次/驻留 20 秒；
                    // 热压档与首轮判定不等（热了立刻降，省电不差几秒但保命差）
                    val streakOk = firstDecision || heatForced ||
                        (target != cur && (goingUp && upStreak >= 2 ||
                            !goingUp && downStreak >= 4))
                    val dwellOk = heatForced || firstDecision ||
                        now - lastChangeAt >= if (goingUp) 6_000 else 20_000
                    if (target != cur && streakOk && dwellOk) {
                        autoTier = target
                        upStreak = 0; downStreak = 0
                        lastChangeAt = now
                        firstDecision = false
                    }
                    // 下令：档位变了才 apply；减负/熔断期只记不下令，
                    // 恢复后下一轮自动补上。期望档被外部清掉（热避让
                    // 放手）时不立刻重钉，等巡检接回判定。
                    if (autoTier != appliedTier && !RootShell.shedding() &&
                        !RootShell.suCoolingDown() && !moduleDisabledBlock && !yielded
                    ) {
                        val c = autoCtx
                        val p = autoPkg
                        // v0.3.36：下令前最后一刻复查代次，stopAuto 后在飞下令作废
                        if (c != null && p != null && gen == autoGen && autoPkg == p) {
                            appliedTier = autoTier
                            kgslLog(c, p, "GPU 自动：占用${autoBusyRaw}% 归一化${autoAbsRaw.toInt()}%" +
                                "（平滑${ema.toInt()}%${if (autoGame) " 游戏" else ""}" +
                                "${if (autoHeatCap != "-") " 热上限$autoHeatCap" else ""}）→ " +
                                (autoTier?.let { SchedStore.GPU_LABELS[it] ?: it } ?: "不钉"))
                            apply(autoTier, p, c)
                        }
                    }
                    var rest = if (RootShell.shedding()) 6_000L else 3_000L
                    while (rest > 0 && autoPkg != null && gen == autoGen) {
                        Thread.sleep(minOf(rest, 500L)); rest -= 500L
                    }
                }
            } catch (_: InterruptedException) {
            } finally {
                autoRunning.set(false)
                // 代次已换（切了应用）且还有新目标：补起一轮（捕获快照防 stop 竞态）
                val p = autoPkg; val c = autoCtx
                if (p != null && c != null && gen != autoGen) startAuto(p, c, autoGame)
            }
        }.apply { isDaemon = true; name = "jitiao-gpu-auto"; start() }
    }

    fun stopAuto(reason: String) {
        if (autoPkg == null) return
        autoPkg = null
        autoTier = null
        autoBusyEma = -1.0
        autoBusyRaw = -1
        autoAbsRaw = -1.0
        autoFreqRatio = -1.0
        autoHeatCap = "-"
        autoGen++
    }

    /** 监测窗状态行：自动模式显示占用与当前档。 */
    fun autoLine(): String {
        val tier = autoTier?.let { SchedStore.GPU_LABELS[it] ?: it } ?: "不钉"
        return if (autoBusyRaw >= 0) "自动${autoBusyRaw}%·$tier" else "自动"
    }

    private fun autoDiag(): String =
        "GPU自动：应用=${autoPkg ?: "-"} 占用=${if (autoBusyRaw < 0) "-" else autoBusyRaw.toString() + "%"}" +
            " 归一化=${if (autoAbsRaw < 0) "-" else autoAbsRaw.toInt().toString() + "%"}" +
            " 平滑=${if (autoBusyEma < 0) "-" else autoBusyEma.toInt().toString() + "%"}" +
            " 频率比=${if (autoFreqRatio < 0) "读不到(退回原始占用)" else (autoFreqRatio * 100).toInt().toString() + "%"}" +
            " 游戏=${if (autoGame) "是(最低保底40%)" else "否"} 热上限=$autoHeatCap 温度=${if (lastTempC < 0) "-" else lastTempC.toString() + "℃"}" +
            " 档=${autoTier ?: "不钉"} 来源=$autoSource"

    /** 直读占用率（0–100），不起 su：高通 kgsl、Mali devfreq load、
     *  天玑 gpufreq 状态文本里的 loading。读不到=null（无据不接管）。 */
    private fun readGpuBusy(): Int? {
        PerfPort.readText("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage")?.let { raw ->
            Regex("\\d+").find(raw)?.value?.toIntOrNull()?.let {
                autoSource = "kgsl gpu_busy_percentage"
                return it.coerceIn(0, 100)
            }
        }
        runCatching {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                if (dir.name.contains("mali", ignoreCase = true)) {
                    PerfPort.readText("${dir.absolutePath}/load")?.let { raw ->
                        Regex("^\\s*(\\d+)").find(raw)?.groupValues?.get(1)
                            ?.toIntOrNull()?.let {
                                autoSource = "mali devfreq load"
                                return it.coerceIn(0, 100)
                            }
                    }
                }
            }
        }
        for (path in listOf("/proc/gpufreqv2/gpufreq_status", "/proc/gpufreq/gpufreq_var_dump")) {
            PerfPort.readText(path)?.let { raw ->
                Regex("(?i)(?:loading|utili[sz]ation|busy)[^0-9]{0,16}(\\d{1,3})")
                    .find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let {
                        autoSource = path
                        return it.coerceIn(0, 100)
                    }
            }
        }
        return null
    }

    // v0.3.50 归一化频率比的顶频缓存（同单位比值，单位本身不重要）
    private val autoTopFreqCache = mutableMapOf<String, Long>()

    private fun topFreqOf(tablePath: String): Long? {
        synchronized(autoTopFreqCache) { autoTopFreqCache[tablePath]?.let { return it } }
        val top = PerfPort.readText(tablePath)?.let { raw ->
            Regex("\\d+").findAll(raw).mapNotNull { it.value.toLongOrNull() }
                .filter { it > 0 }.maxOrNull()
        } ?: return null
        synchronized(autoTopFreqCache) { autoTopFreqCache[tablePath] = top }
        return top
    }

    /**
     * 当前频率/顶频（0–1），直读不起 su，与 readGpuBusy 同平台序：
     * 高通 gpuclk÷频率表顶（表读不到退 max_gpuclk）、Mali devfreq
     * cur÷表顶、天玑 v2 FmeterFreq÷阶梯顶（阶梯未加载不为它起 su，
     * 先退回原始占用、钉档加载后自然归一化）、天玑 v1 var_dump
     * 真频÷opp 表顶。读不到=null，调用方退回原始占用判档。
     */
    private fun readGpuFreqRatio(): Double? {
        fun ratio(cur: Long?, top: Long?): Double? {
            if (cur == null || top == null || cur <= 0 || top <= 0) return null
            return (cur.toDouble() / top).coerceIn(0.05, 1.0)
        }
        PerfPort.readText("/sys/class/kgsl/kgsl-3d0/gpuclk")?.let { raw ->
            val cur = Regex("\\d+").find(raw)?.value?.toLongOrNull()
            val top = topFreqOf("/sys/class/kgsl/kgsl-3d0/devfreq/available_frequencies")
                ?: PerfPort.readText("/sys/class/kgsl/kgsl-3d0/max_gpuclk")
                    ?.let { Regex("\\d+").find(it)?.value?.toLongOrNull() }
            ratio(cur, top)?.let { return it }
        }
        runCatching {
            File("/sys/class/devfreq").listFiles()?.forEach { dir ->
                if (dir.name.contains("mali", ignoreCase = true)) {
                    val cur = PerfPort.readText("${dir.absolutePath}/cur_freq")
                        ?.let { Regex("\\d+").find(it)?.value?.toLongOrNull() }
                    ratio(cur, topFreqOf("${dir.absolutePath}/available_frequencies"))
                        ?.let { return it }
                }
            }
        }
        PerfPort.readText("/proc/gpufreqv2/gpufreq_status")?.let { raw ->
            val curKhz = Regex("FmeterFreq:\\s*(\\d+)").find(raw)
                ?.groupValues?.get(1)?.toLongOrNull()
            val topKhz = ladder?.values?.maxOrNull()
            ratio(curKhz, topKhz)?.let { return it }
            return null // v2 平台只认 Fmeter，不落到 v1/devfreq 假数
        }
        PerfPort.readText("/proc/gpufreq/gpufreq_var_dump")?.let { raw ->
            val curMhz = PerfPort.parseV1RealFreqMhz(raw)?.toLong()
            val topKhz = topFreqOf("/proc/gpufreq/gpufreq_opp_table")
            val topMhz = topKhz?.let { if (it >= 100_000) it / 1000 else it }
            ratio(curMhz, topMhz)?.let { return it }
        }
        return null
    }

    /** v0.3.30 诊断段：内部钉档/避让/队列状态＋外部改动判定（只读）。 */
    fun diagLines(ctx: Context): List<String> {
        val out = mutableListOf<String>()
        out += "期望GPU档=${desiredMode ?: "-"} 来源=${desiredTag.ifEmpty { "-" }} 当前显示档=${currentMode ?: "-"}"
        out += autoDiag()
        out += "kgsl钉档=${kgslPinnedMode ?: "未钉"} 目标min=${kgslPinnedTarget} 目标max=${kgslPinnedMax} 节点=${kgslNode ?: "-"}"
        out += "天玑钉档 idx=${pinnedIdx ?: "-"} 老gpufreq=${opp1PinnedMode ?: "-"}@${opp1PinnedTarget}"
        out += "避让中=$yielded 外部改动strike=$externalStrikes 热限频避让=$thermalBlocked 钉档失败连击=$pinFailStreak 模块禁用阻断=$moduleDisabledBlock"
        out += "su熔断剩余=${RootShell.suCooldownRemainSec()}秒 原因=${RootShell.suCooldownReason.ifEmpty { "-" }} 累计熔断=${RootShell.suCooldownCount}次 su慢失败连击=${RootShell.suFailStreak} su过慢=${RootShell.suSlowCount}次"
        out += RootShell.shedDiag() + " su排队最久=${RootShell.suQueueMaxMs}ms 热避让连击=$thermalStreak"
        out += "热冷却剩余=${thermalRemainSec()}秒 热避让原因=${thermalReason.ifEmpty { "-" }} 最近热状态=$lastThermalState"
        out += "热限频接管=${if (thermalOverrideOn) "开" else "关"} 已顶=$thermalWritten 温度=${if (lastTempC < 0) "-" else lastTempC.toString() + "℃"} 红线冷却剩余=${maxOf(0L, redlineUntil - System.currentTimeMillis()) / 1000}秒 打架次数=$thermalFightCount"
        out += "最近放手原因=${lastReleaseReason.ifEmpty { "-" }}"
        out += "切档队列：待办=${if (pendingApply.get() != null) 1 else 0} 工作线程=${applyWorkerRunning.get()} 巡检线程=${patrolRunning.get()}"
        out += "距上次自己写节点=${if (lastOwnWriteAt == 0L) "-" else ((System.currentTimeMillis() - lastOwnWriteAt) / 1000).toString() + "秒"}"
        val st = loadKgslState(ctx)
        out += "kgsl原值记录=" + if (st == null) "无" else
            "节点=${st.node} origMin=${st.origMin} origMax=${st.origMax} 附属已捕获=${st.extrasCaptured} 附属已退役=${st.extrasRetired}" +
            " origPwr(min/max/default/nap)=${st.origMinPwr}/${st.origMaxPwr}/${st.origDefaultPwr}/${st.origForceNoNap}"
        // 外部改动判定：钉着时实读 min/max 与自己写的值对不对得上
        val node = kgslNode
        if (kgslPinnedMode != null && node != null && RootShell.hasRoot()) {
            val (a, b) = readKgslPair(node)
            val av = a?.trim()?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
            val bv = b?.trim()?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
            // devfreq 只写过 min 地板，外部改动只看 min；max 是系统/thermal 的
            val devfreq = node.contains("devfreq")
            out += when {
                av == null || (!devfreq && bv == null) -> "外部改动检测：实读无据（min=$a max=$b）"
                av == kgslPinnedTarget && (devfreq || bv == kgslPinnedMax) ->
                    "外部改动检测：无，地板=极调写入值（实读 min/max=$av/$bv）"
                else -> "外部改动检测：有！极调写地板 $kgslPinnedTarget，实读 $av/$bv——别人在改这个节点"
            }
        }
        return out
    }
    @Volatile private var gedSaved: Triple<Int, Int, Int>? = null // upbound原值, boost原值, topLevel

    private fun parseOppTable(table: String): Map<Int, Long> {
        val numRe = Regex("\\d+")
        val byIdx = sortedMapOf<Int, Long>()
        for (line in table.lines()) {
            if (!line.trimStart().startsWith("[")) continue
            val nums = numRe.findAll(line).mapNotNull { it.value.toLongOrNull() }.toList()
            if (nums.size < 2) continue
            val idx = nums.first().takeIf { it in 0L..64L }?.toInt() ?: continue
            val khz = nums.firstOrNull { it in 100_000L..2_500_000L } ?: continue
            if (!byIdx.containsKey(idx)) byIdx[idx] = khz
        }
        return byIdx
    }

    private fun parseFix(text: String): Int? {
        if (text.contains("index is disabled")) return -1
        Regex("""OPP index:\s*(-?\d+)""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return text.trim().lines().firstOrNull()?.trim()?.toIntOrNull()
    }

    private fun loadLadder(): Map<Int, Long>? {
        ladder?.let { return it }
        if (ladderAbsent) return null // 负缓存：高通机每次 apply 白起一条 su
        if (!File(TABLE).exists()) { ladderAbsent = true; return null }
        val out = RootShell.suOut("cat $TABLE") ?: return null
        val m = parseOppTable(out)
        if (m.size < 4) { ladderAbsent = true; return null }
        ladder = m
        return m
    }

    @Volatile private var socModelCache: String? = null
    @Volatile private var socProbed: Boolean = false
    @Volatile private var loggedChipParams: Boolean = false

    /** 芯片型号（分档参数表用）：getprop 三个来源任一命中，只探一次。 */
    private fun socModel(): String? {
        if (socProbed) return socModelCache
        socProbed = true
        socModelCache = RootShell.suOut(
            "getprop ro.soc.model; getprop ro.board.platform; getprop ro.mediatek.platform"
        )?.lines()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
        return socModelCache
    }

    private fun logChipParamsOnce(tag: String) {
        if (loggedChipParams) return
        loggedChipParams = true
        val soc = socModel() ?: "未知"
        val table = if (UperfGpuCore.isDimensity9400(soc)) {
            "天玑9400 参数表（对标 Zaka：保底80%/降档65%/限频60%）"
        } else {
            "通用参数表（9300+ 真机验过：高75%/中50%/低30%）"
        }
        RootShell.suOut(logCmd(tag, "芯片 $soc，GPU $table"), tag = "写日志", droppable = true)
    }

    private fun idxFor(mode: String): Int? {
        val m = loadLadder() ?: return null
        val topKhz = m.values.maxOrNull() ?: return null
        val frac = UperfGpuCore.gpuFrac(mode, socModel()) ?: return null
        if (frac <= 0.0) return m.entries.minByOrNull { it.value }?.key
        if (frac >= 1.0) return m.entries.firstOrNull { it.value == topKhz }?.key
        val target = (topKhz * frac).toLong()
        return if (UperfGpuCore.isDimensity9400(socModel())) {
            // 9400 保底语义向上覆盖：不低于目标比例的最小真实档（Zaka gpu_pick_index 同口径）
            val cand = m.entries.filter { it.value >= target }.minByOrNull { it.value }
            cand?.key ?: m.entries.firstOrNull { it.value == topKhz }?.key
        } else {
            // 9300+ 真机验过的取法：不超过目标的最大真实档，不动
            val cand = m.entries.filter { it.value <= target }.maxByOrNull { it.value }
            cand?.key ?: m.entries.minByOrNull { it.value }?.key
        }
    }

    private fun logCmd(tag: String, what: String): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        // 不 mkdir：极调自己建出 CTS 目录会让识别误报「CTS 已找到」（用户 870 实证残留误报）
        return "printf '%s\\n' '[$ts] JITIAO: $tag GPU -> $what' >> $LOG"
    }

    /**
     * mode=null 放手让路；tag 是包名或 screen_off/off 等来源标记。
     * 平台分发：天玑 gpufreqv2 阶梯在就走 MTK 钉档；没有阶梯且 uperf 配置没带
     * GPU 调度（UperfGpu.directPinActive）就走 kgsl 直钉；两条都不沾（高通配置
     * 旋钮路线，GPU 边界由 uperf 按 CPU 档管）则不直钉、Q 版睡姿，日志记一次路线。
     */
    // v0.3.29（888 机卡死主修）：切档单工作线程＋最新优先合并。
    // 此前每次切应用都起一个线程排队等锁，过期请求挨个完整执行
    // （一次钉/放十几条 su，su 慢时积压几分钟、节点来回翻、发热限频）。
    // 现在只留最新一个待办，中间请求直接丢弃——档位只认最后一次。
    private data class ApplyReq(
        val mode: String?, val tag: String, val ctx: Context?,
        val enqueuedAt: Long = System.currentTimeMillis()
    )
    private val pendingApply = java.util.concurrent.atomic.AtomicReference<ApplyReq?>(null)
    private val applyWorkerRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile private var lastApplyExecAt = 0L
    @Volatile private var lastApplyExecMode: String? = null
    @Volatile private var lastApplyExecDone = false

    private fun queueApply(req: ApplyReq) {
        pendingApply.set(req)
        if (!applyWorkerRunning.compareAndSet(false, true)) return
        Thread {
            try {
                while (true) {
                    var r = pendingApply.getAndSet(null) ?: break
                    // v0.3.32 防抖驻留：钉/放翻档间隔不足先等一等，
                    // 期间来的更新请求直接替换（只认最新）——Issue #10
                    // 日志 20:46:19 钉→20 放→23 钉、20:50:53 钉→54 放，
                    // 每次翻档都是一串 su 写节点。关屏/关开关的放手不驻留。
                    // v0.3.41 驻留 3 秒→10 秒（Issue #19 前台跳变钉高
                    // 5 秒放手、再钉再放，一分钟三轮）：跳回去的请求
                    // 在驻留期内合并掉，根本不执行；真离开游戏放手
                    // 最多晚 10 秒，关屏/关开关仍立刻。
                    val urgent = r.mode == null &&
                        r.tag in setOf("screen_off", "off", "gpu_off", "module_disabled")
                    if (!urgent && lastApplyExecDone && r.mode != lastApplyExecMode) {
                        while (true) {
                            val wait = 10_000 - (System.currentTimeMillis() - lastApplyExecAt)
                            if (wait <= 0) break
                            Thread.sleep(minOf(wait, 200L))
                            pendingApply.getAndSet(null)?.let { r = it }
                            if (r.mode == lastApplyExecMode) break
                        }
                    }
                    // 跳变合并后与上次执行同档且实物钉着/已放手：整轮
                    // 跳过，连 readKgsl 的 su 都不起（巡检照常守）
                    if (lastApplyExecDone && r.mode == lastApplyExecMode &&
                        ((r.mode != null &&
                            (kgslPinnedMode == r.mode || pinnedIdx != null ||
                                opp1PinnedMode == r.mode)) ||
                            (r.mode == null && kgslPinnedMode == null &&
                                pinnedIdx == null && opp1PinnedMode == null))
                    ) continue
                    // 过期请求丢弃：排队超过 15 秒的钉档请求已是旧闻
                    // （系统正忙才排这么久），执行它只会再压一串 su；
                    // 放手请求永不过期。丢弃后巡检/下次切应用会按
                    // 期望档重新判。
                    if (r.mode != null &&
                        System.currentTimeMillis() - r.enqueuedAt > 15_000
                    ) {
                        r.ctx?.let {
                            kgslLog(it, r.tag, "切档请求排队过期丢弃（${(System.currentTimeMillis() - r.enqueuedAt) / 1000}秒），不钉档")
                        }
                        setCurrent(null)
                        continue
                    }
                    synchronized(lock) { applyLocked(r.mode, r.tag, r.ctx) }
                    lastApplyExecAt = System.currentTimeMillis()
                    lastApplyExecMode = r.mode
                    lastApplyExecDone = true
                }
            } finally {
                applyWorkerRunning.set(false)
                // 收尾竞态：刚放下运行标记又有新请求进来，补起一轮
                pendingApply.get()?.let { queueApply(it) }
            }
        }.start()
    }

    fun apply(mode: String?, tag: String, ctx: Context? = null) {
        // v0.3.36 冲突审查：期望档复活总闸——GPU/总开关关时任何
        // 调用方（巡检补令/热接回/auto 竞态）都不许把期望档写回非空
        if (mode != null) {
            val c = ctx ?: desiredCtx
            if (c != null) {
                val cfg = SchedStore.load(c)
                if (!cfg.enabled || !cfg.gpuEnabled) {
                    desiredMode = null
                    setCurrent(null)
                    return
                }
            }
        }
        // 关开关/关屏/退出/模块禁用：自动控制器一并停，不许它再下令
        if (mode == null && tag in setOf("off", "gpu_off", "screen_off", "exit", "module_disabled")) {
            stopAuto(tag)
        }
        desiredMode = mode
        desiredTag = tag
        if (ctx != null) desiredCtx = ctx.applicationContext
        if (mode != null && moduleDisabledBlock) {
            // 模块被禁用期间不钉新档（期望档记下，模块恢复后看门狗接回）
            setCurrent(null)
            return
        }
        if (mode != null && yielded) {
            // 避让中不写节点；避让满 5 分钟自动接回试一次
            if (System.currentTimeMillis() - yieldedAt > 300_000) {
                yielded = false
                yieldedNode = null
                externalStrikes = 0
                GpuYieldState.hint = null
            } else {
                setCurrent(null)
                startPatrol()
                return
            }
        }
        // 形象先行：切档当场换 Q 版，不等 su 钉档回来；钉档真失败再回睡姿
        setCurrent(mode)
        if (mode != null) startPatrol()
        // 判空前移：没钉档、没存 GED 原值、kgsl 也没钉没存原值、且没有
        // 待办请求时放手是空操作，不起线程（有待办必须覆盖掉它）
        if (mode == null && pendingApply.get() == null && !applyWorkerRunning.get() &&
            pinnedIdx == null && gedSaved == null && opp1PinnedMode == null &&
            kgslPinnedMode == null && (ctx == null || loadKgslState(ctx) == null)
        ) return
        queueApply(ApplyReq(mode, tag, ctx?.applicationContext))
    }

    /** 切档执行体（只在单工作线程、持 lock 时跑）。 */
    private fun applyLocked(mode: String?, tag: String, ctx: Context?) {
        if (!RootShell.hasRoot()) { setCurrent(null); return }
        // v0.3.32：su 熔断中不钉新档；已钉的放手一次（同一熔断期
        // 只试一次），系统恢复后巡检/下一次切应用接回
        if (mode != null && RootShell.suCoolingDown()) {
            if (ctx != null) kgslLog(ctx, tag,
                "su 熔断中（${RootShell.suCooldownReason}，剩${RootShell.suCooldownRemainSec()}秒），不钉 GPU 档")
            if (suReleaseForCooldown != RootShell.suCooldownUntil &&
                (kgslPinnedMode != null || pinnedIdx != null || opp1PinnedMode != null)
            ) {
                suReleaseForCooldown = RootShell.suCooldownUntil
                lastReleaseReason = "su熔断放手：${RootShell.suCooldownReason}"
                releaseLocked(tag)
                if (ctx != null) {
                    releaseKgslLocked(ctx, tag)
                    releaseOpp1Locked(ctx, tag)
                }
            }
            setCurrent(null)
            return
        }
        if (mode == null) {
            releaseLocked(tag)
            if (ctx != null) {
                releaseKgslLocked(ctx, tag)
                releaseOpp1Locked(ctx, tag)
            }
            return
        }
        // v0.3.34 减负态不钉新档（切应用事件也不例外）：期望档已记下，
        // 巡检在退避期满+热状态确认后接回。已钉的由巡检放手一次。
        // 日志同一减负期只记一次，不刷屏。
        if (RootShell.shedding()) {
            if (shedLogFor != RootShell.shedUntil) {
                shedLogFor = RootShell.shedUntil
                if (ctx != null) kgslLog(ctx, tag,
                    "减负态中（${RootShell.shedReason}，退避剩${RootShell.shedRemainSec()}秒），不钉 GPU 档，冷却后巡检接回")
            }
            // 让巡检的热避让接回判定接管恢复（冷却=减负退避）
            thermalBlocked = true
            thermalCooldownUntil = maxOf(thermalCooldownUntil, RootShell.shedUntil)
            thermalReason = "减负态：${RootShell.shedReason}"
            setCurrent(null)
            startPatrol()
            return
        }
        val idx = idxFor(mode)
        if (idx != null) {
            if (idx == pinnedIdx) return
            pinLocked(idx, mode, tag)
            return
        }
        if (ctx != null) {
            // 天玑通道优先级 gpufreqv2（上面）→老 gpufreq→devfreq 兜底；
            // 高通 kgsl 只在配置没带 GPU（directPinActive）时接管，CTS 高通侧避让。
            val cts = Recognition.current?.activeKind() == Backends.Kind.CTS
            // CS 静态判定（v0.3.25）：配置带 GPU（CTS5 高通 DisableQcomGpu=false）
            // →避让不直钉；没带（LittleYouran 只有 DisableGpuBoost、天玑侧、
            // DisableQcomGpu=true）→极调接管，kgsl 也钉。
            val ctsYield = cts && Recognition.current?.csGpuEvidence != null
            val ctsTakeover = cts && !ctsYield
            if (ctsYield && kgslPinnedMode != null) {
                releaseKgslLocked(ctx, "cs_config_gpu_yield")
            }
            if (UperfGpu.directPinActive || cts || kgslPinnedMode != null || opp1PinnedMode != null) {
                if (ctsYield) {
                    // CS 配置带 GPU：硬性不钉任何通道（directPinActive 陈旧也不许绕过）
                    setCurrent(null)
                    return
                }
                if (pinOpp1IfPresent(ctx, mode, tag)) return
                val node = when {
                    UperfGpu.directPinActive || ctsTakeover || kgslPinnedMode != null ->
                        discoverKgslNode() ?: discoverMaliNode()
                    else -> discoverMaliNode()
                }
                if (node != null) {
                    pinKgslLocked(ctx, mode, tag, node)
                    return
                }
            }
        }
        setCurrent(null)
        if (!loggedNoRoute) {
            loggedNoRoute = true
            if (ctx != null) kgslLog(ctx, tag, "配置带 GPU 调度或未识别，极调避让不直钉 GPU")
        }
    }

    // ---------- kgsl 直钉（高通，uperf 配置没带 GPU 调度时极调接管） ----------
    // 机制照极播 kgsl 执行器与《极调高通GPU离线测试报告》：su 普查 devfreq 节点、
    // available_frequencies 建阶梯、写 min_freq 地板（拉满 min=max=顶）、原值先存
    // 后写（持久化 first-write-wins）、回读三态、放手按原值恢复。不改 uperf.json。

    private data class KgslState(
        val node: String, val origMin: Long, val origMax: Long,
        // 高通附属节点原值（能安全接的都接：pwrlevel 三件套 + force_no_nap；
        // throttling/thermal_pwrlevel 只读监测不写）。null=节点不存在/读不到，跳过。
        var origDefaultPwr: Long? = null,
        var origMinPwr: Long? = null,
        var origMaxPwr: Long? = null,
        var origForceNoNap: Long? = null,
        var extrasCaptured: Boolean = false,
        // v0.3.29：附属节点已退役恢复过原值，之后永不再写（防与 thermal 打架）
        var extrasRetired: Boolean = false
    )

    private fun loadKgslState(ctx: Context): KgslState? {
        val raw = ctx.getSharedPreferences("jitiao", Context.MODE_PRIVATE)
            .getString("kgsl_direct_state", null) ?: return null
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val node = o.optString("node")
        val mn = o.optLong("origMin", 0)
        val mx = o.optLong("origMax", 0)
        // devfreq 原值是 Hz（min<=max）；pwrlevel 原值是档位号（0=最高频，min 档号可大于 max 档号）
        if (node.isEmpty() || mn < 0 || mx < 0 || (mn == 0L && mx == 0L)) return null
        if (node.contains("devfreq") && (mn <= 0 || mx < mn)) return null
        fun optNullable(k: String): Long? = o.optLong(k, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
        return KgslState(
            node, mn, mx,
            optNullable("origDefaultPwr"), optNullable("origMinPwr"),
            optNullable("origMaxPwr"), optNullable("origForceNoNap"),
            o.optBoolean("extrasCaptured", false),
            o.optBoolean("extrasRetired", false)
        )
    }

    private fun saveKgslState(ctx: Context, st: KgslState?) {
        val e = ctx.getSharedPreferences("jitiao", Context.MODE_PRIVATE).edit()
        if (st == null) e.remove("kgsl_direct_state")
        else e.putString(
            "kgsl_direct_state",
            JSONObject().put("node", st.node).put("origMin", st.origMin).put("origMax", st.origMax)
                .apply {
                    st.origDefaultPwr?.let { put("origDefaultPwr", it) }
                    st.origMinPwr?.let { put("origMinPwr", it) }
                    st.origMaxPwr?.let { put("origMaxPwr", it) }
                    st.origForceNoNap?.let { put("origForceNoNap", it) }
                    put("extrasCaptured", st.extrasCaptured)
                    put("extrasRetired", st.extrasRetired)
                }.toString()
        )
        e.commit() // 原值必须落盘：进程被杀后重启不能把钉住的地板当原值
    }

    private fun kgslLog(ctx: Context, tag: String, what: String) {
        runCatching {
            val f = File(ctx.filesDir, "switch.log")
            if (f.length() > 512_000) {
                val tail = f.readLines().takeLast(800)
                f.writeText(tail.joinToString("\n") + "\n")
            }
        }
        // v0.3.29：只写极调自己的 switch.log（日志页与导出都读它并与
        // CTS 日志合并去重）。此前每行日志还单独起一条 su 往 CTS 目录
        // 追加——没 CS 的机器目录不存在、白白失败，一次切档多花五六条 su。
        runCatching {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            File(ctx.filesDir, "switch.log").appendText("[$ts] JITIAO: $tag GPU -> $what\n")
        }
    }

    /**
     * su 普查 kgsl 节点（选型参考 CTS 高通实物清单，只学落点）：优先 devfreq/min_freq|max_freq，
     * 没有 devfreq 才回落 min/max_pwrlevel；force_* 类节点慎用，本版不碰。
     */
    @Volatile private var discoveredKgslNode: String? = null

    private fun discoverKgslNode(): String? {
        discoveredKgslNode?.let { return it }
        val out = RootShell.suOut(
            "for d in /sys/class/kgsl/kgsl-3d0/devfreq /sys/class/devfreq/*kgsl-3d0*; do " +
                "[ -f \"\$d/available_frequencies\" ] && [ -f \"\$d/min_freq\" ] && [ -f \"\$d/max_freq\" ] && echo \"\$d\"; done | head -n 1; " +
                "[ -f /sys/class/kgsl/kgsl-3d0/min_pwrlevel ] && [ -f /sys/class/kgsl/kgsl-3d0/max_pwrlevel ] && " +
                "[ -f /sys/class/kgsl/kgsl-3d0/num_pwrlevels ] && echo /sys/class/kgsl/kgsl-3d0"
        )?.trim()?.lines()?.firstOrNull()?.trim() ?: return null
        // 路径白名单：只认 /sys/ 下含 kgsl-3d0 的干净路径，防拼串注入
        if (!out.startsWith("/sys/") || !out.contains("kgsl-3d0") || out.contains("busmon")) return null
        if (!out.all { it.isLetterOrDigit() || it in "/_.,:+-" }) return null
        discoveredKgslNode = out
        return out
    }

    // v0.3.32：频率表/min/max 与热状态/max_gpuclk 一条 su 全读。
    // 此前热状态单独一条 su，读不到（null）按「无据不拦」照钉——
    // Issue #10 实证：20:50 su 无输出，20:50:53 仍直钉 676MHz，
    // 而 thermal 上限当时只有 608MHz，地板顶着上限抢写拖垮系统。
    // 现在：热节点在但读不到值=不钉；节点真不存在（ABSENT）才放行。
    private data class KgslRead(
        val freqs: List<Long>?, val curMin: Long?, val curMax: Long?,
        val thermal: Long?, val throttling: Long?, val maxGpuclk: Long?,
        val thermalAbsent: Boolean
    )

    private fun readKgsl(node: String): KgslRead {
        val qc = if (node.contains("kgsl-3d0")) {
            "; echo ---; [ -f /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel ] && " +
                "cat /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel || echo ABSENT" +
                "; echo ---; cat /sys/class/kgsl/kgsl-3d0/throttling 2>/dev/null" +
                "; echo ---; cat /sys/class/kgsl/kgsl-3d0/max_gpuclk 2>/dev/null"
        } else ""
        val out = RootShell.suOut(
            "cat $node/available_frequencies; echo ---; cat $node/min_freq; echo ---; cat $node/max_freq$qc"
        ) ?: return KgslRead(null, null, null, null, null, null, false)
        val parts = out.split("---")
        fun num(i: Int) = parts.getOrNull(i)?.trim()?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
        val thermRaw = parts.getOrNull(3)?.trim()?.lines()?.firstOrNull()?.trim()
        return KgslRead(
            parts.getOrNull(0)?.let { UperfGpuCore.parseAvailFreqs(it) },
            num(1), num(2),
            thermRaw?.toLongOrNull(), num(4), num(5),
            thermRaw == "ABSENT"
        )
    }

    private fun writeKgsl(node: String, minV: Long, maxV: Long, safety: Boolean = false) {
        // 硬护栏：devfreq 只写 min_freq 地板，max_freq 永不写（上限
        // 交给系统/thermal）；成对写只许 pwrlevel 回落路（无 devfreq）
        if (node.contains("devfreq")) {
            writeKgslMinOnly(node, minV, safety)
            return
        }
        RootShell.suOut("echo $minV > $node/min_pwrlevel; echo $maxV > $node/max_pwrlevel; echo $minV > $node/min_pwrlevel",
            queueWaitMs = if (safety) -1 else 8_000)
    }

    /** v0.3.32：devfreq 钉/放只写 min_freq 地板，永不写 max_freq——
     *  此前每次钉/放都把 max_freq 写回原上限 840MHz，thermal 压上限
     *  期间等于每切一次应用就和厂商抢写一次上限。max 交给系统/thermal 管，
     *  地板钳在当前 max_gpuclk 之下就不会顶撞。 */
    private fun writeKgslMinOnly(node: String, minV: Long, safety: Boolean = false) {
        RootShell.suOut("echo $minV > $node/min_freq",
            queueWaitMs = if (safety) -1 else 8_000)
    }

    /** v0.3.34：写地板+回读 min/max 一条 su（原写、读两条）。只写 min_freq。
     *  v0.3.41 safety=true（放手恢复原值）：排队不丢弃、常驻会话
     *  失败走旧 exec 兜底——此前 queueWaitMs=-1 无一处调用，
     *  安全动作与周期读同待遇，排队超 8 秒会被丢。 */
    private fun writeKgslMinAndRead(node: String, minV: Long, safety: Boolean = false): Pair<String?, String?> {
        val rb = RootShell.suOut(
            "echo $minV > $node/min_freq; cat $node/min_freq; echo ---; cat $node/max_freq",
            queueWaitMs = if (safety) -1 else 8_000
        )
        return rb?.split("---")?.getOrNull(0) to rb?.split("---")?.getOrNull(1)
    }

    private fun readKgslPair(node: String): Pair<String?, String?> {
        val (minF, maxF) = if (node.contains("devfreq")) "min_freq" to "max_freq"
            else "min_pwrlevel" to "max_pwrlevel"
        val rb = RootShell.suOut("cat $node/$minF; echo ---; cat $node/$maxF")
        return rb?.split("---")?.getOrNull(0) to rb?.split("---")?.getOrNull(1)
    }

    /**
     * pwrlevel 回落钉档（无 devfreq 时）：档位号 0=最高频、num-1=最低频，
     * 按比例换算档位号 min=max 同钉一档（与天玑钉档同语义），原值/回读/放手同 devfreq 路。
     */
    private fun pinPwrLocked(ctx: Context, mode: String, tag: String, node: String) {
        val label = SchedStore.GPU_LABELS[mode] ?: mode
        val out = RootShell.suOut("cat $node/num_pwrlevels; echo ---; cat $node/min_pwrlevel; echo ---; cat $node/max_pwrlevel")
        val parts = out?.split("---")
        val num = parts?.getOrNull(0)?.trim()?.toIntOrNull()
        val curMin = parts?.getOrNull(1)?.trim()?.toLongOrNull()
        val curMax = parts?.getOrNull(2)?.trim()?.toLongOrNull()
        if (num == null || num < 2 || num > 32) {
            setCurrent(null)
            kgslLog(ctx, tag, "直钉 kgsl 失败：pwrlevel 档位数读不到或不合格，不接管")
            return
        }
        var st = loadKgslState(ctx)
        if (st == null || st.node != node) {
            if (curMin == null || curMax == null) {
                setCurrent(null)
                kgslLog(ctx, tag, "直钉 kgsl 失败：pwrlevel 原值读不到，不敢写")
                return
            }
            st = KgslState(node, curMin, curMax)
            saveKgslState(ctx, st)
        }
        val frac = when (mode) {
            "top" -> 1.0; "high" -> 0.75; "mid" -> 0.50; "low" -> 0.30; "floor" -> 0.0
            "a40" -> 0.40; "a60" -> 0.60; "a75" -> 0.75; "a90" -> 0.90
            else -> { setCurrent(null); return }
        }
        var level = Math.round((1.0 - frac) * (num - 1)).toLong()
        // 非拉满不突破原上限（max_pwrlevel 档号越大上限越低，目标档号不得小于原 max 档号）
        if (mode != "top" && level < st.origMax) level = st.origMax
        if (kgslPinnedMode == mode && kgslPinnedTarget == level && kgslNode == node && curMin == level) return
        if (qcThermalBlocking(ctx, tag)) return
        writeKgsl(node, level, level)
        val (rbMin, rbMax) = readKgslPair(node)
        val vMin = UperfGpuCore.verifyDirect(level, rbMin)
        val vMax = UperfGpuCore.verifyDirect(level, rbMax)
        when {
            vMin == UperfGpuCore.Verify.MISMATCH || vMax == UperfGpuCore.Verify.MISMATCH -> {
                writeKgsl(node, st.origMin, st.origMax)
                val (rb2, _) = readKgslPair(node)
                if (UperfGpuCore.verifyDirect(st.origMin, rb2) == UperfGpuCore.Verify.MATCH) {
                    saveKgslState(ctx, null)
                }
                kgslPinnedMode = null; kgslPinnedTarget = 0; kgslNode = null
                setCurrent(null)
                kgslLog(ctx, tag, "直钉 kgsl(pwrlevel) $label 写档未落地（目标档位 $level），已回滚原值")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl $label 未落地，已回滚原值")
                if (++pinFailStreak >= 2) {
                    pinFailStreak = 0
                    enterYield(ctx, "kgsl", level.toString(), rbMin?.trim() ?: "?", node)
                }
            }
            vMin == UperfGpuCore.Verify.NO_EVIDENCE || vMax == UperfGpuCore.Verify.NO_EVIDENCE -> {
                kgslPinnedMode = mode; kgslPinnedTarget = level; kgslPinnedMax = level; kgslNode = node
                pinFailStreak = 0
                lastOwnWriteAt = System.currentTimeMillis(); externalStrikes = 0
                applyQcExtras(ctx, st, mode, 1.0 - level.toDouble() / (num - 1), tag)
                kgslLog(ctx, tag, "直钉 kgsl(pwrlevel) $label 档位$level（回读无据，记账待查）")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl $label 档位$level（回读无据）")
            }
            else -> {
                kgslPinnedMode = mode; kgslPinnedTarget = level; kgslPinnedMax = level; kgslNode = node
                pinFailStreak = 0
                lastOwnWriteAt = System.currentTimeMillis(); externalStrikes = 0
                applyQcExtras(ctx, st, mode, 1.0 - level.toDouble() / (num - 1), tag)
                kgslLog(ctx, tag, "直钉 kgsl(pwrlevel) $label 档位$level（配置没带 GPU 调度，极调接管，回读确认）")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl $label 档位$level，回读确认")
            }
        }
    }

    private val loggedSkipNodes = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun skipLogOnce(ctx: Context, tag: String, nodeName: String) {
        if (loggedSkipNodes.add(nodeName)) {
            kgslLog(ctx, tag, "高通附属节点 $nodeName 读不到/写不进，跳过（不影响主钉档）")
        }
    }

    /**
     * 高通附属节点接管（v0.3.29 合并版）：pwrlevel 三件套（min/max/default）
     * 一条 su 全写＋回读、一条 su 批读原值/监测，合计 2 条 su（此前逐节点
     * 写+读+日志共约 14 条，888 机一次切档拖十几秒、积压发热）。
     * force_no_nap 不再置 1——GPU 不休眠是发热源（thermal_pwrlevel=4 实证），
     * 只把旧版可能置过的值恢复原值。throttling/thermal 只读监测，异常才记。
     * ratio=目标频率/顶频；任一节点不存在/写不进跳过记一次日志。
     */
    /** 读高通热限频状态（thermal_pwrlevel, throttling, max_gpuclk）。
     *  null=节点在但读不到（su 失败/无输出）；节点真不存在返回 (-1, 0, null)。 */
    private fun readQcThermal(): Triple<Long, Long, Long?>? {
        val out = RootShell.suOut(
            "[ -f /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel ] && " +
                "cat /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel || echo ABSENT; echo ---; " +
                "cat /sys/class/kgsl/kgsl-3d0/throttling 2>/dev/null; echo ---; " +
                "cat /sys/class/kgsl/kgsl-3d0/max_gpuclk 2>/dev/null"
        ) ?: return null
        val parts = out.split("---")
        fun num(i: Int) = parts.getOrNull(i)?.trim()?.lines()?.firstOrNull()?.trim()?.toLongOrNull()
        val thermRaw = parts.getOrNull(0)?.trim()?.lines()?.firstOrNull()?.trim()
        if (thermRaw == "ABSENT") return Triple(-1L, 0L, num(2))
        val therm = thermRaw?.toLongOrNull() ?: return null
        return Triple(therm, num(1) ?: 0L, num(2))
    }

    /** 热限频中返回 true（不许直钉）。v0.3.32：读不到也拦——su 无输出
     *  正是系统被拖垮的时刻，此时照钉是 Issue #10 的卡死链；只有热
     *  节点真不存在（-1）才放行。 */
    private fun qcThermalBlocking(ctx: Context, tag: String): Boolean {
        // 冷却期内不探不钉（探热状态本身也是一条 su）
        if (thermalCooling()) {
            if (!thermalLogged) {
                thermalLogged = true
                kgslLog(ctx, tag, "高通热避让冷却中（剩${thermalRemainSec()}秒，原因：$thermalReason），不钉档")
            }
            setCurrent(null)
            return true
        }
        val t = readQcThermal() ?: run {
            enterThermalBlock(ctx, tag, "热状态读不到（su 无输出）")
            return true
        }
        lastThermalState =
            "thermal_pwrlevel=${t.first} throttling=${t.second} max_gpuclk=${t.third ?: "?"}"
        if (t.first < 0) return false
        if (t.first <= 0 && t.second == 0L) {
            thermalBlocked = false
            thermalLogged = false
            return false
        }
        if (tryThermalOverride(ctx, tag, t.first)) return false
        enterThermalBlock(ctx, tag, "热限频中 $lastThermalState")
        return true
    }

    /**
     * 高通附属节点退役（v0.3.30）：只执行一次，标记独立落盘（按开机次数），
     * 不再挂在 kgsl_direct_state 里——v0.3.29 放手就删状态，标记跟着丢，
     * 每次钉档都重新现读「原值」再全写一遍（min_pwrlevel 在 0/9 间来回，
     * 现读值已被 thermal/厂商改动污染，等于反复和厂商抢写）。
     * 只有旧版真捕获过原值（extrasCaptured）才恢复那一份；没捕获过就
     * 什么都不写直接退役——sysfs 重启自清，旧版置过的值重启后不存在。
     */
    private fun applyQcExtras(ctx: Context, st: KgslState, mode: String, ratio: Double, tag: String) {
        if (!st.node.contains("kgsl-3d0")) return
        // 附属节点永不再写：退役恢复只执行一次，已退役直接返回
        // （连 prefs 都不重写）；没捕获过原值也只落退役标记不写节点
        if (st.extrasRetired) return
        val prefs = ctx.getSharedPreferences("jitiao", Context.MODE_PRIVATE)
        val boot = runCatching {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        if (boot >= 0 && prefs.getInt("qc_extras_retired_boot", -2) == boot) return
        if (st.extrasCaptured && !st.extrasRetired) {
            val base = "/sys/class/kgsl/kgsl-3d0"
            val targets = listOfNotNull(
                st.origMinPwr?.let { Triple("min_pwrlevel", it, it) },
                st.origMaxPwr?.let { Triple("max_pwrlevel", it, it) },
                st.origDefaultPwr?.let { Triple("default_pwrlevel", it, it) },
                st.origForceNoNap?.let { Triple("force_no_nap", it, it) }
            )
            if (targets.isNotEmpty()) {
                writeExtrasMerged(ctx, tag, base, targets, "高通附属退役恢复原值（仅此一次）")
            }
        }
        st.extrasRetired = true
        saveKgslState(ctx, st)
        if (boot >= 0) prefs.edit().putInt("qc_extras_retired_boot", boot).apply()
    }

    /**
     * 附属节点合并写：一条 su 写全部目标＋回读全部，Kotlin 按三态判定；
     * 读到不符的节点一条 su 回滚原值并记一次跳过。返回是否全部落地/无据。
     */
    private fun writeExtrasMerged(
        ctx: Context, tag: String, base: String,
        targets: List<Triple<String, Long, Long?>>, label: String
    ): Boolean {
        val writable = targets.filter { it.third != null }
        targets.filter { it.third == null }.forEach { skipLogOnce(ctx, tag, it.first) }
        if (writable.isEmpty()) return true
        val cmd = buildString {
            for ((name, value, _) in writable) append("echo $value > $base/$name 2>/dev/null; ")
            for ((name, _, _) in writable) append("cat $base/$name 2>/dev/null; echo ---; ")
            append("true")
        }
        val rbParts = RootShell.suOut(cmd)?.split("---")
        var ok = true
        val done = mutableListOf<String>()
        val rollback = mutableListOf<Pair<String, Long>>()
        writable.forEachIndexed { i, (name, value, orig) ->
            when (UperfGpuCore.verifyDirect(value, rbParts?.getOrNull(i))) {
                UperfGpuCore.Verify.MATCH -> done += "$name=$value"
                UperfGpuCore.Verify.NO_EVIDENCE -> done += "$name=$value(回读无据)"
                UperfGpuCore.Verify.MISMATCH -> {
                    ok = false
                    if (orig != null) rollback += name to orig
                    skipLogOnce(ctx, tag, "$name(写不进已回滚)")
                }
            }
        }
        if (rollback.isNotEmpty()) {
            RootShell.suOut(
                rollback.joinToString("; ") { (n, v) -> "echo $v > $base/$n 2>/dev/null" } + "; true"
            )
        }
        if (done.isNotEmpty()) kgslLog(ctx, tag, "$label ${done.joinToString(" ")} 回读确认")
        return ok
    }

    /** 放手时附属退役同口径：只执行一次（独立落盘标记），之后永不再写。 */
    private fun restoreQcExtras(ctx: Context, st: KgslState, tag: String): Boolean {
        applyQcExtras(ctx, st, "", 0.0, tag)
        return true
    }

    /** 天玑 devfreq 兜底节点（mali）：gpufreqv2/老 gpufreq 都没有时用。 */
    private fun discoverMaliNode(): String? {
        val out = RootShell.suOut(
            "for d in /sys/class/devfreq/*mali* /sys/class/devfreq/*.mali; do " +
                "[ -f \"\$d/available_frequencies\" ] && [ -f \"\$d/min_freq\" ] && [ -f \"\$d/max_freq\" ] && echo \"\$d\"; done | head -n 1"
        )?.trim()?.lines()?.firstOrNull()?.trim() ?: return null
        if (!out.startsWith("/sys/") || !out.contains("mali", ignoreCase = true)) return null
        if (!out.all { it.isLetterOrDigit() || it in "/_.,:+-" }) return null
        return out
    }

    /**
     * 天玑老 gpufreq 通道（gpufreqv2 不在时）：读 gpufreq_opp_table 建阶梯（kHz），
     * 写目标频率到 gpufreq_opp_freq，放手写 0。回读三态同规矩。节点不在返回 false 走下一通道。
     */
    private fun pinOpp1IfPresent(ctx: Context, mode: String, tag: String): Boolean {
        val probe = RootShell.suOut(
            "test -e /proc/gpufreq/gpufreq_opp_freq && test -e /proc/gpufreq/gpufreq_opp_table && echo Y"
        )?.trim()
        if (probe != "Y") return false
        val label = SchedStore.GPU_LABELS[mode] ?: mode
        val table = RootShell.suOut("cat /proc/gpufreq/gpufreq_opp_table") ?: return true
        val freqs = Regex("\\d+").findAll(table).mapNotNull { it.value.toLongOrNull() }
            .filter { it in 100_000L..2_500_000L }.distinct().sorted().toList()
        if (freqs.size < 4 || freqs.last() < 300_000L) {
            setCurrent(null)
            kgslLog(ctx, tag, "天玑老 gpufreq 频率表读不到或不合格，跳过不接管")
            return true
        }
        logChipParamsOnce(tag)
        val frac = UperfGpuCore.gpuFrac(mode, socModel()) ?: run { setCurrent(null); return true }
        val target = UperfGpuCore.targetForFrac(freqs, frac)
        if (opp1PinnedMode == mode && opp1PinnedTarget == target) return true
        // 拉满档 GED 抬升（节点在才接，逐项回读；不在跳过记日志）
        if (mode == "top") gedBoostLocked(ctx, tag) else gedRestoreLocked(ctx, tag)
        RootShell.suOut("echo $target > /proc/gpufreq/gpufreq_opp_freq")
        val rb = RootShell.suOut("cat /proc/gpufreq/gpufreq_opp_freq")
        val nums = rb?.let { Regex("\\d+").findAll(it).mapNotNull { m -> m.value.toLongOrNull() }.toList() }
        when {
            nums.isNullOrEmpty() -> {
                opp1PinnedMode = mode; opp1PinnedTarget = target
                lastOwnWriteAt = System.currentTimeMillis(); externalStrikes = 0
                kgslLog(ctx, tag, "天玑老 gpufreq 直钉 $label ${target / 1000}MHz（回读无据，记账待查）")
            }
            target in nums -> {
                opp1PinnedMode = mode; opp1PinnedTarget = target
                lastOwnWriteAt = System.currentTimeMillis(); externalStrikes = 0
                kgslLog(ctx, tag, "天玑老 gpufreq 直钉 $label ${target / 1000}MHz，回读确认")
            }
            else -> {
                RootShell.suOut("echo 0 > /proc/gpufreq/gpufreq_opp_freq")
                gedRestoreLocked(ctx, tag)
                opp1PinnedMode = null; opp1PinnedTarget = 0
                setCurrent(null)
                kgslLog(ctx, tag, "天玑老 gpufreq 直钉 $label 写档未落地，已回滚放手")
            }
        }
        return true
    }

    private fun releaseOpp1Locked(ctx: Context, tag: String) {
        if (opp1PinnedMode == null) return
        lastOwnWriteAt = System.currentTimeMillis()
        RootShell.suOut("echo 0 > /proc/gpufreq/gpufreq_opp_freq")
        val rb = RootShell.suOut("cat /proc/gpufreq/gpufreq_opp_freq")
        val nums = rb?.let { Regex("\\d+").findAll(it).mapNotNull { m -> m.value.toLongOrNull() }.toList() }
        opp1PinnedMode = null; opp1PinnedTarget = 0
        when {
            nums.isNullOrEmpty() -> kgslLog(ctx, tag, "天玑老 gpufreq 已放手写 0，回读无据记账")
            0L in nums -> kgslLog(ctx, tag, "天玑老 gpufreq 已放手，回读确认")
            else -> kgslLog(ctx, tag, "天玑老 gpufreq 放手回读不符，报警")
        }
    }

    /** GED 拉满抬升（天玑）：原值先存、写后回读；节点不在跳过记一次日志。 */
    private fun gedBoostLocked(ctx: Context, tag: String) {
        if (gedSaved == null) {
            val lines = RootShell.suOut(
                "cat /sys/kernel/ged/hal/custom_upbound_gpu_freq; " +
                    "cat /sys/kernel/ged/hal/custom_boost_gpu_freq; " +
                    "cat /sys/kernel/ged/hal/total_gpu_freq_level_count"
            )?.lines()?.map { it.trim() } ?: emptyList()
            val up = lines.getOrNull(0)?.toIntOrNull()
            val bs = lines.getOrNull(1)?.toIntOrNull()
            val total = lines.getOrNull(2)?.filter { it.isDigit() }?.toIntOrNull()
            if (up != null && bs != null && total != null && total in 8..128) {
                gedSaved = Triple(up, bs, total - 1)
            } else {
                skipLogOnce(ctx, tag, "GED")
                return
            }
        }
        val g = gedSaved!!
        RootShell.suOut(
            "echo ${g.third} > /sys/kernel/ged/hal/custom_upbound_gpu_freq; " +
                "echo ${g.third} > /sys/kernel/ged/hal/custom_boost_gpu_freq"
        )
        val rb = RootShell.suOut(
            "cat /sys/kernel/ged/hal/custom_upbound_gpu_freq; cat /sys/kernel/ged/hal/custom_boost_gpu_freq"
        )?.lines()?.map { it.trim().toIntOrNull() }
        when {
            rb == null || rb.any { it == null } ->
                kgslLog(ctx, tag, "GED 拉满抬升回读无据，记账")
            rb.all { it == g.third } ->
                kgslLog(ctx, tag, "GED 拉满抬升 level ${g.third} 回读确认")
            else -> kgslLog(ctx, tag, "GED 拉满抬升回读不符，报警")
        }
    }

    private fun gedRestoreLocked(ctx: Context, tag: String) {
        val g = gedSaved ?: return
        RootShell.suOut(
            "echo ${g.first} > /sys/kernel/ged/hal/custom_upbound_gpu_freq; " +
                "echo ${g.second} > /sys/kernel/ged/hal/custom_boost_gpu_freq"
        )
        val rb = RootShell.suOut(
            "cat /sys/kernel/ged/hal/custom_upbound_gpu_freq; cat /sys/kernel/ged/hal/custom_boost_gpu_freq"
        )?.lines()?.map { it.trim().toIntOrNull() }
        when {
            rb == null || rb.any { it == null } ->
                kgslLog(ctx, tag, "GED 已写回原值回读无据")
            rb.getOrNull(0) == g.first && rb.getOrNull(1) == g.second ->
                kgslLog(ctx, tag, "GED 已恢复原值回读确认")
            else -> kgslLog(ctx, tag, "GED 恢复回读不符，报警")
        }
        gedSaved = null
    }

    private fun pinKgslLocked(ctx: Context, mode: String, tag: String, nodeOverride: String? = null) {
        val label = SchedStore.GPU_LABELS[mode] ?: mode
        val node = nodeOverride ?: discoverKgslNode() ?: run {
            setCurrent(null)
            kgslLog(ctx, tag, "直钉 kgsl 失败：找不到 kgsl-3d0 devfreq 节点，不接管")
            UperfGpu.noteDirectAction(ctx, "直钉 kgsl 失败：找不到 GPU 节点")
            return
        }
        if (!node.contains("devfreq")) {
            pinPwrLocked(ctx, mode, tag, node)
            return
        }
        // 热冷却期内连读都不读（一条 su 都不起），巡检冷却满再接回
        if (node.contains("kgsl-3d0") && thermalCooling() &&
            !(thermalOverrideEnabled(ctx) && System.currentTimeMillis() >= redlineUntil)) {
            if (!thermalLogged) {
                thermalLogged = true
                kgslLog(ctx, tag, "高通热避让冷却中（剩${thermalRemainSec()}秒，原因：$thermalReason），不钉档")
            }
            setCurrent(null)
            return
        }
        val rd = readKgsl(node)
        val (freqs, curMin, curMax) = Triple(rd.freqs, rd.curMin, rd.curMax)
        if (freqs == null) {
            setCurrent(null)
            kgslLog(ctx, tag, "直钉 kgsl 失败：$node 频率表读不到或不合格，不接管")
            UperfGpu.noteDirectAction(ctx, "直钉 kgsl 失败：频率表读不到")
            return
        }
        // 原值 first-write-wins：已有持久化原值（同节点）永不覆盖，防把钉住的值当原值存
        var st = loadKgslState(ctx)
        if (st == null || st.node != node) {
            if (curMin == null || curMax == null || curMin <= 0 || curMax < curMin) {
                setCurrent(null)
                kgslLog(ctx, tag, "直钉 kgsl 失败：原 min/max 读不到，不敢写")
                return
            }
            st = KgslState(node, curMin, curMax)
            saveKgslState(ctx, st)
        }
        val rawTarget = if (node.contains("mali", ignoreCase = true)) {
            logChipParamsOnce(tag)
            val frac = UperfGpuCore.gpuFrac(mode, socModel()) ?: run { setCurrent(null); return }
            UperfGpuCore.targetForFrac(freqs, frac)
        } else {
            UperfGpuCore.directTarget(freqs, mode) ?: run { setCurrent(null); return }
        }
        // v0.3.32 保守钉档（高通）：热状态与当前上限同一次 su 已读到。
        // ①thermal>0/throttling≠0 不钉；②热节点在但读不到不钉（su 无
        // 输出=系统正被拖垮）；③地板绝不超过当前 max_gpuclk（thermal
        // 压上限时地板顶上限抢写是卡死链），向下吸附到真实频率档。
        var capFreq = st.origMax
        if (node.contains("kgsl-3d0")) {
            lastThermalState =
                "thermal_pwrlevel=${rd.thermal ?: "?"} throttling=${rd.throttling ?: "?"} max_gpuclk=${rd.maxGpuclk ?: "?"}"
            if (!rd.thermalAbsent && (rd.thermal == null || rd.maxGpuclk == null)) {
                enterThermalBlock(ctx, tag, "热状态/max_gpuclk 读不到（su 无输出）$lastThermalState")
                return
            }
            // max_gpuclk 被压到频率表顶之下=厂商正在限频（888 实证
            // 608<840），哪怕 thermal_pwrlevel 恰好读到 0 也绝不钉
            val capPressed = rd.maxGpuclk != null && rd.maxGpuclk > 0 &&
                rd.maxGpuclk < freqs.last()
            if ((rd.thermal ?: 0) > 0 || (rd.throttling ?: 0) != 0L || capPressed) {
                // v0.3.35 热限频接管开关开：顶住上限继续钉（温度红线内）；
                // 关/红线/温度无据走原避让。
                if (tryThermalOverride(ctx, tag, rd.thermal)) {
                    capFreq = st.origMax
                } else {
                    enterThermalBlock(ctx, tag,
                        "热限频中 $lastThermalState 频率表顶=${freqs.last()}")
                    return
                }
            } else {
                thermalBlocked = false
                thermalLogged = false
                rd.maxGpuclk?.takeIf { it > 0 }?.let { capFreq = minOf(capFreq, it) }
            }
        }
        // 地板钳在当前上限之下并向下吸附真实档（拉满也一样：上限被压时
        // 拉满=钉到当前上限，不许顶穿）
        var target = minOf(rawTarget, capFreq)
        target = freqs.filter { it <= target }.maxOrNull() ?: freqs.first()
        val desiredMax = capFreq
        if (kgslPinnedMode == mode && kgslPinnedTarget == target && kgslNode == node && curMin == target) {
            return // 已钉在位且实物没被外部改动，去重
        }
        // 只写 min_freq 地板，max_freq 永不写（交给系统/thermal）；写+回读一条 su
        val (rbMin, rbMax) = writeKgslMinAndRead(node, target)
        val vMin = UperfGpuCore.verifyDirect(target, rbMin)
        val vMax = UperfGpuCore.Verify.MATCH
        when {
            vMin == UperfGpuCore.Verify.MISMATCH || vMax == UperfGpuCore.Verify.MISMATCH -> {
                // 真失败：回滚原地板，Q 版回睡姿；原值记录保留与否看回滚回读
                writeKgslMinOnly(node, st.origMin)
                val rb2 = RootShell.suOut("cat $node/min_freq")
                if (UperfGpuCore.verifyDirect(st.origMin, rb2) == UperfGpuCore.Verify.MATCH) {
                    saveKgslState(ctx, null)
                }
                kgslPinnedMode = null; kgslPinnedTarget = 0; kgslNode = null
                setCurrent(null)
                kgslLog(ctx, tag, "直钉 kgsl $label 写档未落地（目标 ${target / 1000000}MHz），已回滚原值")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl $label 未落地，已回滚原值")
                // 写不进去多半是别人在管这个节点：连续两次就让开，不硬钉打架
                if (++pinFailStreak >= 2) {
                    pinFailStreak = 0
                    enterYield(ctx, "kgsl", target.toString(), rbMin?.trim() ?: "?", node)
                }
            }
            vMin == UperfGpuCore.Verify.NO_EVIDENCE || vMax == UperfGpuCore.Verify.NO_EVIDENCE -> {
                kgslPinnedMode = mode; kgslPinnedTarget = target; kgslPinnedMax = desiredMax; kgslNode = node
                pinFailStreak = 0
                lastOwnWriteAt = System.currentTimeMillis(); externalStrikes = 0
                applyQcExtras(ctx, st, mode, target.toDouble() / freqs.last(), tag)
                kgslLog(ctx, tag, "直钉 kgsl $label ${target / 1000000}MHz（回读无据，记账待查）")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl $label ${target / 1000000}MHz（回读无据）")
            }
            else -> {
                kgslPinnedMode = mode; kgslPinnedTarget = target; kgslPinnedMax = desiredMax; kgslNode = node
                pinFailStreak = 0
                lastOwnWriteAt = System.currentTimeMillis(); externalStrikes = 0
                applyQcExtras(ctx, st, mode, target.toDouble() / freqs.last(), tag)
                kgslLog(ctx, tag, "直钉 kgsl $label ${target / 1000000}MHz（钉前 min/max=$curMin/$curMax，当前上限=${capFreq / 1000000}MHz，钉后回读=${rbMin?.trim()}/${rbMax?.trim()}，只写地板接管回读确认）")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl $label ${target / 1000000}MHz，回读确认")
            }
        }
    }

    @Volatile private var lastReleaseAttemptAt = 0L
    @Volatile private var lastReleaseKey: String = ""

    private fun releaseKgslLocked(ctx: Context, tag: String) {
        restoreThermalDeferred(ctx, tag)
        val st = loadKgslState(ctx) ?: run {
            kgslPinnedMode = null; kgslPinnedTarget = 0; kgslNode = null
            return
        }
        // 放手只执行一次：没钉着、原值记录还在（上次回读不符/无据保留）
        // 时，60 秒内不重复起 su 重试恢复——切应用事件再密也只放一次
        val key = "${st.node}|${st.origMin}|${st.origMax}"
        if (kgslPinnedMode == null && key == lastReleaseKey &&
            System.currentTimeMillis() - lastReleaseAttemptAt < 60_000
        ) return
        lastReleaseKey = key
        lastReleaseAttemptAt = System.currentTimeMillis()
        lastOwnWriteAt = System.currentTimeMillis()
        // v0.3.32：devfreq 放手只恢复 min 地板，max_freq 从没写过也不
        // 回写——thermal 压上限期间把 max 写回 840 是抢写。pwrlevel 路
        // 仍成对恢复（那条路钉的是档位对）。
        val devfreq = st.node.contains("devfreq")
        val (rbMin, rbMax) = if (devfreq) writeKgslMinAndRead(st.node, st.origMin, safety = true)
        else {
            writeKgsl(st.node, st.origMin, st.origMax, safety = true)
            readKgslPair(st.node)
        }
        val vMin = UperfGpuCore.verifyDirect(st.origMin, rbMin)
        val vMax = if (devfreq) UperfGpuCore.Verify.MATCH
            else UperfGpuCore.verifyDirect(st.origMax, rbMax)
        kgslPinnedMode = null; kgslPinnedTarget = 0; kgslNode = null
        when {
            vMin == UperfGpuCore.Verify.MATCH && vMax == UperfGpuCore.Verify.MATCH -> {
                if (restoreQcExtras(ctx, st, tag)) saveKgslState(ctx, null)
                val origText = if (st.node.contains("devfreq")) {
                    "${st.origMin / 1000000}-${st.origMax / 1000000}MHz"
                } else "pwrlevel ${st.origMin}/${st.origMax}"
                kgslLog(ctx, tag, "直钉 kgsl 已放手，恢复原值 $origText" +
                    if (lastReleaseReason.isEmpty()) "" else "（原因：$lastReleaseReason）")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl 已放手，恢复原值")
            }
            vMin == UperfGpuCore.Verify.MISMATCH || vMax == UperfGpuCore.Verify.MISMATCH -> {
                // 原值记录保留，下次放手/对账再试
                kgslLog(ctx, tag, "直钉 kgsl 放手回读不符，报警（原值记录保留待重试）")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl 放手回读不符，待重试")
            }
            else -> {
                kgslLog(ctx, tag, "直钉 kgsl 已写回原值但回读无据，记账待查（原值记录保留）")
                UperfGpu.noteDirectAction(ctx, "直钉 kgsl 放手回读无据，待查")
            }
        }
        if (currentMode != null && pinnedIdx == null) setCurrent(null)
    }

    /**
     * 外部放手入口（UI 关开关 / 配置旋钮接管前）：没钉没存原值直接返回不起 su。
     * sync=true 时在当前线程做完（reconcile 写配置前必须先放手，防两路抢写）。
     */
    fun releaseKgsl(ctx: Context, tag: String, sync: Boolean = false) {
        if (kgslPinnedMode == null && loadKgslState(ctx) == null) return
        if (sync) {
            synchronized(lock) { if (RootShell.hasRoot()) releaseKgslLocked(ctx, tag) }
        } else {
            Thread { synchronized(lock) { if (RootShell.hasRoot()) releaseKgslLocked(ctx, tag) } }.start()
        }
    }


    private fun pinLocked(idx: Int, mode: String, tag: String) {
        logChipParamsOnce(tag)
        val label = SchedStore.GPU_LABELS[mode] ?: mode
        var gedCmd = ""
        var rollbackGed: Triple<Int, Int, Int>? = null
        if (mode == "top") {
            if (gedSaved == null) {
                // GED 三个原值一条 su 批读（原 3 次）
                val lines = RootShell.suOut(
                    "cat /sys/kernel/ged/hal/custom_upbound_gpu_freq; " +
                        "cat /sys/kernel/ged/hal/custom_boost_gpu_freq; " +
                        "cat /sys/kernel/ged/hal/total_gpu_freq_level_count"
                )?.lines()?.map { it.trim() } ?: emptyList()
                val up = lines.getOrNull(0)?.toIntOrNull()
                val bs = lines.getOrNull(1)?.toIntOrNull()
                val total = lines.getOrNull(2)?.filter { it.isDigit() }?.toIntOrNull()
                if (up != null && bs != null && total != null && total in 8..128) {
                    gedSaved = Triple(up, bs, total - 1)
                }
            }
            gedSaved?.let {
                gedCmd = "echo ${it.third} > /sys/kernel/ged/hal/custom_upbound_gpu_freq; echo ${it.third} > /sys/kernel/ged/hal/custom_boost_gpu_freq; "
                rollbackGed = it
            }
        } else if (gedSaved != null) {
            // 非拉满档：GED 抬升是拉满专属，先还原再钉档
            val g = gedSaved!!
            gedCmd = "echo ${g.first} > /sys/kernel/ged/hal/custom_upbound_gpu_freq; echo ${g.second} > /sys/kernel/ged/hal/custom_boost_gpu_freq; "
            gedSaved = null
        }
        // 写档＋回读＋日志一条 su：shell 按回读解析值决定记成功还是
        // 回滚放手（fix 与 GED 一并还原）；回读原文仍回传 Kotlin 按
        // 三态复核（读到不符=真失败、读不懂=无据算成功，语义不变）。
        val rbGedCmd = rollbackGed?.let {
            "echo ${it.first} > /sys/kernel/ged/hal/custom_upbound_gpu_freq; echo ${it.second} > /sys/kernel/ged/hal/custom_boost_gpu_freq; "
        } ?: ""
        val cmd = gedCmd + "echo $idx > $FIX; rb=\$(cat $FIX 2>/dev/null); printf '%s\\n' \"\$rb\"; " +
            "parsed=\$(printf %s \"\$rb\" | sed -n 's/.*OPP index: *\\(-\\{0,1\\}[0-9]\\{1,\\}\\).*/\\1/p' | head -n 1); " +
            "[ -z \"\$parsed\" ] && parsed=\$(printf %s \"\$rb\" | head -n 1 | tr -d ' '); " +
            "case \"\$rb\" in *'index is disabled'*) parsed=-1;; esac; " +
            "if printf %s \"\$parsed\" | grep -Eq '^-?[0-9]+$' && [ \"\$parsed\" != '$idx' ]; then " +
            "echo -1 > $FIX; " + rbGedCmd + logCmd(tag, "$label 写档未落地，已放手") +
            "; else " + logCmd(tag, "$label(idx$idx)") + "; fi"
        val out = RootShell.suOut(cmd) ?: return
        val rb = parseFix(out)
        if (rb != null && rb != idx) {
            // 真失败：shell 已回滚放手，本地状态同步清掉
            if (rollbackGed != null) gedSaved = null
            pinnedIdx = null
            setCurrent(null)
            return
        }
        pinnedIdx = idx
        lastOwnWriteAt = System.currentTimeMillis()
        externalStrikes = 0
        // GED 抬升回读核验（拉满档）：读到不符报警、读不到无据记账，不冒充落地
        if (mode == "top" && gedSaved != null) {
            val g = gedSaved!!
            val rb = RootShell.suOut(
                "cat /sys/kernel/ged/hal/custom_upbound_gpu_freq; cat /sys/kernel/ged/hal/custom_boost_gpu_freq"
            )?.lines()?.map { it.trim().toIntOrNull() }
            val what = when {
                rb == null || rb.any { it == null } -> "GED 拉满抬升回读无据，记账"
                rb.all { it == g.third } -> "GED 拉满抬升 level ${g.third} 回读确认"
                else -> "GED 拉满抬升回读不符，报警"
            }
            RootShell.suOut(logCmd(tag, what), tag = "写日志", droppable = true)
        }
    }

    private fun releaseLocked(tag: String) {
        if (pinnedIdx == null && gedSaved == null) return
        var cmd = "echo -1 > $FIX; "
        val gedOrig = gedSaved
        gedSaved?.let {
            cmd += "echo ${it.first} > /sys/kernel/ged/hal/custom_upbound_gpu_freq; echo ${it.second} > /sys/kernel/ged/hal/custom_boost_gpu_freq; "
            gedSaved = null
        }
        // 放手＋日志一条 su（安全动作：排队不丢、会话失败 exec 兜底）
        RootShell.suOut(cmd + logCmd(tag, "放手"), queueWaitMs = -1)
        pinnedIdx = null
        if (gedOrig != null) {
            val rb = RootShell.suOut(
                "cat /sys/kernel/ged/hal/custom_upbound_gpu_freq; cat /sys/kernel/ged/hal/custom_boost_gpu_freq"
            )?.lines()?.map { it.trim().toIntOrNull() }
            val what = when {
                rb == null || rb.any { it == null } -> "GED 已写回原值回读无据"
                rb.getOrNull(0) == gedOrig.first && rb.getOrNull(1) == gedOrig.second ->
                    "GED 已恢复原值回读确认"
                else -> "GED 恢复回读不符，报警"
            }
            RootShell.suOut(logCmd(tag, what), tag = "写日志", droppable = true)
        }
    }
}

/**
 * 前台监听：无障碍窗口切换事件驱动（系统推送当前前台包名，不轮询、不读界面内容）。
 * 命中规则后按当前后端写档切档（CTS 写 config.txt、uperf 写 cur_powermode.txt），并在日志里留 [JITIAO] 一行便于对账。
 * 比照 CS-Controller 的机制自研实现，并补两处：600ms 防抖（切应用 settle 后才动手）、回落档默认均衡。
 */
class SchedService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    @Volatile private var lastPkg: String? = null
    @Volatile private var lastMode: String? = null
    @Volatile private var screenIsOff = false
    // 无调度跳过写档只记一次日志，认出调度后复位（v0.3.28，治日志被写档失败挤满）
    @Volatile private var noSchedLogged = false
    @Volatile private var lastActualCheckAt = 0L
    @Volatile private var lastNoteTitle: String = "极调运行中"
    @Volatile private var lastNoteText: String = "等待应用切换…"

    /** 关屏/亮屏广播：关屏切省电、亮屏恢复——2017 年「待机锁核、亮屏开核」的现行版。 */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenOff()
                Intent.ACTION_SCREEN_ON -> onScreenOn()
            }
        }
    }
    private val labelCache = android.util.LruCache<String, String>(64)
    // 缓存 key 带档位+版本号：覆盖安装换图后旧 bitmap 绝不能再命中
    private val noteAvatarCache = HashMap<String, android.graphics.Bitmap>()
    private var oldChannelDeleted = false
    private var lastNoteKey: String? = null
    private var imeCache: String? = null
    private var imeCacheAt: Long = 0
    private var lastMonitorReevalAt = 0L

    private var lastModuleCheckAt = 0L
    private val moduleCheckRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 看门狗（v0.3.33 扩大）：10 秒一判三件事——
     *  ①悬浮窗：当前应用该显窗却没挂上就重判重建。旧版只在
     *  desiredVisible=true 时动作，窗被藏过一次（临时窗口/关屏竞态/
     *  服务重连）desired=false 就永远不回来（Issue #12 消失链）。
     *  现在按 lastPkg 实物重判该不该显，不看旧期望。
     *  ②采样心跳停摆就重启采样。
     *  ③模块禁用巡查：积极调度中每 120 秒轻探针，变化才全量识别，模块中途被关
     *  立即放手钉档并阻断重钉，恢复在跑后接回。 */
    private val monitorWatchdog = object : Runnable {
        override fun run() {
            runCatching {
                val cfg = SchedStore.load(this@SchedService)
                val pkg = lastPkg
                if (cfg.monitor && !screenIsOff && pkg != null && pkg != packageName &&
                    (!cfg.monitorAuto || SchedStore.gpuManaged(cfg, pkg)) &&
                    !GameMonitor.attached
                ) applyMonitor()
                if (GameMonitor.sampleStale) GameMonitor.restartSampling()
                // v0.3.39 前台校正（Issue #17）：游戏窗口事件漏了/
                // 服务在游戏里重连时，lastPkg 停在桌面，FPS 误判
                // 桌面停探、GPU 也不接管。认的前台是桌面（或还没
                // 认出）且监测窗开着时，10 秒一轮 root 查实物前台
                // 校正；真在桌面查到桌面，不动作。
                // v0.3.40 冲突修（Issue #18 接管后非常卡）：dumpsys 是
                // 重命令（system_server 全量转储），10 秒一轮在游戏里
                // 抢 su 门+压系统服务，查活/监测批读连环被丢。降到
                // 60 秒一轮；监测窗已挂且 FPS 有数=已认到游戏层，
                // 不再校正。真误判桌面时最迟 60 秒恢复，FPS 探针
                // 切包恢复不受影响。
                if (cfg.monitor && !screenIsOff && (pkg == null || isHomePkg(pkg)) &&
                    !(GameMonitor.attached && FpsProbe.lastFps != null) &&
                    System.currentTimeMillis() - lastFgCorrectAt >= 60_000
                ) {
                    lastFgCorrectAt = System.currentTimeMillis()
                    correctForeground()
                }
                checkModuleTransition()
            }
            handler.postDelayed(this, 10_000)
        }
    }

    @Volatile private var lastModuleSig: String? = null
    @Volatile private var lastFgCorrectAt: Long = 0
    @Volatile private var lastForegroundAt: Long = 0

    /** 模块中途被关/恢复巡查（后台线程，积极调度时才探）。
     *  v0.3.34 减负：120 秒一条轻探针（只看 disable 标记+进程存活，
     *  不读整份配置），签名没变就不做全量识别；签名变化（模块被关/
     *  恢复/进程死）才全量识别判定。减负/熔断中暂停巡查，退避后补探
     *  ——禁用识别最迟延迟一个退避期，如实标注。 */
    private fun checkModuleTransition() {
        val now = System.currentTimeMillis()
        if (now - lastModuleCheckAt < 120_000) return
        val active = GpuControl.currentMode != null ||
            GpuControl.moduleDisabledBlock ||
            System.currentTimeMillis() - lastForegroundAt < 600_000
        if (!active) return
        if (RootShell.suCoolingDown() || RootShell.shedding()) return
        if (!moduleCheckRunning.compareAndSet(false, true)) return
        lastModuleCheckAt = now
        Thread {
            try {
                val sig = RootShell.suOut(
                    "for d in MW_CpuTurboScheduler LittleYouran uperf; do " +
                        "[ -f /data/adb/modules/\$d/disable ] && echo DIS_\$d; " +
                        "[ -d /data/adb/modules/\$d ] && echo DIR_\$d; done; " +
                        "pidof uperf >/dev/null && echo PID_up; " +
                        "pidof MW_CpuSpeedController >/dev/null && echo PID_cs; " +
                        "pidof Littleyouran >/dev/null && echo PID_cs2; true"
                )?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?.sorted()?.joinToString(",")
                if (sig != null && sig == lastModuleSig && Recognition.current != null) {
                    return@Thread // 签名没变：模块状态没动，不全量识别
                }
                val prevKind = Recognition.current?.activeKind()
                val r = Recognition.recognize(this)
                // 签名等识别可读后再存：探针失败存了就永不重试（模块被关漏检）
                if (sig != null && r.readable) lastModuleSig = sig
                val disabled = (r.csEvidence?.disableMarked == true &&
                    r.cs == BackendId.HouseState.INSTALLED_NOT_RUNNING) ||
                    (r.uperfEvidence?.disableMarked == true &&
                        r.uperf == BackendId.HouseState.INSTALLED_NOT_RUNNING)
                when {
                    prevKind != null && r.activeKind() == null && disabled &&
                        !GpuControl.moduleDisabledBlock -> {
                        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                            .format(Date())
                        runCatching {
                            File(filesDir, "switch.log").appendText(
                                "[$ts] JITIAO: 调度模块已在 Magisk 禁用，GPU 钉档放手并阻断重钉\n"
                            )
                        }
                        GpuControl.setModuleDisabledBlock(true, this)
                        handler.post {
                            lastEvent = "调度模块已禁用 · GPU 已放手"
                            startNote("极调运行中", "调度模块已在 Magisk 禁用，GPU 已放手")
                        }
                    }
                    r.activeKind() != null && GpuControl.moduleDisabledBlock -> {
                        GpuControl.setModuleDisabledBlock(false, this)
                        handler.post {
                            val pkg = lastPkg
                            if (pkg != null && !screenIsOff) applyFor(pkg)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                moduleCheckRunning.set(false)
            }
        }.apply { isDaemon = true; start() }
    }

    @Volatile private var homePkgCache: String? = null
    @Volatile private var homePkgCacheAt = 0L
    /** 桌面（HOME）包名：默认接管不钉桌面。解析失败不缓存、下次重试；
     *  成功值缓存 5 分钟，用户换默认桌面能感知（审查新风险6）。 */
    private fun isHomePkg(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        val cached = homePkgCache
        if (cached != null && System.currentTimeMillis() - homePkgCacheAt < 300_000) {
            return pkg == cached
        }
        val resolved = runCatching {
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME)
            packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        }.getOrNull()
        if (!resolved.isNullOrEmpty()) {
            homePkgCache = resolved
            homePkgCacheAt = System.currentTimeMillis()
            return pkg == resolved
        }
        return cached != null && pkg == cached
    }

    /** 输入法包名带 30 秒缓存：窗口事件很密，别每次都去读系统设置。 */
    private fun imePkgCached(): String? {
        val now = System.currentTimeMillis()
        if (imeCache == null || now - imeCacheAt > 30_000) {
            imeCache = runCatching {
                Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')
            }.getOrNull()
            imeCacheAt = now
        }
        return imeCache
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 300
        }
        serviceInfo = info
        alive = true
        instance = this
        runCatching {
            registerReceiver(screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            })
        }
        // 覆盖安装后服务重连：恢复同一次开机内的 GPU 显示档（钉档在内核里没丢），
        // 并强制重建通知——旧版通知大图/缓存一律作废，不许去重挡住
        runCatching {
            val p = getSharedPreferences("note_state", MODE_PRIVATE)
            val boot = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
            if (boot >= 0 && p.getInt("boot", -2) == boot) {
                GpuControl.restoreMode(p.getString("gpuMode", null))
            }
        }
        noteAvatarCache.clear()
        lastNoteKey = null
        startNote("极调运行中", "等待应用切换…", force = true)
        // uperf 接管：服务启动是一个事件点——查活、指纹对账、该恢复的恢复（内部起线程）
        UperfGpu.primeDirectFlag(this)
        UperfGpu.reconcile(this, "startup")
        handler.removeCallbacks(monitorWatchdog)
        handler.postDelayed(monitorWatchdog, 5_000)
        // 服务被杀/覆盖安装后重连：前台还是那个游戏时不会再有窗口事件，
        // 旧版悬浮窗就此消失不回来（Issue #12：进程被信号杀、服务未运行、
        // 悬浮窗未创建）。v0.3.33 两路恢复：①保存的最后应用放宽到
        // 30 分钟、手动监测模式不要求配 GPU 档；②root 查当前前台包
        // 实物校正（dumpsys 一次性，不轮询）。真实窗口事件随时校正。
        runCatching {
            val p = getSharedPreferences("note_state", MODE_PRIVATE)
            val savedPkg = p.getString("last_pkg", null)
            val savedAt = p.getLong("last_pkg_at", 0L)
            val cfg = SchedStore.load(this)
            if (savedPkg != null && savedPkg != packageName &&
                System.currentTimeMillis() - savedAt < 1_800_000 &&
                (!cfg.monitorAuto || SchedStore.gpuManaged(cfg, savedPkg) ||
                    System.currentTimeMillis() - savedAt < 600_000)
            ) {
                lastPkg = savedPkg
                handler.postDelayed({ if (!screenIsOff) applyFor(savedPkg) }, 800)
            }
        }
        correctForeground()
    }

    private val fgCheckRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** root 查实物前台校正（一次性 dumpsys，不轮询常驻）：服务重连
     *  与看门狗误判桌面时调用。查到真前台≠认的前台就按切应用走，
     *  FPS 探针切包清停探、GPU 默认接管一并恢复。 */
    private fun correctForeground() {
        if (!fgCheckRunning.compareAndSet(false, true)) return
        Thread {
            try {
                val fg = runCatching {
                    val out = RootShell.suOut(
                        "dumpsys activity activities | grep -m1 -E 'topResumedActivity|mResumedActivity'",
                        tag = "查活", droppable = true
                    ) ?: return@runCatching null
                    Regex("""([a-zA-Z][\w.]*)/[\w.$]+""").find(out)?.groupValues?.getOrNull(1)
                }.getOrNull()
                if (fg != null && fg != packageName && fg != "com.android.systemui" &&
                    fg != "android" && fg != imePkgCached()
                ) {
                    handler.post {
                        if (!screenIsOff && fg != lastPkg) {
                            lastPkg = fg
                            runCatching {
                                getSharedPreferences("note_state", MODE_PRIVATE).edit()
                                    .putString("last_pkg", fg)
                                    .putLong("last_pkg_at", System.currentTimeMillis()).apply()
                            }
                            applyFor(fg)
                        } else if (!screenIsOff) {
                            applyMonitor()
                        }
                    }
                }
            } finally {
                fgCheckRunning.set(false)
            }
        }.apply { isDaemon = true; name = "jitiao-fg-check"; start() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // 输入法、系统界面、自己：临时窗口，不算切应用，也不许覆盖 lastPkg——
        // 旧版覆盖后回游戏要靠新事件重判，事件丢了悬浮窗就再不回来。
        // v0.3.41：android/权限控制器同理（Issue #19 前台在
        // android/桌面/游戏间跳，每跳全套 CPU 写档＋GPU 钉放＋热顶恢复，
        // 一分钟钉放三轮，LMK Supercritical 下放大成卡得飞起）。
        if (pkg == imePkgCached() || pkg == "com.android.systemui" || pkg == packageName ||
            pkg == "android" || pkg == "com.android.permissioncontroller" ||
            pkg == "com.google.android.permissioncontroller") return
        if (pkg == lastPkg) {
            // 同包窗口事件（游戏内切 Activity/弹窗/闪退重启）：切档不用重做，
            // 但悬浮窗可能已被系统摘掉，节流重判一次给它自愈机会。
            val now = System.currentTimeMillis()
            if (now - lastMonitorReevalAt > 10_000) {
                lastMonitorReevalAt = now
                applyMonitor()
            }
            return
        }
        lastPkg = pkg
        // v0.3.33：last_pkg 即时落盘（同包事件已在上面去重，只在真切
        // 应用时写一次）。旧版节流 10 秒，刚进游戏就被杀恢复点还是旧的。
        val nowMs = System.currentTimeMillis()
        runCatching {
            getSharedPreferences("note_state", MODE_PRIVATE).edit()
                .putString("last_pkg", pkg)
                .putLong("last_pkg_at", nowMs).apply()
        }
        pending?.let { handler.removeCallbacks(it) }
        val r = Runnable { applyFor(pkg) }
        pending = r
        handler.postDelayed(r, 800)
    }

    // v0.3.29：CPU 写档同样单工作线程＋最新优先＋失败熔断。
    // 此前每次切应用起一个线程排队、写败清 lastPkg 诱发重试，
    // 与 GPU 切档队列叠加成 su 风暴（888 机卡死链）。
    private data class WriteReq(
        val mode: String, val tag: String, val label: String?,
        val enqueuedAt: Long = System.currentTimeMillis()
    )
    private val pendingWrite = java.util.concurrent.atomic.AtomicReference<WriteReq?>(null)
    private val writeWorkerRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var writeFailStreak = 0
    @Volatile private var writeCooldownUntil = 0L
    @Volatile private var cooldownLogged = false

    /**
     * 写档：先按实物识别现解接管对象再分发——识别不出恰好一家
     * 在跑就不写任何一家的配置（不接管）；root 优先，失败直写兜底；
     * 写成才记 lastMode。连续写败 3 次熔断 60 秒，不反复重试刷 su。
     * label 非空时，判定结果回主线程校正最近事件/通知（与写档同口径，
     * 不再拿过期识别缓存显示「仅 GPU」而实际 uperf 在跑）。
     */
    private fun writeModeAsync(mode: String, tag: String, label: String? = null) {
        pendingWrite.set(WriteReq(mode, tag, label))
        if (!writeWorkerRunning.compareAndSet(false, true)) return
        Thread {
            try {
                while (true) {
                    val r = pendingWrite.getAndSet(null) ?: break
                    processWrite(r)
                }
            } finally {
                writeWorkerRunning.set(false)
                pendingWrite.get()?.let { writeModeAsync(it.mode, it.tag, it.label) }
            }
        }.start()
    }

    /** 识别口径校正显示：写档线程判定完，回主线程改最近事件与通知。 */
    private fun postNoteCorrection(label: String?, mode: String, hasSched: Boolean) {
        if (label == null) return
        handler.post {
            if (screenIsOff && label != "关屏") return@post
            lastEvent = if (hasSched) label + " · " + (SchedStore.MODE_LABELS[mode] ?: mode)
                else "$label · 仅 GPU（无调度）"
            startNote(
                "极调运行中",
                BackendId.noteCurrentText(label, SchedStore.MODE_LABELS[mode] ?: mode, hasSched)
            )
        }
    }

    /** v0.3.30 诊断：CPU 写档队列深度与熔断状态。 */
    fun diagQueue(): String =
        "CPU写档队列：待办=${if (pendingWrite.get() != null) 1 else 0} 工作线程=${writeWorkerRunning.get()} " +
            "写败连击=$writeFailStreak 熔断剩余=${maxOf(0L, writeCooldownUntil - System.currentTimeMillis()) / 1000}秒 lastMode=${lastMode ?: "-"}"

    private fun processWrite(req: WriteReq) {
        val (mode, tag, label) = req
        // v0.3.41 同档去重（Issue #19：02:46:24 uperf performance
        // 同一秒连写两次）：进程重启后 lastMode=null，前台连跳时
        // 多个同档请求在首写完成前排队，旧版挨个完整执行（识别+
        // su 写档+uperf 重载 preset）。实物档被外部改掉时
        // applyFor 核对路会先清 lastMode 再下令，不受此去重影响。
        if (mode == lastMode) return
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        // 过期写档丢弃（排队>15秒=系统正忙），下次切应用按期望档重判
        if (System.currentTimeMillis() - req.enqueuedAt > 15_000) {
            runCatching {
                File(filesDir, "switch.log").appendText(
                    "[$ts] JITIAO: $tag -> $mode 写档请求排队过期丢弃\n"
                )
            }
            return
        }
        // su 熔断中 CPU 写档也停手，不识别不写，下次切应用自然重试
        if (RootShell.suCoolingDown()) {
            if (!cooldownLogged) {
                cooldownLogged = true
                runCatching {
                    File(filesDir, "switch.log").appendText(
                        "[$ts] JITIAO: su 熔断中（${RootShell.suCooldownReason}），CPU 写档停手等系统恢复\n"
                    )
                }
            }
            return
        }
        if (System.currentTimeMillis() < writeCooldownUntil) {
            if (!cooldownLogged) {
                cooldownLogged = true
                runCatching {
                    File(filesDir, "switch.log").appendText(
                        "[$ts] JITIAO: 写档连续失败，熔断 60 秒不重试（GPU 照常）\n"
                    )
                }
            }
            return
        }
        val kind = Recognition.kindForAction(this)
        if (kind == null) {
            // 没认出调度：跳过 CPU 写档（GPU 照常），只记一次，不清 lastPkg 反复重试
            if (!noSchedLogged) {
                noSchedLogged = true
                runCatching {
                    File(filesDir, "switch.log").appendText(
                        "[$ts] JITIAO: 没认出调度，跳过 CPU 写档（仅 GPU 在干活）\n"
                    )
                }
            }
            postNoteCorrection(label, mode, false)
            return
        }
        noSchedLogged = false
        postNoteCorrection(label, mode, true)
        val ok = when (kind) {
            Backends.Kind.UPERF -> {
                val viaRoot = RootShell.hasRoot() && RootShell.writeModeUperf(mode, tag, ts)
                viaRoot || runCatching {
                    File(Backends.UPERF_FILE).writeText(mode)
                    true
                }.getOrDefault(false)
            }
            Backends.Kind.CTS -> {
                // 切档文件认实物：MW 系 config.txt，LittleYouran 二改 mode.txt
                val modePath = Recognition.current?.csModePath
                    ?: (Backends.CTS_DIR + "/config.txt")
                val viaRoot = RootShell.hasRoot() &&
                    RootShell.writeMode(mode, tag, ts, modePath)
                viaRoot || runCatching {
                    val dir = File(Backends.CTS_DIR)
                    dir.mkdirs()
                    File(modePath).apply { parentFile?.mkdirs() }.writeText(mode)
                    File(dir, "log.txt").appendText("[$ts] JITIAO: $tag -> $mode\n")
                    true
                }.getOrDefault(false)
            }
        }
        // 极调自己的切档日志（filesDir）：YC-only 机器上 CTS 目录不存在/读不到，
        // 只写那边日志页永远空。成功失败都记，日志页读这份。
        runCatching {
            val backend = when (kind) {
                Backends.Kind.UPERF -> " (uperf)"
                Backends.Kind.CTS -> " (CTS)"
            }
            File(filesDir, "switch.log").appendText(
                "[$ts] JITIAO: $tag -> $mode$backend" + if (ok) "\n" else " 写档失败\n"
            )
        }
        if (ok) {
            lastMode = mode
            writeFailStreak = 0
            cooldownLogged = false
        } else {
            writeFailStreak++
            if (writeFailStreak >= 2) {
                writeCooldownUntil = System.currentTimeMillis() + 120_000
                writeFailStreak = 0
            }
            // uperf 写档失败是守护的事件点：查一次活（内部单飞＋冷却）
            if (kind == Backends.Kind.UPERF) UperfGpu.onModeWriteFailed(this)
        }
    }

    /** 关屏：切省电档（写档自动走当前后端）；关屏期间前台切档让路。 */
    private fun onScreenOff() {
        screenIsOff = true
        GameMonitor.hideAll()
        GpuControl.stopAuto("screen_off")
        pending?.let { handler.removeCallbacks(it) }
        val cfg = SchedStore.load(this)
        // v0.3.36：关屏无论开关如何先放手 GPU，不留钉档+巡检空转
        if (!cfg.enabled || !cfg.gpuEnabled || !cfg.screenOff) {
            GpuControl.apply(null, "screen_off", this)
            if (!cfg.enabled || !cfg.screenOff) return
        }
        if (lastMode != "powersave") writeModeAsync("powersave", "screen_off", "关屏")
        if (cfg.gpuEnabled) GpuControl.apply("floor", "screen_off", this)
        val hasSched = Recognition.current?.activeKind() != null
        lastEvent = if (hasSched) "关屏 · 省电" else "关屏 · 仅 GPU（无调度）"
        startNote("极调运行中", BackendId.noteCurrentText("关屏", "省电", hasSched), cfg)
    }

    /** 亮屏：按最后停留的应用重新切档（解锁后的窗口事件会再校正一次）。 */
    private fun onScreenOn() {
        screenIsOff = false
        val pkg = lastPkg ?: return
        lastMode = null
        applyFor(pkg)
    }

    private fun applyFor(pkg: String) {
        lastForegroundAt = System.currentTimeMillis()
        // 配置只 load 一次，监测窗与切档共用（原两次读 prefs+JSON 解析）
        val cfg = SchedStore.load(this)
        // 游戏监测窗：每次前台变化都重新判定（关屏/回桌面/进游戏都走这里）
        GameMonitor.evaluate(this, pkg, cfg, screenIsOff)
        if (screenIsOff) return
        // uperf 接管对账（交接检查不节流，其余 30 秒节流；总开关关时它负责恢复原值放手）
        UperfGpu.reconcile(this, "apply")
        if (!cfg.enabled) {
            GpuControl.stopAuto("off")
            GpuControl.apply(null, "off", this)
            return
        }
        val mode = cfg.rules[pkg] ?: cfg.def
        val label = labelCache.get(pkg) ?: runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg).also { labelCache.put(pkg, it) }
        val hasSched = Recognition.current?.activeKind() != null
        lastEvent = if (hasSched) label + " · " + (SchedStore.MODE_LABELS[mode] ?: mode)
            else "$label · 仅 GPU（无调度）"
        // GPU 钉档（v0.3.39 默认接管）：手动 GPU 规则=覆盖档直钉；
        // 显式不管/桌面/极播前台/总开关关=放手；其余前台应用一律
        // 占用率自动接管，不等配规则（调度带 GPU 时钉档层避让）。
        when {
            !cfg.gpuEnabled -> { GpuControl.stopAuto("gpu_off"); GpuControl.apply(null, "gpu_off", this) }
            pkg == "com.haodaer.cinema" || isHomePkg(pkg) -> {
                GpuControl.stopAuto(pkg); GpuControl.apply(null, pkg, this)
            }
            cfg.gpuRules.containsKey(pkg) -> {
                GpuControl.stopAuto("manual_override")
                GpuControl.apply(SchedStore.effectiveGpuMode(cfg, pkg), pkg, this)
            }
            // v0.3.50：配过 CPU 规则=游戏待遇（最低保底 40%）；游戏包名表
            // 还没落地（先不加），手动 GPU 规则走上面覆盖分支不进自动。
            else -> GpuControl.startAuto(pkg, this, cfg.rules.containsKey(pkg))
        }
        if (mode == lastMode) {
            // 去重前核实物当前档：uperf 自带分应用/外部改档后实物可能已不在 lastMode，
            // 只信记忆会漏写回落、日志也空。读不到=无据，按旧行为去重。
            val nowMs = System.currentTimeMillis()
            // v0.3.34：实物档核对节流 30→120 秒，减负中不核（事件 su 也省）
            if (nowMs - lastActualCheckAt < 120_000 || RootShell.suCoolingDown() ||
                RootShell.shedding()) {
                startNote("极调运行中", BackendId.noteCurrentText(label, SchedStore.MODE_LABELS[mode] ?: mode, hasSched), cfg)
                return
            }
            lastActualCheckAt = nowMs
            val actual = Thread {
                val kind = Recognition.kindForAction(this)
                val path = when (kind) {
                    Backends.Kind.UPERF -> Backends.UPERF_FILE
                    Backends.Kind.CTS -> Recognition.current?.csModePath
                        ?: (Backends.CTS_DIR + "/config.txt")
                    null -> null
                }
                val cur = path?.let {
                    RootShell.suOut("cat $it")?.trim()
                        ?: runCatching { File(it).readText().trim() }.getOrNull()
                }
                if (cur != null && cur in SchedStore.MODES && cur != mode) {
                    lastMode = null
                    writeModeAsync(mode, pkg, label)
                }
            }
            actual.start()
            startNote("极调运行中", BackendId.noteCurrentText(label, SchedStore.MODE_LABELS[mode] ?: mode, hasSched), cfg)
            return
        }
        // 写败不清除 lastPkg 诱发重试：熔断＋下次切应用自然重试（v0.3.29）
        writeModeAsync(mode, pkg, label)
        startNote("极调运行中", BackendId.noteCurrentText(label, SchedStore.MODE_LABELS[mode] ?: mode, hasSched), cfg)
    }

    private fun startNote(title: String, text: String, cfg: SchedStore.Config? = null, force: Boolean = false) {
        val nm = getSystemService(NotificationManager::class.java)
        lastNoteTitle = title
        lastNoteText = text
        // 通知栏显示开关（默认开）：关掉后前台服务通知降为最低重要性
        // 静默渠道，折进不重要通知、不占通知栏显眼位置，调度照常跑。
        // 安卓要求前台服务必须挂一条通知，没法彻底没有，这是最不打扰形态。
        val show = (cfg ?: SchedStore.load(this)).showNote
        val theme = JitiaoThemes.byId(JitiaoThemes.loadId(this))
        // 标题/正文/主题/显示开关/GPU档/版本号都没变就不重建通知（切应用同档位高频命中）；
        // 版本号进 key：覆盖安装换了 Q 版图，旧通知必须重建，不许被去重挡住
        val gpuMode = GpuControl.currentMode
        @Suppress("DEPRECATION")
        val versionCode = runCatching { packageManager.getPackageInfo(packageName, 0).versionCode }.getOrDefault(0)
        val noteKey = "$title|$text|${theme.id}|$show|$gpuMode|$versionCode"
        if (!force && noteKey == lastNoteKey) return
        lastNoteKey = noteKey
        // 记下显示档+开机计数，供覆盖安装后服务重连恢复（同一次开机才算数）
        runCatching {
            val boot = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
            getSharedPreferences("note_state", MODE_PRIVATE).edit()
                .putString("gpuMode", gpuMode).putInt("boot", boot).apply()
        }
        val channel = if (show) CHANNEL else QUIET_CHANNEL
        runCatching {
            // v0.3.15 换新渠道并删旧渠道：迫使系统重新认通知小图标，
            // 治 HyperOS 缓存旧图标（桌面已换、通知仍旧图）。只删一次。
            if (!oldChannelDeleted) {
                oldChannelDeleted = true
                runCatching { nm.deleteNotificationChannel(OLD_CHANNEL) }
            }
            if (show && nm.getNotificationChannel(CHANNEL) == null) {
                // 渠道重要性用默认档：低重要性会被 HyperOS 折进「不重要通知」，用户根本看不见
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "极调运行状态", NotificationManager.IMPORTANCE_DEFAULT))
            }
            if (!show && nm.getNotificationChannel(QUIET_CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(QUIET_CHANNEL, "极调运行状态（静默）", NotificationManager.IMPORTANCE_MIN).apply {
                    setShowBadge(false)
                })
            }
        }
        // 大图=当前 GPU 档 Q 版小极（切档当场换），按图缓存不重复解码；
        // 静默开关关时不带大图，逻辑不变
        val chibiRes = GpuChibi.res(gpuMode)
        val cacheKey = "$gpuMode|$versionCode|$chibiRes"
        val largeIcon = if (show) noteAvatarCache[cacheKey] ?: runCatching {
            android.graphics.BitmapFactory.decodeResource(resources, chibiRes)
        }.getOrNull()?.also { noteAvatarCache[cacheKey] = it } else null
        val n = runCatching {
            Notification.Builder(this, channel)
                .setContentTitle(title)
                .setContentText(text)
                // 小图标是白色单色扳手剪影，setColor 按主题染色（彩色填充会被 HyperOS 换成应用图标）；大图标是当前 GPU 档 Q 版小极。
                .setSmallIcon(theme.statIconRes)
                .setColor(JitiaoThemes.accentColorArgb(this))
                .apply { if (largeIcon != null) setLargeIcon(largeIcon) }
                .setOngoing(true)
                .setShowWhen(show)
                .build()
        }.getOrNull() ?: return
        // 安卓 14 起前台服务要带类型声明；带不上就回落普通通知
        val fg = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(1, n)
            }
            true
        }.getOrDefault(false)
        if (!fg) runCatching { nm.notify(1, n) }
    }

    override fun onInterrupt() {}

    // v0.3.41 内存压力减负（Issue #19：LMK Supercritical 连环
    // 杀进程时极调还在周期 fork su/dumpsys 添乱）：系统报内存
    // 紧张（RUNNING_CRITICAL 以上）就进减负态 60 秒——周期 root
    // 活动全停、巡检放手钉档、FPS 探针停探，等压力过去再接回。
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL && !RootShell.shedding()) {
            RootShell.enterShed("内存压力(level=$level)", 60)
            runCatching {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                    .format(Date())
                File(filesDir, "switch.log").appendText(
                    "[$ts] JITIAO: 内存压力 level=$level，进减负态60秒停周期检测\n"
                )
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        alive = false
        return super.onUnbind(intent)
    }

    /** 监测窗状态行：当前 CPU 档 · GPU 档 · 后端（极调自己的状态，只读拼装）。 */
    fun monitorLine(cfg: SchedStore.Config): String {
        val pkg = lastPkg ?: ""
        val cpu = lastMode ?: cfg.rules[pkg] ?: cfg.def
        val gpu = SchedStore.effectiveGpuMode(cfg, pkg)
        val bk = Recognition.current?.activeKind()?.let { Backends.label(it) } ?: "未接管"
        val gpuText = when {
            gpu != null -> SchedStore.GPU_LABELS[gpu] ?: gpu
            !cfg.gpuEnabled || cfg.gpuRules[pkg] == "off" || isHomePkg(pkg) -> "不管"
            else -> GpuControl.autoLine()
        }
        return (SchedStore.MODE_LABELS[cpu] ?: cpu) + " · GPU " + gpuText + " · " + bk
    }

    /** 诊断用：最后停留的前台包名（闪退记录按它查）。 */
    fun diagLastPkg(): String? = lastPkg

    /** 设置页改了监测开关时立刻重判一次，不等下一次切应用。 */
    private fun applyMonitor() {
        val pkg = lastPkg ?: return
        GameMonitor.evaluate(this, pkg, SchedStore.load(this), screenIsOff)
    }

    override fun onDestroy() {
        alive = false
        if (instance === this) instance = null
        handler.removeCallbacks(monitorWatchdog)
        GameMonitor.stop()
        pending?.let { handler.removeCallbacks(it) }
        runCatching { unregisterReceiver(screenReceiver) }
        GpuControl.stopAuto("exit")
        GpuControl.apply(null, "exit", this)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "jitiao_status_v3"
        private const val OLD_CHANNEL = "jitiao_status_v2"
        private const val QUIET_CHANNEL = "jitiao_status_quiet"

        /** 存活报到：服务连上置 true、断开或销毁置 false；UI 同进程直读，不再拿设置开关冒充存活。 */
        @Volatile
        var alive: Boolean = false

        /** 最近一次切档（给状态行显示「运行中 · 应用 · 档位」）。 */
        @Volatile
        var lastEvent: String = ""

        /** 本进程的服务实例（设置页改监测开关时直达重判，同进程）。 */
        @Volatile
        var instance: SchedService? = null

        fun reevaluateMonitor() {
            instance?.applyMonitor()
        }

        /** 切主题后刷新已发出的常驻通知，图标颜色/大图立刻跟随新主题。 */
        fun refreshNote() {
            // 切主题（主线程）与 GPU 切档（钉档线程）都会叫它，统一回主线程刷
            instance?.let { svc -> svc.handler.post { svc.startNote(svc.lastNoteTitle, svc.lastNoteText) } }
        }
    }
}

/**
 * 导出日志（v0.3.26，用户要求）：一键把判案要的东西拼成文本，
 * 用户发给助手读。只读采集，不写任何节点；不含配置内容、账号、
 * 设备序列号等敏感信息——只有识别证据、判定原因、开关状态与切档日志。
 */
object DiagExport {
    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF(自己退出)"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED(被信号杀)"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY(低内存被杀)"
        ApplicationExitInfo.REASON_CRASH -> "CRASH(崩溃)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE(native崩溃)"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE(资源超限被杀)"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "reason=$reason"
    }

    fun build(ctx: Context): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val ver = runCatching {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode
            else @Suppress("DEPRECATION") pi.versionCode.toLong()
            "${pi.versionName} (code $code)"
        }.getOrDefault("?")
        val cfg = SchedStore.load(ctx)
        // su 熔断中导出：用缓存识别、跳过 dumpsys/logcat/普查等重 su，
        // 导出本身不许再压垮系统（Issue #10 普查 su 无输出实证）
        val heavyOk = RootShell.hasRoot() && !RootShell.suCoolingDown() && !RootShell.shedding()
        val rec = if (!heavyOk && Recognition.current != null) Recognition.current!!
            else Recognition.recognize(ctx)
        val sb = StringBuilder()
        sb.appendLine("极调导出日志")
        sb.appendLine("时间：$ts")
        sb.appendLine("极调版本：$ver")
        sb.appendLine(
            "机型：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}" +
                "，Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})" +
                "，SoC：${if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else android.os.Build.HARDWARE}"
        )
        sb.appendLine("root：${if (RootShell.hasRoot()) "已授权" else "未授权"}")
        sb.appendLine()
        sb.appendLine("== 开关与规则 ==")
        sb.appendLine(
            "自动调度=${cfg.enabled}，GPU调度=${cfg.gpuEnabled}，关屏切省电=${cfg.screenOff}，" +
                "监测窗=${cfg.monitor}（不透明度${cfg.monitorAlpha}%），通知显示=${cfg.showNote}，回落档=${cfg.def}"
        )
        sb.appendLine("应用规则 ${cfg.rules.size} 条，GPU 规则 ${cfg.gpuRules.size} 条（只报条数）")
        sb.appendLine("服务运行中=${SchedService.alive}，最近事件=${SchedService.lastEvent.ifEmpty { "-" }}")
        sb.appendLine()
        sb.appendLine("== 调度识别 ==")
        sb.appendLine("结论：${BackendId.verdictText(rec)}（verdict=${rec.verdict}，readable=${rec.readable}）")
        sb.appendLine("CS 状态=${rec.cs}，uperf 状态=${rec.uperf}")
        (BackendId.evidenceLines("CS", rec.csEvidence) +
            BackendId.evidenceLines("uperf", rec.uperfEvidence)).forEach { sb.appendLine(it) }
        if (rec.detail.isNotEmpty()) sb.appendLine(rec.detail)
        GpuYieldState.hint?.let { sb.appendLine("GPU 避让提示：$it") }
        if (rec.verdict == BackendId.Verdict.UPERF_RUNNING) {
            val us = runCatching { UperfGpu.uiStatus(ctx) }.getOrNull()
            if (us != null) {
                sb.appendLine("uperf 进程=${if (us.alive) "运行中" else "没在跑"}，当前档=${us.mode ?: "读不到"}")
                sb.appendLine("GPU 接管（uperf）：${us.takeover}")
                if (us.lastAction.isNotEmpty()) sb.appendLine("最近动作：${us.lastAction}")
                if (us.logTail.isNotEmpty()) {
                    sb.appendLine("uperf 日志尾巴：")
                    sb.appendLine(us.logTail)
                }
            }
        }
        sb.appendLine()
        sb.appendLine("== 诊断（v0.3.34，只读采集）==")
        sb.appendLine("su统计：共${RootShell.suCount}次 近一分钟${RootShell.suLastMinute()}次 最近${RootShell.suLastMs}ms 最慢${RootShell.suMaxMs}ms 疑似超时${RootShell.suTimeouts}次 慢失败连击=${RootShell.suFailStreak} 过慢=${RootShell.suSlowCount}次 su排队最久=${RootShell.suQueueMaxMs}ms")
        sb.appendLine("su熔断：剩余${RootShell.suCooldownRemainSec()}秒 原因=${RootShell.suCooldownReason.ifEmpty { "-" }} 累计=${RootShell.suCooldownCount}次")
        sb.appendLine(RootShell.shedDiag())
        sb.appendLine(RootShell.suTagDiag())
        SchedService.instance?.let { sb.appendLine(it.diagQueue()) }
        sb.appendLine(GameMonitor.diag())
        // 最近闪退/进程死亡（v0.3.31，只读）：极调自己的退出记录走系统 API；
        // 最后停留应用（多半是游戏）的走 root dumpsys exit-info；再扫一段
        // logcat 崩溃行。三处都读不到就明说，不编。
        sb.appendLine("-- 最近闪退/进程死亡（只读）--")
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val own = runCatching {
                val am = ctx.getSystemService(ActivityManager::class.java)
                am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5)
            }.getOrNull()
            if (own.isNullOrEmpty()) sb.appendLine("极调自身退出记录：无（或系统没留）")
            else own.forEach { e ->
                val t = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(e.timestamp))
                sb.appendLine("极调自身退出 $t 原因=${exitReasonName(e.reason)} status=${e.status} 重要性=${e.importance} ${e.description?.take(100) ?: ""}")
            }
        } else sb.appendLine("极调自身退出记录：系统版本太低无此 API")
        if (!heavyOk && RootShell.hasRoot()) {
            sb.appendLine("（su 熔断/减负态中，跳过 dumpsys/logcat/节点普查等重采集）")
        }
        if (heavyOk) {
            val lastPkg = SchedService.instance?.diagLastPkg()
            if (lastPkg != null && lastPkg != ctx.packageName &&
                lastPkg.matches(Regex("[A-Za-z0-9_.]+"))
            ) {
                val info = RootShell.suOut("dumpsys activity exit-info $lastPkg 2>/dev/null | head -n 60", 10)
                sb.appendLine("最后停留应用退出记录（$lastPkg）：")
                sb.appendLine(info?.trim()?.take(3000)?.ifEmpty { "（无输出）" } ?: "（读不到）")
            }
            val crash = RootShell.suOut(
                "logcat -d -v time 2>/dev/null | grep -aE 'FATAL EXCEPTION|has died|lowmemorykiller|am_kill|SIGSEGV|SIGABRT|Process .* died' | tail -n 25",
                15
            )
            sb.appendLine("logcat 崩溃/死亡行（最近 25 条）：")
            sb.appendLine(crash?.trim()?.take(3000)?.ifEmpty { "（无）" } ?: "（读不到）")
        }
        runCatching { GpuControl.diagLines(ctx) }.getOrDefault(emptyList()).forEach { sb.appendLine(it) }
        if (heavyOk) {
            // GPU 节点全普查（只读）：高通 kgsl 全套＋天玑 gpufreqv2/老 gpufreq/GED，
            // 存在的都读，值截断防刷屏。谁在改节点、热限频到几级，一份日志定案。
            val census = RootShell.suOut(
                "for f in " +
                    "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage /sys/class/kgsl/kgsl-3d0/gpuclk " +
                    "/sys/class/kgsl/kgsl-3d0/max_gpuclk /sys/class/kgsl/kgsl-3d0/min_pwrlevel " +
                    "/sys/class/kgsl/kgsl-3d0/max_pwrlevel /sys/class/kgsl/kgsl-3d0/default_pwrlevel " +
                    "/sys/class/kgsl/kgsl-3d0/num_pwrlevels /sys/class/kgsl/kgsl-3d0/thermal_pwrlevel " +
                    "/sys/class/kgsl/kgsl-3d0/throttling /sys/class/kgsl/kgsl-3d0/force_no_nap " +
                    "/sys/class/kgsl/kgsl-3d0/force_clk_on /sys/class/kgsl/kgsl-3d0/force_rail_on " +
                    "/sys/class/kgsl/kgsl-3d0/force_bus_on /sys/class/kgsl/kgsl-3d0/idle_timer " +
                    "/sys/class/kgsl/kgsl-3d0/devfreq/min_freq /sys/class/kgsl/kgsl-3d0/devfreq/max_freq " +
                    "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq /sys/class/kgsl/kgsl-3d0/devfreq/governor " +
                    "/sys/class/kgsl/kgsl-3d0/devfreq/available_frequencies " +
                    "/sys/class/devfreq/*kgsl*/min_freq /sys/class/devfreq/*kgsl*/max_freq " +
                    "/sys/class/devfreq/*kgsl*/cur_freq /sys/class/devfreq/*kgsl*/governor " +
                    "/sys/class/devfreq/*mali*/min_freq /sys/class/devfreq/*mali*/max_freq " +
                    "/sys/class/devfreq/*mali*/cur_freq /sys/class/devfreq/*mali*/governor " +
                    "/proc/gpufreqv2/fix_target_opp_index /proc/gpufreqv2/gpu_working_opp_table " +
                    "/proc/gpufreq/gpufreq_opp_freq /proc/gpufreq/gpufreq_opp_table " +
                    "/sys/kernel/ged/hal/custom_upbound_gpu_freq /sys/kernel/ged/hal/custom_boost_gpu_freq " +
                    "/sys/kernel/ged/hal/total_gpu_freq_level_count; do " +
                    "if [ -f \"\$f\" ]; then printf '%s=' \"\$f\"; head -c 300 \"\$f\" 2>/dev/null | tr '\\n' ' '; echo; fi; done; " +
                    "for d in /sys/class/thermal/thermal_zone*; do t=\$(cat \$d/type 2>/dev/null); " +
                    "case \$t in *gpu*|*GPU*|*cpu*|*CPU*|*soc*|*SoC*) echo \"thermal \$t=\$(cat \$d/temp 2>/dev/null)\";; esac; done",
                10
            )
            sb.appendLine("-- GPU节点普查（只读）--")
            sb.appendLine(census?.trim()?.ifEmpty { "（读不到）" } ?: "（su 无输出）")
        }
        sb.appendLine()
        sb.appendLine("== 切档日志（最近 100 条）==")
        val ctsLog = if (RootShell.hasRoot()) {
            RootShell.suOut("tail -n 300 /storage/emulated/0/Android/MW_CpuSpeedController/log.txt") ?: ""
        } else {
            runCatching {
                File("/storage/emulated/0/Android/MW_CpuSpeedController/log.txt")
                    .readLines().takeLast(300).joinToString("\n")
            }.getOrDefault("")
        }
        val own = runCatching { File(ctx.filesDir, "switch.log").readLines() }.getOrDefault(emptyList())
        val lines = (ctsLog.lines() + own).filter { it.contains("JITIAO:") }
            .distinct().sorted().takeLast(100)
        if (lines.isEmpty()) sb.appendLine("（还没有切档记录）")
        else lines.forEach { sb.appendLine(it) }
        return sb.toString()
    }
}

/**
 * 一键反馈（v0.3.27，用户要求照极清那套）：用户写一句话，附导出日志
 * （包名打码版），经中继 Worker 发到极调仓（xiyanwanjiaa/jitiao）Issues，
 * 一个 APP 对应一个反馈渠道。预览与发送共用 buildPayload 组装、逐字一致，用户亲手
 * 点发送才联网（极调首次联网，只此一处）。限制在 Worker 侧：限流、
 * 大小上限、字段白名单、全局熔断。
 */
object Feedback {
    private const val RELAY_URL = "https://jiqing-feedback.1210614916.workers.dev/feedback"
    private const val APP_MARKER = "jitiao-feedback-v1"
    private const val BODY_MAX = 19000 // Worker 正文上限 20000，留余量

    data class Payload(val title: String, val body: String, val version: String)

    /** 切档日志里的前台包名打码：公开仓不暴露应用使用痕迹，只留时间与档位。 */
    fun maskPackages(text: String): String =
        text.replace(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*){1,}"), "***")

    fun buildPayload(ctx: Context, note: String): Payload {
        val version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }
            .getOrNull() ?: "?"
        val cleanNote = note.trim().replace("@", "@\u200b")
        val title = (cleanNote.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: "极调 v$version 反馈").take(100)
        val log = maskPackages(DiagExport.build(ctx))
        val head = buildString {
            if (cleanNote.isNotEmpty()) { appendLine(cleanNote); appendLine() }
            appendLine("- 极调版本：v$version")
            appendLine()
            appendLine("```")
        }
        val tail = "\n```"
        val room = BODY_MAX - head.length - tail.length
        val body = head + (if (log.length > room) log.take(room) + "\n（日志太长，后段截断）" else log) + tail
        return Payload(title, body, version)
    }

    /** 同步发送（调用方放后台线程）。返回人话结果，成功带 Issue 编号。 */
    fun send(payload: Payload): String {
        val json = JSONObject()
            .put("app", APP_MARKER)
            .put("version", payload.version)
            .put("title", payload.title)
            .put("body", payload.body)
            .toString()
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = (java.net.URL(RELAY_URL).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20000
                readTimeout = 20000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val resp = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText() ?: ""
            }.getOrDefault("")
            val obj = runCatching { JSONObject(resp) }.getOrNull()
            if (code == 200 && obj?.optBoolean("ok") == true) {
                "反馈已发送（编号 #${obj.optInt("number")}），谢谢。"
            } else {
                obj?.optString("error")?.takeIf { it.isNotEmpty() } ?: "反馈没发出去，请稍后再试。"
            }
        } catch (e: Exception) {
            "连不上反馈中继，检查网络后再试。"
        } finally {
            conn?.disconnect()
        }
    }
}
