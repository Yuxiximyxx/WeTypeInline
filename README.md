# WeTypeInline — 微信输入法内联填充

LSPosed 模块：给微信输入法（com.tencent.wetype）补上 Android 内联自动填充（Inline Autofill），让 Monica 等填充服务的建议显示在输入法候选区，点一下即填充。

## 原理

微信输入法的服务声明（input-method XML）里没有 `supportsInlineSuggestions`，系统侧闸门关闭；其 IME 服务也未实现内联回调。本模块双进程补齐，全走框架类：

1. **系统框架（system_server）**：hook `InputMethodInfo`，把微信输入法的内联支持标志置真（getter + 字段双保险，受总开关门控）。
2. **微信输入法进程**：hook 框架 `InputMethodService` 的 `onCreateInlineSuggestionsRequest`（造带 androidx v1 样式的请求）、`onInlineSuggestionsResponse`（把建议 inflate 进候选区横向条）、`onCreateCandidatesView`（提供横向条；微信不用框架候选区，槽位空着）。

建议内容由填充服务生成、点击由框架触发其 PendingIntent 完成填充，模块不接触凭据。

## 使用

1. LSPosed 勾选作用域：**系统框架** + **微信输入法**；
2. 软重启一次（让 system_server 加载系统侧 hook）；
3. 填充服务（如 Monica）设为系统自动填充服务并打开「内嵌建议」。

总开关在设置页，配置落盘 `/sdcard/Download/WeTypeInline/config.txt`，缺失默认开。诊断日志：LSPosed 日志搜 `[WeTypeInline]`。

适配：微信输入法 4.0.1（versionCode 59201）。传统 Xposed API，设置界面 Miuix-KMP。
