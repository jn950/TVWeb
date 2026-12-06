# 保留 @JavascriptInterface 注解的方法。
# 这些方法运行期仅由注入的 JS 按名字调用（bridge.onChannels / onPlaying …），
# 静态分析看不到引用，默认会被 R8 删除或改名，导致网页回调失效。
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
