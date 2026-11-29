package io.github.yuxiximyxx.wetypeinline

import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.IBinder
import android.os.LocaleList
import android.service.autofill.InlinePresentationSpec
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.ImageViewStyle
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.lang.ref.WeakReference

/**
 * 微信输入法 × Monica 内联填充（v1.0.0）。
 *
 * 背景与定案（2026-11-30，证据在 ~/workspace/wetype-inline）：
 * - Monica 的填充服务是标准实现且声明 supportsInlineSuggestions，
 *   侧边无问题；卡点全在输入法侧。
 * - 微信输入法 4.0.1（com.tencent.wetype，versionCode 59201）的
 *   输入法声明 res/xml/a.xml 里根本没有 supportsInlineSuggestions
 *   属性——系统侧总闸门关闭，填充框架不会向它发内联请求。
 * - 其 IME 服务 com.tencent.wetype.plugin.hld.WxHldService 直接
 *   继承框架 InputMethodService，未实现任何内联回调。
 *
 * 本模块双进程补齐，全走框架类、不碰微信内部实现（跨版本稳）：
 * 1) 系统框架（system_server）：hook InputMethodInfo —— 构造后
 *    把微信输入法的 mSupportsInlineSuggestions 字段置 true，
 *    getter supportsInlineSuggestions() 对微信输入法直接返回
 *    true（受总开关配置门控）。这样填充框架才会为它建内联会话。
 * 2) 微信输入法进程（主进程）：hook InputMethodService 基类的
 *    三个方法——onCreateInlineSuggestionsRequest 造请求（带
 *    androidx v1 样式，Monica 靠 UiVersions 校验样式版本）、
 *    onInlineSuggestionsResponse 把建议 inflate 成
 *    InlineContentView 塞进候选区横向条、onCreateCandidatesView
 *    提供这条横向条（微信不用框架候选区，槽位空着）。点击由
 *    框架自理：InlineContentView 的点击会通知系统触发 Slice 里
 *    填充服务的 PendingIntent，模块不碰凭据、不 commitText。
 *
 * 总开关只在系统侧读配置（/sdcard/Download/WeTypeInline/
 * config.txt，读不到默认开）：闸门关了内联会话根本不会建，
 * 输入法侧 hook 自然无事可做，不需要第二处配置读取。
 *
 * 诊断分层（对着查哪层断）：每层各有日志行，统一前缀
 * [WeTypeInline]，走 LSPosed 日志 + 尽力写
 * /sdcard/Download/WeTypeInline/hook.log：
 *   gate installed / gate hit ...      系统侧闸门
 *   ime hooks installed                输入法侧装钩
 *   request built ...                  框架来要请求了
 *   response: n suggestion(s) ...      建议到达并渲染
 *   strip cleared / chip clicked       呈现与交互
 * 全部异常吞掉，绝不崩系统与宿主。
 */
class WeTypeInlineHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[WeTypeInline]"
        private const val WETYPE_PACKAGE = "com.tencent.wetype"
        private val LOG_FILE = File("/sdcard/Download/WeTypeInline/hook.log")

        fun diag(message: String) {
            try {
                XposedBridge.log("$TAG $message")
            } catch (t: Throwable) {
                // ignore
            }
            try {
                synchronized(LOG_FILE) {
                    LOG_FILE.appendText(
                        "${System.currentTimeMillis()} $TAG $message\n"
                    )
                }
            } catch (t: Throwable) {
                // 写失败不影响 hook（输入法进程多半没这个写权限）
            }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            when {
                lpparam.packageName == "android" &&
                    lpparam.processName == "android" ->
                    installSystemGate(lpparam)

                lpparam.packageName == WETYPE_PACKAGE &&
                    lpparam.processName == WETYPE_PACKAGE ->
                    installImeHooks()
            }
        } catch (t: Throwable) {
            diag("handleLoadPackage FAILED: ${t.javaClass.name}: ${t.message}")
        }
    }

    // ---------------- 系统框架侧：内联闸门 ----------------

    @Volatile
    private var gateCacheEnabled = true

    @Volatile
    private var gateCacheTime = 0L

    @Volatile
    private var lastGateLogTime = 0L

    /** 总开关（5 秒缓存）；配置缺失/读不到按开。 */
    private fun gateEnabled(): Boolean {
        val now = System.currentTimeMillis()
        if (now - gateCacheTime > 5_000L) {
            gateCacheTime = now
            gateCacheEnabled = try {
                ConfigStore.readConfig()?.enabled ?: true
            } catch (t: Throwable) {
                true
            }
        }
        return gateCacheEnabled
    }

    private fun installSystemGate(lpparam: XC_LoadPackage.LoadPackageParam) {
        val clazz = XposedHelpers.findClassIfExists(
            "android.view.inputmethod.InputMethodInfo", lpparam.classLoader,
        )
        if (clazz == null) {
            diag("gate FAILED: InputMethodInfo not found")
            return
        }
        // getter：所有「这个输入法支不支持内联」的判定都过这里
        XposedHelpers.findAndHookMethod(
            clazz, "supportsInlineSuggestions",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val pkg = XposedHelpers.callMethod(
                            param.thisObject, "getPackageName",
                        ) as? String
                        if (pkg == WETYPE_PACKAGE && gateEnabled()) {
                            param.result = true
                            val now = System.currentTimeMillis()
                            if (now - lastGateLogTime > 10_000L) {
                                lastGateLogTime = now
                                diag("gate hit: supportsInlineSuggestions(WeType)=true")
                            }
                        }
                    } catch (t: Throwable) {
                        // 放行原逻辑
                    }
                }
            },
        )
        // 构造后翻字段：防有判定直读字段绕开 getter
        XposedBridge.hookAllConstructors(
            clazz,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val pkg = XposedHelpers.callMethod(
                            param.thisObject, "getPackageName",
                        ) as? String
                        if (pkg == WETYPE_PACKAGE) {
                            XposedHelpers.setBooleanField(
                                param.thisObject, "mSupportsInlineSuggestions", true,
                            )
                            diag("gate: InputMethodInfo(WeType) field flipped to true")
                        }
                    } catch (t: Throwable) {
                        // 字段名对不上只记一次也罢，getter 仍是主路径
                    }
                }
            },
        )
        diag("gate installed in system_server (module ${BuildConfig.VERSION_NAME})")
    }

    // ---------------- 输入法侧：请求 / 渲染 ----------------

    private var stripRowRef: WeakReference<LinearLayout>? = null
    private var stripServiceRef: WeakReference<InputMethodService>? = null

    private fun installImeHooks() {
        val ims = InputMethodService::class.java

        XposedHelpers.findAndHookMethod(
            ims, "onCreateCandidatesView",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        if (param.result == null) {
                            val service = param.thisObject as InputMethodService
                            param.result = ensureStrip(service)
                            diag("candidates strip provided via onCreateCandidatesView")
                        }
                    } catch (t: Throwable) {
                        diag("onCreateCandidatesView hook error: ${t.javaClass.name}: ${t.message}")
                    }
                }
            },
        )

        XposedHelpers.findAndHookMethod(
            ims, "onCreateInlineSuggestionsRequest",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val service = param.thisObject as InputMethodService
                        param.result = buildInlineRequest(service)
                    } catch (t: Throwable) {
                        diag("request build FAILED: ${t.javaClass.name}: ${t.message}")
                    }
                }
            },
        )

        XposedHelpers.findAndHookMethod(
            ims, "onInlineSuggestionsResponse", InlineSuggestionsResponse::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val service = param.thisObject as InputMethodService
                        val response = param.args.getOrNull(0) as? InlineSuggestionsResponse
                        if (response != null && renderResponse(service, response)) {
                            param.result = true
                        }
                    } catch (t: Throwable) {
                        diag("response hook error: ${t.javaClass.name}: ${t.message}")
                    }
                }
            },
        )

        XposedHelpers.findAndHookMethod(
            ims, "onStartInputView", EditorInfo::class.java, Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        clearStrip(param.thisObject as InputMethodService, "onStartInputView")
                    } catch (t: Throwable) {
                        // ignore
                    }
                }
            },
        )

        XposedHelpers.findAndHookMethod(
            ims, "onFinishInput",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        clearStrip(param.thisObject as InputMethodService, "onFinishInput")
                    } catch (t: Throwable) {
                        // ignore
                    }
                }
            },
        )

        diag("ime hooks installed in $WETYPE_PACKAGE (module ${BuildConfig.VERSION_NAME})")
    }

    private fun dp(service: InputMethodService, value: Int): Int =
        (value * service.resources.displayMetrics.density).toInt()

    /** 候选区横向条：HorizontalScrollView > LinearLayout（横向）。 */
    private fun ensureStrip(service: InputMethodService): View {
        val existing = stripRowRef?.get()
        val existingService = stripServiceRef?.get()
        if (existing != null && existingService === service && existing.parent != null) {
            return existing.parent as View
        }
        val row = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(service, 8), dp(service, 4), dp(service, 8), dp(service, 4))
        }
        val scroll = HorizontalScrollView(service).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            addView(
                row,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        stripRowRef = WeakReference(row)
        stripServiceRef = WeakReference(service)
        diag("strip created")
        return scroll
    }

    private fun clearStrip(service: InputMethodService, source: String) {
        val row = stripRowRef?.get() ?: return
        if (row.childCount > 0) {
            row.removeAllViews()
            diag("strip cleared ($source)")
        }
        try {
            service.setCandidatesViewShown(false)
        } catch (t: Throwable) {
            // ignore
        }
    }

    /** IME 窗口令牌：内联请求要带上，取不到就留空（记日志）。 */
    private fun hostInputToken(service: InputMethodService): IBinder? {
        try {
            val dialog = XposedHelpers.callMethod(service, "getWindow")
            val window = XposedHelpers.callMethod(dialog, "getWindow")
            val attrs = XposedHelpers.callMethod(window, "getAttributes")
            val token = XposedHelpers.getObjectField(attrs, "token") as? IBinder
            if (token != null) return token
        } catch (t: Throwable) {
            // 继续兜底
        }
        return try {
            val dialog = XposedHelpers.getObjectField(service, "mWindow")
            val window = XposedHelpers.callMethod(dialog, "getWindow")
            val decor = XposedHelpers.callMethod(window, "getDecorView") as? View
            decor?.windowToken
        } catch (t: Throwable) {
            null
        }
    }

    private fun buildInlineRequest(service: InputMethodService): InlineSuggestionsRequest {
        // 样式必须含 androidx v1 模板版本，填充服务（Monica）靠
        // UiVersions 校验；颜色取中性深灰芯片，日夜键盘都可读。
        val chipStyle = ViewStyle.Builder()
            .setBackgroundColor(0xFF3A3A3C.toInt())
            .setPadding(dp(service, 12), 0, dp(service, 12), 0)
            .build()
        val v1Style = InlineSuggestionUi.newStyleBuilder()
            .setChipStyle(chipStyle)
            .setSingleIconChipStyle(chipStyle)
            .setTitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(Color.WHITE)
                    .setTextSize(14f)
                    .build()
            )
            .setSubtitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(0xFFD1D1D6.toInt())
                    .setTextSize(12f)
                    .build()
            )
            .setSingleIconChipIconStyle(
                ImageViewStyle.Builder()
                    .setMaxWidth(dp(service, 24))
                    .setMaxHeight(dp(service, 24))
                    .build()
            )
            .build()
        val styles = UiVersions.newStylesBuilder().addStyle(v1Style).build()
        val spec = InlinePresentationSpec.Builder(
            Size(dp(service, 120), dp(service, 44)),
            Size(dp(service, 420), dp(service, 52)),
            styles,
        ).build()
        val token = hostInputToken(service)
        val builder = InlineSuggestionsRequest.Builder(listOf(spec))
            .setMaxSuggestionCount(6)
            .setSupportedLocales(LocaleList.getDefault())
        if (token != null) {
            builder.setHostInputToken(token)
        }
        diag("request built (hostToken=${token != null})")
        return builder.build()
    }

    /** 把一批建议渲染进候选条；返回是否已消费这批响应。 */
    private fun renderResponse(
        service: InputMethodService,
        response: InlineSuggestionsResponse,
    ): Boolean {
        val suggestions = response.inlineSuggestions
        if (suggestions.isEmpty()) {
            clearStrip(service, "empty response")
            diag("response: 0 suggestion(s), strip hidden")
            return true
        }
        val strip = ensureStrip(service)
        // 框架候选区可能从未被微信启用过：strip 还没挂进候选框
        // 时才交给框架（已挂的重复 set 会触发重挂，没必要）
        if (strip.parent == null) {
            try {
                service.setCandidatesView(strip)
                diag("strip handed to framework via setCandidatesView")
            } catch (t: Throwable) {
                diag("setCandidatesView FAILED: ${t.javaClass.name}: ${t.message}")
            }
        }
        val row = stripRowRef?.get() ?: return false
        row.removeAllViews()
        val height = dp(service, 48)
        val width = dp(service, 280)
        val size = Size(width, height)
        var inflated = 0
        for (suggestion in suggestions) {
            try {
                suggestion.inflate(service, size, service.mainExecutor) { view ->
                    try {
                        view.layoutParams = LinearLayout.LayoutParams(
                            width, height,
                        ).apply {
                            marginEnd = dp(service, 8)
                        }
                        view.setOnClickListener {
                            diag("chip clicked")
                        }
                        row.addView(view)
                    } catch (t: Throwable) {
                        diag("inflate add FAILED: ${t.javaClass.name}: ${t.message}")
                    }
                }
                inflated++
            } catch (t: Throwable) {
                diag("inflate FAILED: ${t.javaClass.name}: ${t.message}")
            }
        }
        try {
            service.setCandidatesViewShown(true)
        } catch (t: Throwable) {
            diag("setCandidatesViewShown FAILED: ${t.javaClass.name}: ${t.message}")
        }
        diag("response: ${suggestions.size} suggestion(s), inflate queued=$inflated, strip shown")
        return true
    }
}
