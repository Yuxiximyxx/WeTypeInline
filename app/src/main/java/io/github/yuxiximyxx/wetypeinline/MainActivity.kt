package io.github.yuxiximyxx.wetypeinline

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 设置页（MIUIX）：一个总开关 + 状态与使用说明。
 *
 * 总开关双写：本地 SharedPreferences（UI 状态）+ 落盘文件
 * /sdcard/Download/WeTypeInline/config.txt（经 ConfigWriter 的
 * MediaStore 写 + 回读校验），系统框架里的闸门 hook 读后者。
 * 配置文件不存在时 hook 侧默认开，所以没打开过设置页也能用。
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        run { window.statusBarColor = 0x00000000 }
        setContent {
            val dark = isSystemInDarkTheme()
            val view = LocalView.current
            SideEffect {
                runCatching {
                    val act = view.context as? Activity
                    val w = act?.window ?: return@runCatching
                    val ctl = WindowCompat.getInsetsController(w, view)
                    ctl.isAppearanceLightStatusBars = !dark
                    ctl.isAppearanceLightNavigationBars = !dark
                }
            }
            val controller = remember(dark) {
                ThemeController(if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light)
            }
            MiuixTheme(controller = controller) { SettingsScreen() }
        }
    }
}

private const val PREFS_NAME = "settings"
private const val KEY_ENABLED = "enabled"
private const val WETYPE_PACKAGE = "com.tencent.wetype"
private const val MONICA_PACKAGE = "takagi.ru.monica"

private fun installedVersion(context: Context, pkg: String): String? {
    return try {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(pkg, 0)
        info.versionName
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    var enabled by remember { mutableStateOf(prefs.getBoolean(KEY_ENABLED, true)) }
    var writeStatus by remember { mutableStateOf("") }
    val wetypeVersion = remember { installedVersion(context, WETYPE_PACKAGE) }
    val monicaVersion = remember { installedVersion(context, MONICA_PACKAGE) }

    Scaffold(
        containerColor = MiuixTheme.colorScheme.background,
        topBar = {
            SmallTopAppBar(title = "微信输入法内联填充")
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            SmallTitle(text = "开关")
            Card(modifier = Modifier.fillMaxWidth()) {
                SuperSwitch(
                    title = "启用内联填充",
                    summary = "开：Monica 的填充建议会显示在微信输入法候选区；关：恢复原样",
                    checked = enabled,
                    onCheckedChange = { newValue ->
                        enabled = newValue
                        prefs.edit().putBoolean(KEY_ENABLED, newValue).apply()
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                ConfigWriter.writeConfig(
                                    context, InlineConfig(enabled = newValue),
                                )
                            }
                            writeStatus = if (ok) {
                                "配置已写入，系统侧闸门下次判定即生效"
                            } else {
                                "配置写入失败，请确认存储可用后重试"
                            }
                        }
                    },
                )
            }
            if (writeStatus.isNotEmpty()) {
                Text(
                    text = writeStatus,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 12.dp, top = 8.dp),
                )
            }

            Spacer(Modifier.height(16.dp))
            SmallTitle(text = "状态")
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "微信输入法：" + (wetypeVersion?.let { "$it（适配目标 4.0.1）" }
                            ?: "未安装"),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Monica：" + (monicaVersion?.let { "已安装 $it" } ?: "未安装"),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(text = "本模块：${BuildConfig.VERSION_NAME}")
                }
            }

            Spacer(Modifier.height(16.dp))
            SmallTitle(text = "使用前")
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "1. 在 LSPosed 里给本模块勾选两个作用域：「系统框架」和「微信输入法」；\n" +
                            "2. 软重启一次（系统框架的 hook 要等 system_server 重新加载才生效，软重启不掉 root）；\n" +
                            "3. 把 Monica 设为系统自动填充服务，并在 Monica 里打开「内嵌建议」；\n" +
                            "4. 在任意登录页点一下账号/密码框，建议应出现在键盘上方的候选条里，点它即填充（需要先在 Monica 里完成解锁）。",
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            SmallTitle(text = "说明")
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "微信输入法没有声明内联建议支持，系统不会把 Monica 的建议递给它。" +
                            "本模块在系统侧补上这道闸门、在输入法侧补上接收与渲染，建议内容仍由 Monica " +
                            "自己生成、点击由系统框架完成填充，模块不接触你的密码。\n\n" +
                            "排查日志：LSPosed 日志里搜 [WeTypeInline]，或看 /sdcard/Download/WeTypeInline/hook.log。",
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
