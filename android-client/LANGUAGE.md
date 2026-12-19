# Horn AI.Studio 语言包

默认壳层语言是 **简体中文（zh-CN）**。语言包是普通 JSON 文件：

- `app/src/main/assets/lang/zh-CN.json`（默认，空对象）
- `app/src/main/assets/lang/en.json`
- `app/src/main/assets/lang/zh-TW.json`

JSON 的 key 是抽取出的简体中文原文，value 是对应语言。运行时 `Tr` 会优先
读取 App 私有目录 `files/lang/<code>.json`，因此可以在不重新编译 APK 的情况下
覆盖语言包。

切换到 English / 繁體中文 后立即重排界面，选择保存在 SharedPreferences。
目前静态 UI 文案、导航、设置、按钮、对话框标题已接入；少量运行时拼接的
状态/错误文案会回退中文。后续把剩余的动态文案改走 `Tr.t(...)` 即可。

翻译由 `tools/i18n/translate_android.py` 生成；词表源文件是
`tools/i18n/source-zh.json`，翻译结果在 `tools/i18n/translations.json`。
