package com.haodaer.jitiao

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

// 小极七套主题（Themes.kt，与极播同槽位同色板）：壁纸只跟随主题，
// 没有自定义壁纸；字体恒定，UI 配色随所选主题走。
private val Accent: Color get() = UiTheme.accent
// 强调色底上的文字/滑块色：按相对亮度选黑白，保证对比 ≥4.5:1
//（纯黑套夜晚强调色是亮灰，旧白字压上去看不清，用户 2026-12-14 真机反馈）。
private fun onColor(bg: Color): Color {
    fun lin(c: Float) = if (c <= 0.03928f) c / 12.92f else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    val lum = 0.2126f * lin(bg.red) + 0.7152f * lin(bg.green) + 0.0722f * lin(bg.blue)
    return if (lum > 0.179f) Color.Black else Color.White
}
private val OnAccent: Color get() = onColor(Accent)
// 开关开态轨道：本套主题色全色填充（旧版 45% 透明灰蒙蒙，纯黑套开/关分不清）；
// 纯黑套夜晚用纯白轨道＋黑滑块，与关态深灰一眼分清。
private val SwitchOnTrack: Color get() = if (UiTheme.id == 6 && UiTheme.dark) Color.White else Accent
private val LocalPal = compositionLocalOf { JitiaoThemes.all[0].lightPal }
// 状态字要亮字高对比（用户规矩）：深色半透明卡上旧绿 2E9E4F 偏暗，提亮；
private val OkGreen: Color get() = if (UiTheme.dark) Color(0xFF7CFFB2) else Color(0xFF0A5527)
private val ErrRed: Color get() = if (UiTheme.dark) Color(0xFFF87171) else Color(0xFF9E1414)

/**
 * 识别结论（主页识别卡与设置页同口径）：一家在跑时先给主题色填充的
 * 「● 启用中」徽标＋大字结论，一眼知道谁在启用，不用读小字明细；
 * 没在跑/识别不了时大字转红、不给徽标。
 */
@Composable
private fun BackendVerdict(text: String, rec: BackendId.Result?, modifier: Modifier = Modifier) {
    val active = rec?.activeKind()
    Column(modifier) {
        if (active != null) {
            Box(
                Modifier.clip(RoundedCornerShape(999.dp)).background(Accent)
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(
                    "● 启用中 · " + Backends.label(active),
                    color = OnAccent, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold
                )
            }
        }
        Text(
            text,
            color = when {
                active != null -> OkGreen
                rec == null -> LocalPal.current.ink
                else -> ErrRed
            },
            fontSize = 23.sp, fontWeight = FontWeight.ExtraBold,
            modifier = Modifier.padding(top = if (active != null) 8.dp else 0.dp)
        )
    }
}
private data class FrostState(val img: ImageBitmap, val iw: Int, val ih: Int, val boxW: Int, val boxH: Int)
private val LocalFrost = compositionLocalOf<FrostState?> { null }

private fun blurBitmap8(src: android.graphics.Bitmap): android.graphics.Bitmap {
    if (android.os.Build.VERSION.SDK_INT < 31) return src
    return runCatching {
        val node = android.graphics.RenderNode("frost")
        node.setPosition(0, 0, src.width, src.height)
        val rc = node.beginRecording()
        rc.drawBitmap(src, 0f, 0f, null)
        node.endRecording()
        node.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(8f, 8f, android.graphics.Shader.TileMode.CLAMP))
        val out = android.graphics.Bitmap.createBitmap(src.width, src.height, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(out).drawRenderNode(node)
        node.discardDisplayList()
        out
    }.getOrElse { src }
}

@Composable
private fun Modifier.frostCard(radius: Dp): Modifier {
    val f = LocalFrost.current
    var pos by remember { mutableStateOf(Offset.Zero) }
    return this
        .onGloballyPositioned { pos = it.positionInWindow() }
        .drawBehind {
            if (f != null && f.boxW > 0 && f.boxH > 0) {
                val scale = kotlin.math.max(f.boxW.toFloat() / f.iw, f.boxH.toFloat() / f.ih)
                val dw = f.iw * scale
                val dh = f.ih * scale
                val ox = (f.boxW - dw) / 2f - pos.x
                val oy = (f.boxH - dh) / 2f - pos.y
                val r = radius.toPx()
                clipPath(Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(r, r))) }) {
                    drawImage(f.img, dstOffset = IntOffset(ox.toInt(), oy.toInt()), dstSize = IntSize(dw.toInt(), dh.toInt()))
                }
            }
        }
}

/**
 * 玻璃卡（DESIGN.md）：只叠一层。顶部 1px 高光边 + 带主题色的柔和阴影
 * （不用纯黑影），卡面不透明度白天 78% / 夜晚 80%，边框主题色 1dp。
 */
@Composable
private fun GlassCard(
    modifier: Modifier = Modifier,
    radius: Dp = 18.dp,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(radius)
    Card(
        modifier = modifier
            .shadow(
                elevation = if (radius >= 24.dp) 10.dp else 8.dp,
                shape = shape,
                ambientColor = Accent.copy(alpha = 0.35f),
                spotColor = Accent.copy(alpha = 0.45f)
            )
            .frostCard(radius)
            .drawWithContent {
                drawContent()
                val inset = radius.toPx() * 0.7f
                val y = 1.dp.toPx()
                drawLine(
                    color = Color.White.copy(alpha = if (UiTheme.dark) 0.55f else 0.80f),
                    start = Offset(inset, y),
                    end = Offset(size.width - inset, y),
                    strokeWidth = 1.dp.toPx()
                )
            },
        shape = shape,
        border = BorderStroke(1.dp, LocalPal.current.border),
        colors = CardDefaults.cardColors(containerColor = LocalPal.current.glass)
    ) {
        Column(Modifier.padding(padding), content = content)
    }
}

private val PhotoShadowDark = Shadow(Color.Black.copy(alpha = 0.55f), Offset(0f, 1.5f), 6f)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 全屏设计：背景图铺满整屏，内容避开状态栏/导航栏
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        // 更新渠道：启动静默查一次发布页，真有新版只在设置关于区
        // 提一行（不弹窗不自动下载，失败无痕，见 UpdateCheck）。
        UpdateCheck.checkAtStartup(this)
        setContent { MainScreen() }
    }
}

/** 所有文件访问：isExternalStorageManager 是 API 30 才有的，中兴安卓 10 上直调启动即崩（v0.3.51 修）。老系统无此概念，按未授权报。 */
private fun hasAllFilesAccess(): Boolean =
    android.os.Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

private fun isA11yEnabled(ctx: Context): Boolean {
    val am = ctx.getSystemService(AccessibilityManager::class.java) ?: return false
    return runCatching {
        am.getEnabledAccessibilityServiceList(-1).any { // -1 = FEEDBACK_ALL（公开桩里没这个常量）
            it.resolveInfo.serviceInfo.packageName == ctx.packageName
        }
    }.getOrDefault(false)
}

private data class AppItem(val pkg: String, val label: String)

private val iconCache = android.util.LruCache<String, android.graphics.Bitmap>(64)

/** 识别本机 root 管理器真名（装了哪个显哪个），识别不到返回 null。 */
private fun rootManagerName(ctx: Context): String? {
    val candidates = listOf(
        "com.topjohnwu.magisk" to "Magisk",
        "me.weishu.kernelsu" to "KernelSU",
        "me.bmax.apatch" to "APatch"
    )
    for ((pkg, name) in candidates) {
        val installed = runCatching {
            ctx.packageManager.getPackageInfo(pkg, 0); true
        }.getOrDefault(false)
        if (installed) return name
    }
    return null
}

private fun openRootManager(ctx: Context) {
    for (pkg in listOf("com.topjohnwu.magisk", "me.weishu.kernelsu", "me.bmax.apatch")) {
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)
        if (intent != null) {
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
    }
}

@Composable
fun MainScreen() {
    val ctx = LocalContext.current
    val appVersion = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: ""
    }
    var cfg by remember { mutableStateOf(SchedStore.load(ctx)) }
    var a11y by remember { mutableStateOf(isA11yEnabled(ctx)) }
    var files by remember { mutableStateOf(hasAllFilesAccess()) }
    var rootOk by remember { mutableStateOf<Boolean?>(null) }
    var tick by remember { mutableStateOf(0) }
    var svcAlive by remember { mutableStateOf(false) }
    var svcLast by remember { mutableStateOf("") }
    var backendText by remember { mutableStateOf("识别中…") }
    var recog by remember { mutableStateOf<BackendId.Result?>(null) }
    var uperfStatus by remember { mutableStateOf<UperfGpu.UiStatus?>(null) }
    var gpuRouteHint by remember { mutableStateOf<String?>(null) }
    var notifOk by remember { mutableStateOf(true) }
    var overlayOk by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            !androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        ) notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }
    var apps by remember { mutableStateOf<List<AppItem>>(emptyList()) }
    var query by remember { mutableStateOf("") }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                a11y = isA11yEnabled(ctx); files = hasAllFilesAccess()
                overlayOk = Settings.canDrawOverlays(ctx); tick++
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(tick, cfg.gpuEnabled) {
        a11y = isA11yEnabled(ctx)
        rootOk = withContext(Dispatchers.IO) { RootShell.reset(); RootShell.hasRoot() }
        val rec = withContext(Dispatchers.IO) { Recognition.recognize(ctx) }
        recog = rec
        backendText = BackendId.verdictText(rec, rootManagerName(ctx))
        uperfStatus = withContext(Dispatchers.IO) {
            if (rec.verdict == BackendId.Verdict.UPERF_RUNNING) UperfGpu.uiStatus(ctx) else null
        }
        // GPU 接管/避让说明（定版原则：没带 GPU 调度→极调接管，带了→避让）。
        // uperf 的说明在识别卡 takeover 行；CS 看配置静态判定（v0.3.25）：
        // 带 GPU 证据（CTS5 高通开关开）→避让；没带（LittleYouran/天玑）→接管。
        gpuRouteHint = withContext(Dispatchers.IO) {
            if (rec.verdict != BackendId.Verdict.CS_RUNNING) null
            else if (rec.csGpuEvidence != null) {
                "CS 这份配置带 GPU 调度（${rec.csGpuEvidence}），极调避让（不写 GPU 节点）"
            } else {
                "CS 这份配置没带 GPU 调度，极调接管（按应用 GPU 档钉档）"
            }
        }
        svcAlive = SchedService.alive
        svcLast = SchedService.lastEvent
        notifOk = androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        // v0.3.33：无障碍开着但服务没连上（进程被杀后系统没重绑，
        // Issue #12）——root 自动摘挂一次逼系统重绑，不用用户手动关开。
        // 每次进页面最多试一次，失败留手动提示。
        if (a11y && !SchedService.alive && rootOk == true) {
            withContext(Dispatchers.IO) { RootShell.rebindOwnAccessibility(ctx) }
            kotlinx.coroutines.delay(1500)
            svcAlive = SchedService.alive
            svcLast = SchedService.lastEvent
        }
    }

    LaunchedEffect(rootOk) {
        if (rootOk == null) return@LaunchedEffect
        apps = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            // root 在手：包名走 pm 直列（绕开系统对普通应用的列表拦截），名字图标再逐个问 PackageManager
            val rootPkgs = if (rootOk == true) RootShell.listThirdPartyPackages() else null
            val pkgs: List<String> = if (!rootPkgs.isNullOrEmpty()) {
                (rootPkgs + cfg.rules.keys).distinct()
            } else {
                pm.getInstalledApplications(0)
                    .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || (it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 }
                    .map { it.packageName }
            }
            pkgs.map { pkg ->
                val label = runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
                AppItem(pkg, label)
            }
        }
    }

    fun update(newCfg: SchedStore.Config) {
        val old = cfg
        cfg = newCfg
        SchedStore.save(ctx, newCfg)
        if ((old.enabled && !newCfg.enabled) || (old.gpuEnabled && !newCfg.gpuEnabled)) {
            // 关总开关/GPU 开关当场放手：kgsl 直钉恢复原值，配置旋钮走对账恢复
            GpuControl.stopAuto("gpu_off")
            GpuControl.apply(null, if (!newCfg.enabled) "off" else "gpu_off", ctx)
            UperfGpu.reconcile(ctx, "manual")
        } else if ((!old.enabled && newCfg.enabled) || (!old.gpuEnabled && newCfg.gpuEnabled)) {
            GpuControl.clearYield("GPU 开关重开")
            UperfGpu.reconcile(ctx, "manual")
        }
        if (old.thermalOverride != newCfg.thermalOverride) {
            GpuControl.setThermalOverride(newCfg.thermalOverride, ctx)
        }
    }

    val ctsDir = remember(tick) { File("/storage/emulated/0/Android/MW_CpuSpeedController").isDirectory }
    val ycDir = remember(tick) { File("/storage/emulated/0/Android/yc/uperf").isDirectory }

    val focusManager = LocalFocusManager.current
    var page by remember { mutableStateOf(0) }
    var darkMode by remember { mutableStateOf(ctx.getSharedPreferences("jitiao_ui", 0).getBoolean("dark", false).also { UiTheme.dark = it }) }
    fun setDark(v: Boolean) {
        darkMode = v
        UiTheme.dark = v
        ctx.getSharedPreferences("jitiao_ui", 0).edit().putBoolean("dark", v).apply()
    }
    var themeId by remember { mutableStateOf(JitiaoThemes.loadId(ctx).also { UiTheme.id = it }) }
    fun setTheme(id: Int) {
        themeId = id
        UiTheme.id = id
        JitiaoThemes.saveId(ctx, id)
        SchedService.refreshNote()
    }
    // 自定义壁纸已切除：旧版存的自定义图升级后直接清理，不再显示。
    LaunchedEffect(Unit) { runCatching { java.io.File(ctx.filesDir, "bg_custom.jpg").delete() } }
    var logText by remember { mutableStateOf("正在读日志…") }
    var logTick by remember { mutableStateOf(0) }
    LaunchedEffect(logTick, tick, rootOk) {
        withContext(Dispatchers.IO) {
            val path = "/storage/emulated/0/Android/MW_CpuSpeedController/log.txt"
            val raw = if (rootOk == true) {
                RootShell.suOut("tail -n 300 $path") ?: ""
            } else {
                runCatching { File(path).readLines().takeLast(300).joinToString("\n") }.getOrDefault("")
            }
            val own = runCatching { File(ctx.filesDir, "switch.log").readLines() }.getOrDefault(emptyList())
            val lines = (raw.lines() + own).filter { it.contains("JITIAO:") }
                .distinct().sorted().takeLast(30)
            logText = if (lines.isEmpty()) {
                "还没有切档记录。"
            } else {
                lines.joinToString("\n")
            }
        }
    }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var frostBmp by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(themeId) {
        frostBmp = withContext(Dispatchers.IO) {
            runCatching {
                // 模糊源图降到 1/4 尺寸再模糊：解码与内存约省 3/4，观感不变
                android.graphics.BitmapFactory.decodeResource(
                    ctx.resources, UiTheme.def.wallpaperRes,
                    android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 }
                )?.let { blurBitmap8(it) }
            }.getOrNull()
        }
    }
    val exportBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            Thread {
                var ok = false
                runCatching {
                    ctx.contentResolver.openOutputStream(uri)?.use { out -> out.write(SchedStore.exportJson(ctx).toByteArray()) }
                    ok = true
                }
                (ctx as? android.app.Activity)?.runOnUiThread {
                    android.widget.Toast.makeText(ctx, if (ok) "备份已导出" else "导出失败", android.widget.Toast.LENGTH_SHORT).show()
                }
            }.start()
        }
    }
    // 导出日志（v0.3.26）：识别证据+判定原因+切档日志拼文本，用户发给助手判案
    val exportLog = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            Thread {
                var ok = false
                runCatching {
                    val text = DiagExport.build(ctx)
                    ctx.contentResolver.openOutputStream(uri)?.use { out -> out.write(text.toByteArray()) }
                    ok = true
                }
                (ctx as? android.app.Activity)?.runOnUiThread {
                    android.widget.Toast.makeText(ctx, if (ok) "日志已导出" else "导出失败", android.widget.Toast.LENGTH_SHORT).show()
                }
            }.start()
        }
    }
    // 一键反馈（v0.3.27）：一句话+日志预览（逐字一致）+亲手点发送才联网
    var feedbackNote by remember { mutableStateOf("") }
    var feedbackPreview by remember { mutableStateOf<Feedback.Payload?>(null) }
    var feedbackSending by remember { mutableStateOf(false) }
    val importBackup = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            Thread {
                val txt = runCatching { ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() }.getOrNull()
                (ctx as? android.app.Activity)?.runOnUiThread {
                    if (txt != null && SchedStore.importJson(ctx, txt)) {
                        cfg = SchedStore.load(ctx)
                        // 恢复即时生效：主题、明暗档、通知色、监测窗一起刷新
                        themeId = JitiaoThemes.loadId(ctx); UiTheme.id = themeId
                        darkMode = ctx.getSharedPreferences("jitiao_ui", 0).getBoolean("dark", false); UiTheme.dark = darkMode
                        SchedService.refreshNote()
                        SchedService.reevaluateMonitor()
                        android.widget.Toast.makeText(ctx, "备份已恢复", android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        android.widget.Toast.makeText(ctx, "这个文件不是极调的备份，或已损坏，未改动现有设置", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        }
    }

    feedbackPreview?.let { payload ->
        AlertDialog(
            onDismissRequest = { if (!feedbackSending) feedbackPreview = null },
            title = { Text("发送前预览", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("标题：【极调】${payload.title}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text(payload.body, fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !feedbackSending,
                    onClick = {
                        feedbackSending = true
                        Thread {
                            val msg = Feedback.send(payload)
                            (ctx as? android.app.Activity)?.runOnUiThread {
                                feedbackSending = false
                                feedbackPreview = null
                                android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
                            }
                        }.start()
                    }
                ) { Text(if (feedbackSending) "发送中…" else "发送") }
            },
            dismissButton = {
                TextButton(enabled = !feedbackSending, onClick = { feedbackPreview = null }) { Text("取消") }
            }
        )
    }
    MaterialTheme(colorScheme = if (darkMode) UiTheme.def.darkScheme else UiTheme.lightScheme()) {
        // 全局字体样式：所有文字统一带白色光晕投影（同标题那套，压在图上也读得清）
        CompositionLocalProvider(LocalPal provides UiTheme.pal, LocalTextStyle provides TextStyle(shadow = if (darkMode) PhotoShadowDark else UiTheme.pal.shadow), LocalFrost provides frostBmp?.let { FrostState(it.asImageBitmap(), it.width, it.height, boxSize.width, boxSize.height) }) {
        BackHandler(enabled = page != 0) { page = 0 }
        Box(Modifier.fillMaxSize().onSizeChanged { boxSize = it }) {
            Image(painter = painterResource(UiTheme.def.wallpaperRes), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            // 壁纸遮罩：同色系深色只压背景层保可读性，字体恒定。
            Box(Modifier.fillMaxSize().background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    // 黑遮罩压壁纸下限 55%（UI 笔记），下半部渐变压暗更深保状态字对比
                    0f to UiTheme.def.scrim.copy(alpha = 0.58f),
                    0.22f to UiTheme.def.scrim.copy(alpha = if (darkMode) 0.58f else 0.48f),
                    0.55f to UiTheme.def.scrim.copy(alpha = if (darkMode) 0.62f else 0.48f),
                    1f to UiTheme.def.scrim.copy(alpha = if (darkMode) 0.72f else 0.54f)
                )
            ))
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().pointerInput(page) {
                awaitPointerEventScope {
                    var sumDx = 0f
                    var sumDy = 0f
                    var active = false
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        val ch = ev.changes.firstOrNull() ?: continue
                        if (ch.pressed && !ch.previousPressed) {
                            sumDx = 0f; sumDy = 0f; active = true
                        } else if (ch.pressed && active) {
                            sumDx += ch.position.x - ch.previousPosition.x
                            sumDy += ch.position.y - ch.previousPosition.y
                        } else if (!ch.pressed && ch.previousPressed && active) {
                            active = false
                            val dist = 80.dp.toPx()
                            if (kotlin.math.abs(sumDx) > dist && kotlin.math.abs(sumDx) > kotlin.math.abs(sumDy) * 1.4f) {
                                if (page == 0) page = 2 else if (page == 2) page = 0
                            }
                        }
                    }
                }
            }) {
            Row(Modifier.padding(start = 16.dp, top = 18.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                // 页眉用极调扳手 logo（用户定：不要用头像 用图标LOGO），底色随主题、形状不变
                Box(Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)).background(Accent), contentAlignment = Alignment.Center) {
                    Image(painter = painterResource(R.drawable.ic_stat_wrench_yuanse), contentDescription = "极调", modifier = Modifier.size(30.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("极调", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White, style = TextStyle(shadow = PhotoShadowDark))
                    Text("一款极其简单的调度管理器。", color = Color.White.copy(alpha = 0.95f), fontSize = 13.sp, style = TextStyle(shadow = PhotoShadowDark), modifier = Modifier.padding(top = 2.dp))
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { page = 2 }) { Text("设置", color = Color.White, fontSize = 15.sp, style = TextStyle(shadow = PhotoShadowDark)) }
            }

            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    val dir = if (targetState > initialState) 1 else -1
                    (slideInHorizontally(tween(260)) { w -> dir * w } + fadeIn(tween(260))) togetherWith (slideOutHorizontally(tween(260)) { w -> -dir * w } + fadeOut(tween(160)))
                },
                modifier = Modifier.weight(1f), label = "page"
            ) { p ->
            if (p == 0) {
            Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            // Bento 大小块（DESIGN.md）：主角大块=识别结论+档位，状态小块并排，开关/档位/日志分卡
            GlassCard(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp), radius = 24.dp, padding = 20.dp) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("调度识别", color = LocalPal.current.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { GpuControl.clearYield("手动重新识别"); tick++ }) { Text("重新识别", color = Accent, fontSize = 12.sp) }
                    }
                    BackendVerdict(backendText, recog, Modifier.padding(top = 4.dp))
                    GpuYieldState.hint?.let { hint ->
                        Text(hint, color = ErrRed, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
                    }
                    if (GpuYieldState.hint == null) {
                        gpuRouteHint?.let { hint ->
                            Text(hint, color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                        }
                    }

                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.clip(RoundedCornerShape(999.dp)).background(Accent).padding(horizontal = 12.dp, vertical = 5.dp)) {
                            Text("回落档位 · " + (SchedStore.MODE_LABELS[cfg.def] ?: cfg.def), color = OnAccent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                        Text(if (svcAlive) (if (svcLast.isEmpty()) "运行中" else "运行中 · $svcLast") else "未运行", color = if (svcAlive) OkGreen else ErrRed, fontSize = 13.sp)
                    }
                    recog?.let { rec ->
                        val ev = BackendId.evidenceLines("CS", rec.csEvidence) +
                            BackendId.evidenceLines("uperf", rec.uperfEvidence)
                        // 识别明细分色：✓ 项亮绿、✗ 项亮红，一眼分清（对比照 UI 笔记状态字 ≥4.5:1）
                        val evText = buildAnnotatedString {
                            ev.forEachIndexed { idx, line ->
                                if (idx > 0) append(" · ")
                                val c = when {
                                    line.contains("✓") -> OkGreen
                                    line.contains("✗") -> ErrRed
                                    else -> LocalPal.current.sub
                                }
                                withStyle(SpanStyle(color = c)) { append(line) }
                            }
                        }
                        Text(evText, color = LocalPal.current.sub, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
                    }
                    if (uperfStatus != null) {
                        val us = uperfStatus!!
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.Top) {
                            Text("uperf 进程", color = LocalPal.current.ink, fontSize = 14.sp, modifier = Modifier.width(118.dp))
                            Text(if (us.alive) "运行中" else "没在跑", color = if (us.alive) OkGreen else ErrRed, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        }
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.Top) {
                            Text("uperf 当前档", color = LocalPal.current.ink, fontSize = 14.sp, modifier = Modifier.width(118.dp))
                            Text(us.mode?.let { SchedStore.MODE_LABELS[it] ?: it } ?: "读不到", color = LocalPal.current.sub, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        }
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.Top) {
                            Text("GPU 接管（uperf）", color = LocalPal.current.ink, fontSize = 14.sp, modifier = Modifier.width(118.dp))
                            Text(us.takeover, color = LocalPal.current.sub, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        }
                        if (us.lastAction.isNotEmpty()) {
                            Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                                Text("最近动作", color = LocalPal.current.ink, fontSize = 14.sp)
                                Text(us.lastAction, color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp))
                            }
                        }
                        if (us.logTail.isNotEmpty()) {
                            Text("uperf 日志尾巴：", color = LocalPal.current.sub, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                            Text(us.logTail, color = LocalPal.current.sub, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                    }
                    // 主角块右侧：当前 GPU 档 Q 版小极，随档换（不管=睡姿）
                    Column(Modifier.padding(start = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Image(
                            painter = painterResource(GpuChibi.currentRes),
                            contentDescription = "GPU 状态",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(88.dp).clip(RoundedCornerShape(16.dp))
                        )
                        Text(
                            // 接管/避让口径一处说清：与识别卡 takeover 行同结论， caption 只给短词
                            when {
                                GpuYieldState.hint != null -> "GPU·避让"
                                GpuChibi.mode != null ->
                                    "GPU·接管·" + (SchedStore.GPU_LABELS[GpuChibi.mode] ?: GpuChibi.mode)
                                uperfStatus?.takeover?.contains("避让") == true -> "GPU·避让"
                                gpuRouteHint?.contains("避让") == true -> "GPU·避让"
                                uperfStatus?.takeover?.contains("接管") == true -> "GPU·接管待命"
                                gpuRouteHint?.contains("接管") == true -> "GPU·接管待命"
                                else -> "GPU·待识别"
                            },
                            color = LocalPal.current.sub, fontSize = 11.sp,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    }
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(start = 16.dp, end = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                GlassCard(Modifier.weight(1f).fillMaxHeight(), radius = 18.dp, padding = 14.dp) {
                    var a11yBusy by remember { mutableStateOf(false) }
                    var a11yMsg by remember { mutableStateOf("") }
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text("无障碍监听", color = LocalPal.current.ink, fontSize = 14.sp, maxLines = 1, softWrap = false)
                        if (svcAlive) Text(
                            if (svcLast.isEmpty()) "运行中" else "运行中 · $svcLast",
                            color = OkGreen, fontSize = 12.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp)
                        )
                        else if (a11y) Text("没连上", color = ErrRed, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
                        else Row {
                            if (rootOk == true) TextButton(enabled = !a11yBusy, onClick = {
                                a11yBusy = true; a11yMsg = ""
                                Thread {
                                    val wrote = RootShell.enableOwnAccessibility(ctx)
                                    var on = false
                                    for (i in 0 until 10) {
                                        Thread.sleep(500)
                                        if (isA11yEnabled(ctx)) { on = true; break }
                                    }
                                    val msg = when {
                                        on -> ""
                                        wrote -> "系统没认，点「去开启」手动开。"
                                        else -> "写入失败，点「去开启」手动开。"
                                    }
                                    (ctx as? android.app.Activity)?.runOnUiThread {
                                        a11y = isA11yEnabled(ctx); a11yBusy = false; a11yMsg = msg
                                    }
                                }.start()
                            }) { Text(if (a11yBusy) "开启中…" else "一键开启（root）", color = Accent) }
                            TextButton(onClick = {
                                ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }) { Text("去开启", color = ErrRed) }
                        } }
                    if (!a11y) {
                        // 澎湃 HyperOS 交代（真机截图）：侧载应用无障碍
                        // 开关默认灰着，必须先放行受限制设置才开得了
                        Text("澎湃 HyperOS：先到 设置→应用→极调→右上角⋮→允许受限制的设置 打开，再回来开无障碍，不然开关是灰的。",
                            color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(bottom = 2.dp))
                        TextButton(onClick = {
                            runCatching {
                                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }) { Text("去应用设置放行", color = Accent, fontSize = 12.sp) }
                    }
                    if (a11yMsg.isNotEmpty()) {
                        Text(a11yMsg, color = ErrRed, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
                    }
                    if (a11y && !svcAlive) {
                        Text("服务没连上，已自动重连；还不行去无障碍里关掉再打开。", color = ErrRed, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
                    }
                    if (!a11y && rootOk == true) {
                        var reinstalling by remember { mutableStateOf(false) }
                        Column(Modifier.padding(bottom = 4.dp)) {
                            Text("手动也开不了？root 重装一次解除限制，设置保留。",
                                color = if (rootOk == true) OkGreen else LocalPal.current.sub, fontSize = 12.sp)
                            TextButton(enabled = !reinstalling, onClick = {
                                reinstalling = true
                                Thread { RootShell.reinstallSelf(ctx) }.start()
                            }) { Text(if (reinstalling) "重装中…" else "root 重装解除限制", color = Accent) }
                        }
                    }
                }
                GlassCard(Modifier.weight(1f).fillMaxHeight(), radius = 18.dp, padding = 14.dp) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("root 写通道", color = LocalPal.current.ink, fontSize = 14.sp)
                            Text(
                                when {
                                    rootOk == true -> "已授权 · su 直写"
                                    rootOk == false -> if (files) "未授权 · 文件写" else "未授权 · 写不了"
                                    else -> "检测中…"
                                },
                                color = LocalPal.current.sub, fontSize = 12.sp, maxLines = 1
                            )
                        }
                        TextButton(onClick = { tick++ }) { Text("重检", color = Accent) }
                        if (rootOk != true) TextButton(onClick = { openRootManager(ctx) }) { Text("去授权", color = ErrRed) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(start = 16.dp, end = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                GlassCard(Modifier.weight(1f).fillMaxHeight(), radius = 18.dp, padding = 14.dp) {
                    // 严格口径：目录在不算装了。模块在场+进程+配置形状三证齐才「在跑」；
                    // 只有配置目录残留显「仅残留目录」，当前后端高亮。
                    @Composable
                    fun houseRow(label: String, state: BackendId.HouseState?, configBroken: Boolean, dirResidual: Boolean, disableMarked: Boolean = false) {
                        val running = state == BackendId.HouseState.RUNNING
                        // 状态字走纯函数：配置坏显「在跑·配置读不懂」，不与识别卡矛盾（v0.3.26）
                        val rowText = BackendId.houseRowText(
                            state, configBroken, dirResidual,
                            readable = recog != null && recog?.readable == true,
                            disableMarked = disableMarked
                        )
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                (if (running) "● " else "") + label,
                                color = if (running) Accent else LocalPal.current.ink,
                                fontSize = 14.sp,
                                fontWeight = if (running) FontWeight.Bold else FontWeight.Normal,
                                modifier = Modifier.weight(1f), maxLines = 1, softWrap = false
                            )
                            Text(
                                rowText,
                                color = when (rowText) {
                                    "在跑" -> OkGreen
                                    "已装没跑", "已标记卸载", "在跑·配置读不懂", "已禁用" -> ErrRed
                                    else -> LocalPal.current.sub
                                },
                                fontSize = 13.sp,
                                fontWeight = if (running) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                    houseRow("CTS（CS）", recog?.cs, recog?.csConfigBroken == true, ctsDir, recog?.csEvidence?.disableMarked == true)
                    houseRow("YC（uperf）", recog?.uperf, recog?.uperfConfigBroken == true, ycDir, recog?.uperfEvidence?.disableMarked == true)
                }
                GlassCard(Modifier.weight(1f).fillMaxHeight(), radius = 18.dp, padding = 14.dp) {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("通知显示", color = LocalPal.current.ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        if (notifOk) Text("已允许", color = OkGreen, fontSize = 13.sp)
                        else TextButton(onClick = {
                            runCatching {
                                ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }.onFailure {
                                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }) { Text("未允许，去开启", color = ErrRed) }
                    }
                }
            }
            GlassCard(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), radius = 18.dp, padding = 16.dp) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("自动调度总开关", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text("按规则自动切档。", color = LocalPal.current.sub, fontSize = 12.sp)
                        }
                        Switch(checked = cfg.enabled, onCheckedChange = { update(cfg.copy(enabled = it)) },
                            colors = SwitchDefaults.colors(checkedThumbColor = onColor(SwitchOnTrack), checkedTrackColor = SwitchOnTrack, checkedBorderColor = SwitchOnTrack, uncheckedThumbColor = if (UiTheme.dark) Color(0xFFB5B5B5) else Color.White, uncheckedTrackColor = if (UiTheme.dark) Color(0xFF3D3D3D) else Color(0xFFB9C4BE), uncheckedBorderColor = if (UiTheme.dark) Color(0xFF5A5A5A) else Color(0xFF9DB8AB)))
                    }
                    Divider(Modifier.padding(vertical = 10.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("关屏切省电", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text("熄屏切省电，亮屏恢复。", color = LocalPal.current.sub, fontSize = 12.sp)
                        }
                        Switch(checked = cfg.screenOff, onCheckedChange = { update(cfg.copy(screenOff = it)) },
                            colors = SwitchDefaults.colors(checkedThumbColor = onColor(SwitchOnTrack), checkedTrackColor = SwitchOnTrack, checkedBorderColor = SwitchOnTrack, uncheckedThumbColor = if (UiTheme.dark) Color(0xFFB5B5B5) else Color.White, uncheckedTrackColor = if (UiTheme.dark) Color(0xFF3D3D3D) else Color(0xFFB9C4BE), uncheckedBorderColor = if (UiTheme.dark) Color(0xFF5A5A5A) else Color(0xFF9DB8AB)))
                    }
                    Divider(Modifier.padding(vertical = 10.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("GPU 调度", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text("按规则钉 GPU 频率，极播前台让路。", color = LocalPal.current.sub, fontSize = 12.sp)
                        }
                        Switch(checked = cfg.gpuEnabled, onCheckedChange = { update(cfg.copy(gpuEnabled = it)) },
                            colors = SwitchDefaults.colors(checkedThumbColor = onColor(SwitchOnTrack), checkedTrackColor = SwitchOnTrack, checkedBorderColor = SwitchOnTrack, uncheckedThumbColor = if (UiTheme.dark) Color(0xFFB5B5B5) else Color.White, uncheckedTrackColor = if (UiTheme.dark) Color(0xFF3D3D3D) else Color(0xFFB9C4BE), uncheckedBorderColor = if (UiTheme.dark) Color(0xFF5A5A5A) else Color(0xFF9DB8AB)))
                    }
                    Divider(Modifier.padding(vertical = 10.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("热限频接管", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text("顶住厂商热限频上限；温度过高自动放手保命。默认关。", color = LocalPal.current.sub, fontSize = 12.sp)
                        }
                        Switch(checked = cfg.thermalOverride, onCheckedChange = { update(cfg.copy(thermalOverride = it)) },
                            colors = SwitchDefaults.colors(checkedThumbColor = onColor(SwitchOnTrack), checkedTrackColor = SwitchOnTrack, checkedBorderColor = SwitchOnTrack, uncheckedThumbColor = if (UiTheme.dark) Color(0xFFB5B5B5) else Color.White, uncheckedTrackColor = if (UiTheme.dark) Color(0xFF3D3D3D) else Color(0xFFB9C4BE), uncheckedBorderColor = if (UiTheme.dark) Color(0xFF5A5A5A) else Color(0xFF9DB8AB)))
                    }
                    Divider(Modifier.padding(vertical = 10.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("游戏监测窗", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text("只读显示频率温度，不写参数。", color = LocalPal.current.sub, fontSize = 12.sp)
                        }
                        Switch(checked = cfg.monitor, onCheckedChange = { update(cfg.copy(monitor = it)); SchedService.reevaluateMonitor() },
                            colors = SwitchDefaults.colors(checkedThumbColor = onColor(SwitchOnTrack), checkedTrackColor = SwitchOnTrack, checkedBorderColor = SwitchOnTrack, uncheckedThumbColor = if (UiTheme.dark) Color(0xFFB5B5B5) else Color.White, uncheckedTrackColor = if (UiTheme.dark) Color(0xFF3D3D3D) else Color(0xFFB9C4BE), uncheckedBorderColor = if (UiTheme.dark) Color(0xFF5A5A5A) else Color(0xFF9DB8AB)))
                    }
                    if (cfg.monitor) {
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("进游戏自动显示", color = LocalPal.current.ink, fontSize = 14.sp)
                                Text("配了 GPU 档的应用自动弹，退出收起。", color = LocalPal.current.sub, fontSize = 12.sp)
                            }
                            Switch(checked = cfg.monitorAuto, onCheckedChange = { update(cfg.copy(monitorAuto = it)); SchedService.reevaluateMonitor() },
                                colors = SwitchDefaults.colors(checkedThumbColor = onColor(SwitchOnTrack), checkedTrackColor = SwitchOnTrack, checkedBorderColor = SwitchOnTrack, uncheckedThumbColor = if (UiTheme.dark) Color(0xFFB5B5B5) else Color.White, uncheckedTrackColor = if (UiTheme.dark) Color(0xFF3D3D3D) else Color(0xFFB9C4BE), uncheckedBorderColor = if (UiTheme.dark) Color(0xFF5A5A5A) else Color(0xFF9DB8AB)))
                        }
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("悬浮窗点击穿透", color = LocalPal.current.ink, fontSize = 14.sp)
                                Text("开=不挡游戏操作；关=可拖动移位。", color = LocalPal.current.sub, fontSize = 12.sp)
                            }
                            Switch(checked = cfg.monitorTouchThrough, onCheckedChange = { update(cfg.copy(monitorTouchThrough = it)); SchedService.reevaluateMonitor() },
                                colors = SwitchDefaults.colors(checkedThumbColor = onColor(SwitchOnTrack), checkedTrackColor = SwitchOnTrack, checkedBorderColor = SwitchOnTrack, uncheckedThumbColor = if (UiTheme.dark) Color(0xFFB5B5B5) else Color.White, uncheckedTrackColor = if (UiTheme.dark) Color(0xFF3D3D3D) else Color(0xFFB9C4BE), uncheckedBorderColor = if (UiTheme.dark) Color(0xFF5A5A5A) else Color(0xFF9DB8AB)))
                        }
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("悬浮窗不透明度", color = LocalPal.current.ink, fontSize = 14.sp)
                                Text("底色深浅，文字不变。", color = LocalPal.current.sub, fontSize = 12.sp)
                            }
                            Text("${cfg.monitorAlpha}%", color = LocalPal.current.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                        Slider(
                            value = cfg.monitorAlpha.toFloat(),
                            onValueChange = { update(cfg.copy(monitorAlpha = it.toInt().coerceIn(20, 100))) },
                            onValueChangeFinished = { SchedService.reevaluateMonitor() },
                            valueRange = 20f..100f,
                            steps = 15,
                            colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = LocalPal.current.glass)
                        )
                        if (!overlayOk) {
                            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("没给悬浮窗权限。", color = ErrRed, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    runCatching {
                                        ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }
                                }) { Text("去授权", color = ErrRed) }
                            }
                        }
                    }
            }
            GlassCard(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp), radius = 18.dp, padding = 16.dp) {
                    Text("没命中规则（或回到桌面）时回落到：", color = LocalPal.current.sub, fontSize = 12.sp)
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SchedStore.MODES.forEach { m ->
                            val on = cfg.def == m
                            Button(
                                onClick = { update(cfg.copy(def = m)) },
                                colors = ButtonDefaults.buttonColors(containerColor = if (on) Accent else LocalPal.current.glass),
                                // 默认内边距横向 24dp，四按钮均分宽度下两字标签被挤成竖排；压到 4dp 并禁换行
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f)
                            ) { Text(SchedStore.MODE_LABELS[m] ?: m, color = if (on) OnAccent else LocalPal.current.ink, fontSize = 13.sp, maxLines = 1, softWrap = false) }
                        }
                    }
            }
            GlassCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp), radius = 18.dp, padding = 14.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("切档日志", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { logTick++ }) { Text("刷新", color = Accent) }
                    }
                    Box(Modifier.fillMaxWidth().height(150.dp).verticalScroll(rememberScrollState())) {
                        Text(logText, color = LocalPal.current.ink, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
            }
            Spacer(Modifier.height(12.dp))
            }
            GlassCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp), radius = 18.dp, padding = 14.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("应用规则", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text("已设置 " + cfg.rules.size + " 个应用", color = LocalPal.current.sub, fontSize = 12.sp)
                    }
                    Button(onClick = { page = 1 }, colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                        Text("去设置", color = OnAccent, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text("戏言玩家 与 Muse 好大儿 共同制作 · v$appVersion", color = Color.White.copy(alpha = 0.9f), fontSize = 12.sp, style = TextStyle(shadow = PhotoShadowDark), modifier = Modifier.padding(horizontal = 16.dp))
            Spacer(Modifier.height(10.dp))
            }
            } else if (p == 1) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { page = 0 }) { Text("← 返回", color = Color.White, fontSize = 15.sp, style = TextStyle(shadow = PhotoShadowDark)) }
                    Text("应用规则", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, style = TextStyle(shadow = PhotoShadowDark))
                }
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                label = { Text("搜索应用名或包名…") }, singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = LocalPal.current.glass, unfocusedContainerColor = LocalPal.current.glass),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            )
            Spacer(Modifier.height(8.dp))

            val shown = remember(apps, query, cfg) {
                val q = query.trim().lowercase()
                apps.filter { q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q) }
                    .sortedWith(compareBy({ if (cfg.rules.containsKey(it.pkg)) 0 else 1 }, { it.label.lowercase() }))
            }
            if (apps.isNotEmpty()) {
                Text("共 ${apps.size} 个应用" + if (rootOk == true) "（root 直列）" else "",
                    color = LocalPal.current.ink.copy(alpha = 0.8f), fontSize = 12.sp, style = TextStyle(shadow = LocalPal.current.shadow), modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            }
            LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                if (apps.isEmpty()) {
                    item {
                        Text(
                            if (rootOk == true) "一个应用都没列出来。"
                            else "应用列表被系统拦了，给 root 就能列。",
                            color = ErrRed, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp)
                        )
                    }
                }
                if (apps.isNotEmpty() && shown.isEmpty()) {
                    item {
                        Text("没有匹配「$query」的应用。", color = LocalPal.current.sub, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
                    }
                }
                items(shown, key = { it.pkg }) { item ->
                    AppRow(item, cfg.rules[item.pkg], cfg.gpuRules[item.pkg],
                        onPick = { mode ->
                            val newRules = cfg.rules.toMutableMap()
                            if (mode == null) newRules.remove(item.pkg) else newRules[item.pkg] = mode
                            update(cfg.copy(rules = newRules))
                            focusManager.clearFocus()
                        },
                        onPickGpu = { gmode ->
                            val newGpu = cfg.gpuRules.toMutableMap()
                            if (gmode == null) newGpu.remove(item.pkg) else newGpu[item.pkg] = gmode
                            update(cfg.copy(gpuRules = newGpu))
                            focusManager.clearFocus()
                        })
                }
                item {
                    Spacer(Modifier.height(10.dp))
                    Text("改完即生效。CPU 档只管 CPU；GPU 默认按占用率自动接管（调度没带 GPU 时），第二颗钮手动选档=覆盖，不管 = 不碰。",
                        color = LocalPal.current.ink.copy(alpha = 0.8f), fontSize = 12.sp, style = TextStyle(shadow = LocalPal.current.shadow))
                    Spacer(Modifier.height(18.dp))
                }
            }
            }
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { page = 0 }) { Text("← 返回", color = Color.White, fontSize = 15.sp, style = TextStyle(shadow = PhotoShadowDark)) }
                        Text("设置", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, style = TextStyle(shadow = PhotoShadowDark))
                    }
                    GlassCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp), radius = 18.dp, padding = 14.dp) {
                            Text("调度后端", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("谁在跑看实物识别，以实物为准。", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                            BackendVerdict(backendText, recog, Modifier.padding(top = 10.dp))
                            Text(BackendId.switchGuide("uperf", rootManagerName(ctx)), color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                            Text(BackendId.switchGuide("cts", rootManagerName(ctx)), color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                            TextButton(onClick = { GpuControl.clearYield("手动重新识别"); tick++ }) { Text("重新识别", color = Accent, fontSize = 13.sp) }
                            Divider(Modifier.padding(vertical = 12.dp))
                            Text("小极主题", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("壁纸配色跟主题走，白天/夜晚只是明暗。", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                            JitiaoThemes.all.chunked(2).forEach { rowThemes ->
                                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    rowThemes.forEach { t ->
                                        val on = themeId == t.id
                                        Button(
                                            onClick = { setTheme(t.id) },
                                            colors = ButtonDefaults.buttonColors(containerColor = if (on) Accent else LocalPal.current.glass),
                                            border = if (on) BorderStroke(2.dp, Accent) else BorderStroke(1.dp, LocalPal.current.border),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Image(painter = painterResource(t.avatarRes), contentDescription = null, contentScale = ContentScale.Crop,
                                                modifier = Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)))
                                            Spacer(Modifier.width(6.dp))
                                            Text(t.name + if (on) " ✓" else "", color = if (on) OnAccent else LocalPal.current.ink, fontSize = 13.sp)
                                        }
                                    }
                                    if (rowThemes.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { setDark(false) }, colors = ButtonDefaults.buttonColors(containerColor = if (!darkMode) Accent else LocalPal.current.glass), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp), modifier = Modifier.weight(1f)) { Text("白天", color = if (!darkMode) OnAccent else LocalPal.current.ink, fontSize = 13.sp, maxLines = 1, softWrap = false) }
                                Button(onClick = { setDark(true) }, colors = ButtonDefaults.buttonColors(containerColor = if (darkMode) Accent else LocalPal.current.glass), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp), modifier = Modifier.weight(1f)) { Text("夜晚", color = if (darkMode) OnAccent else LocalPal.current.ink, fontSize = 13.sp, maxLines = 1, softWrap = false) }
                            }
                            Divider(Modifier.padding(vertical = 12.dp))
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("通知栏显示", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                    Text("关掉后通知静默，调度照常。", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                                }
                                Switch(checked = cfg.showNote, onCheckedChange = { update(cfg.copy(showNote = it)); SchedService.refreshNote() },
                                    colors = SwitchDefaults.colors(checkedThumbColor = onColor(SwitchOnTrack), checkedTrackColor = SwitchOnTrack, checkedBorderColor = SwitchOnTrack, uncheckedThumbColor = if (UiTheme.dark) Color(0xFFB5B5B5) else Color.White, uncheckedTrackColor = if (UiTheme.dark) Color(0xFF3D3D3D) else Color(0xFFB9C4BE), uncheckedBorderColor = if (UiTheme.dark) Color(0xFF5A5A5A) else Color(0xFF9DB8AB)))
                            }
                            Divider(Modifier.padding(vertical = 12.dp))
                            Text("备份", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("全部设置存一个文件，坏文件不覆盖。", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { exportBackup.launch("jitiao-backup.json") }, colors = ButtonDefaults.buttonColors(containerColor = Accent), modifier = Modifier.weight(1f)) { Text("导出备份", color = OnAccent, fontSize = 13.sp) }
                                Button(onClick = { importBackup.launch("application/json") }, colors = ButtonDefaults.buttonColors(containerColor = LocalPal.current.glass), modifier = Modifier.weight(1f)) { Text("恢复备份", color = LocalPal.current.ink, fontSize = 13.sp) }
                            }
                            Divider(Modifier.padding(vertical = 12.dp))
                            Text("日志", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("识别结果、判定原因和切档记录存一个文本，出问题发这个。", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                            Button(onClick = { exportLog.launch("jitiao-log.txt") }, colors = ButtonDefaults.buttonColors(containerColor = Accent), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("导出日志", color = OnAccent, fontSize = 13.sp) }
                            Text("一键反馈：写一句话，日志自动附上（包名打码），预览看全再发。只在点发送时联网。", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
                            OutlinedTextField(
                                value = feedbackNote, onValueChange = { feedbackNote = it },
                                placeholder = { Text("一句话说清问题（可不填）", fontSize = 13.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                            )
                            Button(
                                onClick = {
                                    Thread {
                                        val p = runCatching { Feedback.buildPayload(ctx, feedbackNote) }.getOrNull()
                                        (ctx as? android.app.Activity)?.runOnUiThread {
                                            if (p != null) feedbackPreview = p
                                            else android.widget.Toast.makeText(ctx, "日志组装失败", android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                    }.start()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                            ) { Text("一键反馈", color = OnAccent, fontSize = 13.sp) }
                            Divider(Modifier.padding(vertical = 12.dp))
                            Text("关于 · 极系列", color = LocalPal.current.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("极调 v$appVersion，调度管理器。", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                            // 更新提示：上次静默检查发现严格更新的版本且没被忽略才出现；
                            // 点提示跳浏览器去发布页下载，「忽略这个版本」只静默该版。
                            var ignoredTag by remember { mutableStateOf(UpdateCheck.ignoredTag(ctx)) }
                            val latestFound = remember { UpdateCheck.latestFound(ctx) }
                            val updateTag = latestFound?.first
                            if (updateTag != null && updateTag != ignoredTag &&
                                appVersion.isNotEmpty() && UpdateCheck.isNewer(updateTag, appVersion)
                            ) {
                                TextButton(
                                    onClick = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateCheck.releaseUrl(updateTag))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                                ) {
                                    Text("发现新版：${latestFound.second}（点此去下载）", color = Accent, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                        style = TextStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline, shadow = LocalPal.current.shadow))
                                }
                                TextButton(
                                    onClick = { UpdateCheck.setIgnoredTag(ctx, updateTag); ignoredTag = updateTag },
                                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                                ) {
                                    Text("忽略这个版本", color = LocalPal.current.sub, fontSize = 13.sp)
                                }
                            }
                            Text("启动时会静默查一眼有没有新版，真有才在这里提一句，不弹窗、不自动下载。", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                            listOf(
                                "极调 · 项目地址（GitHub）" to UpdateCheck.REPO_URL,
                                "极播 · 本地/NAS 直连播放器" to "https://github.com/xiyanwanjiaa/jibo-player",
                                "极清 · 简单型磁盘文件清理分析器" to "https://github.com/xiyanwanjiaa/jiqing",
                                "小极 · 极系列看板娘人设页" to "https://xiyanwanjiaa.github.io/jiqing/xiaoji.html"
                            ).forEach { (label, url) ->
                                TextButton(
                                    onClick = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                                ) {
                                    Text(label, color = Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                        style = TextStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline, shadow = LocalPal.current.shadow))
                                }
                            }
                            Text("戏言玩家 与 Muse 好大儿 共同制作", color = LocalPal.current.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }
            }
            }
        }
        }
    }
}

/**
 * 下拉菜单（全 App 统一）：主题色玻璃小菜单，行距收紧 40dp，
 * 选中项主题色底纹＋✓。旧版默认纯黑大板行距过长（用户真机反馈）。
 */
@Composable
private fun ThemedMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    items: List<Pair<String?, String>>,
    selected: String?,
    onPick: (String?) -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier
            .width(156.dp)
            .background(LocalPal.current.glass.copy(alpha = 0.96f), shape)
            .border(1.dp, LocalPal.current.border, shape)
    ) {
        items.forEach { (value, label) ->
            val on = value == selected
            DropdownMenuItem(
                text = {
                    Text(
                        (if (on) "✓ " else "") + label,
                        color = if (on) Accent else LocalPal.current.ink,
                        fontSize = 14.sp,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.Normal
                    )
                },
                onClick = { onPick(value) },
                modifier = Modifier
                    .height(40.dp)
                    .then(if (on) Modifier.background(Accent.copy(alpha = 0.16f)) else Modifier),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                colors = MenuDefaults.itemColors(textColor = LocalPal.current.ink)
            )
        }
    }
}

@Composable
private fun AppRow(item: AppItem, mode: String?, gpuMode: String?, onPick: (String?) -> Unit, onPickGpu: (String?) -> Unit) {
    val ctx = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    var gpuExpanded by remember { mutableStateOf(false) }
    var icon by remember(item.pkg) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(item.pkg) {
        icon = iconCache.get(item.pkg) ?: withContext(Dispatchers.IO) {
            runCatching {
                val d = ctx.packageManager.getApplicationIcon(item.pkg)
                val b = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(b)
                d.setBounds(0, 0, 96, 96)
                d.draw(c)
                b
            }.getOrNull()?.also { iconCache.put(item.pkg, it) }
        }
    }
    Card(
        Modifier.fillMaxWidth().padding(vertical = 3.dp).frostCard(10.dp),
        shape = RoundedCornerShape(10.dp), border = BorderStroke(1.dp, LocalPal.current.border),
        colors = CardDefaults.cardColors(containerColor = LocalPal.current.glass)
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) Image(icon!!.asImageBitmap(), contentDescription = null, modifier = Modifier.size(40.dp), contentScale = ContentScale.Fit)
            else Box(Modifier.size(40.dp).background(LocalPal.current.glass, RoundedCornerShape(6.dp)))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(item.label, color = LocalPal.current.ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(item.pkg, color = LocalPal.current.sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Box {
                Button(
                    onClick = { expanded = true },
                    colors = ButtonDefaults.buttonColors(containerColor = if (mode != null) Accent else LocalPal.current.glass)
                ) { Text(if (mode != null) (SchedStore.MODE_LABELS[mode] ?: mode) else "不自动", color = if (mode != null) OnAccent else LocalPal.current.ink, fontSize = 13.sp) }
                ThemedMenu(
                    expanded = expanded,
                    onDismiss = { expanded = false },
                    items = listOf<Pair<String?, String>>(null to "不自动") +
                        SchedStore.MODES.map { it to (SchedStore.MODE_LABELS[it] ?: it) },
                    selected = mode,
                    onPick = { expanded = false; onPick(it) }
                )
            }
            Spacer(Modifier.width(6.dp))
            Box {
                Button(
                    onClick = { gpuExpanded = true },
                    colors = ButtonDefaults.buttonColors(containerColor = if (gpuMode != null) Accent else LocalPal.current.glass),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                ) { Text("GPU·" + when (gpuMode) { null -> "自动"; "off" -> "不管"; else -> SchedStore.GPU_LABELS[gpuMode] ?: gpuMode }, color = if (gpuMode != null && gpuMode != "off") OnAccent else LocalPal.current.ink, fontSize = 12.sp) }
                ThemedMenu(
                    expanded = gpuExpanded,
                    onDismiss = { gpuExpanded = false },
                    items = listOf<Pair<String?, String>>(null to "自动（默认接管）", "off" to "不管") +
                        SchedStore.GPU_MODES.map { it to (SchedStore.GPU_LABELS[it] ?: it) },
                    selected = gpuMode,
                    onPick = { gpuExpanded = false; onPickGpu(it) }
                )
            }
        }
    }
}
