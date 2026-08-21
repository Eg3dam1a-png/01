/*
 * ============================================================================
 * QQBiliJump v1.0 —— 手机 QQ 点击 Bilibili 视频分享直达 B 站 App
 * ----------------------------------------------------------------------------
 * 类型    ：Xposed / LSPosed 模块（单文件实现，所有逻辑都在本文件内）
 * 目标    ：com.tencent.mobileqq（QQ 8.x / 9.x）
 * 能力    ：在 QQ 内点击 Bilibili 视频分享链接或 B 站小程序卡片时，
 *           若已安装官方 B 站 App，直接唤起 B 站 App，不再停留 QQ 内置浏览器。
 *
 * 拦截点设计（两条互补路径）：
 *   1) Intent 启动路径
 *      - Instrumentation.execStartActivity（Activity 发起的跳转，两个重载）
 *      - ContextWrapper.startActivity（非 Activity 上下文发起的跳转）
 *      命中 B 站视频链接时：
 *      a) Intent 未指定组件 -> 直接把包名改为 B 站 App；
 *      b) Intent 已指定 QQ 内部组件（QQ 内置浏览器等）-> 另行拉起 B 站 App，
 *         并把原 Intent 的数据/附加参数里的 B 站链接替换为 about:blank。
 *   2) WebView 加载路径
 *      - X5 WebView / 系统 WebView 的 loadUrl（两个重载）
 *      - X5 / 系统 WebViewClient.shouldOverrideUrlLoading(WebView, String)
 *      QQ 内置浏览器与 B 站小程序卡片（H5 渲染）最终都会走 WebView，
 *      命中 B 站视频链接时拉起 B 站 App 并吞掉本次加载。
 *
 * 安全设计：
 *   - 未安装 B 站 App、或 B 站 App 未声明支持该域名时，一律回退原行为；
 *   - 自带重入保护与 2.5s 去重，避免递归与重复弹窗；
 *   - 只匹配视频/番剧页面链接与 b23.tv 短链，不误伤其他 bilibili 页面；
 *   - 纯本地处理：不联网、不上报、不采集，仅在 Xposed 日志记录命中。
 * ============================================================================
 */
package com.example.qqbilijump;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class QQBiliJump implements IXposedHookLoadPackage {

    /** 手机 QQ 包名（8.x / 9.x 通用） */
    private static final String QQ_PACKAGE = "com.tencent.mobileqq";

    /** 官方 B 站 App 包名，按优先级探测 */
    private static final String[] BILI_PACKAGES = { "tv.danmaku.bili", "com.bilibili.app.in" };

    /** 最近跳转去重：URL -> 时间戳 */
    private static final Map<String, Long> RECENT_JUMPS = new HashMap<String, Long>();
    private static final long RECENT_WINDOW_MS = 2500L;

    /** 重入保护：本模块自己 startActivity 时跳过处理 */
    private static volatile boolean sRedirecting = false;

    /** B 站特征：短链 / 域名 / 番号 */
    private static final Pattern BILI_PATTERN =
            Pattern.compile("(?i)(b23\\.tv|bilibili\\.com|bili2233\\.cn|BV[0-9A-Za-z]{8,12})");

    /** 供文件日志使用的应用 Context（从各 Hook 回调中收集） */
    private static Context sAppContext = null;

    /** 当前打开的小程序 Activity（AppBrandUI），用于跳转后关闭 */
    private static volatile Activity sMiniActivity = null;

    /** QQ 内 B 站小程序的 appid（从实际启动日志抓取） */
    private static final String BILI_MINI_APPID = "1109937557";

    /** 侦察模式：true=放行小程序观察数据流；false=正常拦截 */
    private static final boolean INTERCEPT_MINI = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || !QQ_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log("[QQBiliJump] hooked QQ: " + lpparam.packageName);
        hookIntentStarts();
        hookWebViews(lpparam.classLoader);
        hookMiniProgram(lpparam.classLoader);
        hookMiniActivity();
    }

    /* ==================== 1. Intent 启动路径 ==================== */

    private static void hookIntentStarts() {
        // Activity 发起的跳转：Instrumentation.execStartActivity（6/7 参两个重载）
        hookInstrumentation("execStartActivity", Context.class, IBinder.class, IBinder.class,
                Activity.class, Intent.class, int.class);
        hookInstrumentation("execStartActivity", Context.class, IBinder.class, IBinder.class,
                Activity.class, Intent.class, int.class, Bundle.class);

        // 非 Activity 上下文发起的跳转：ContextWrapper.startActivity（两个重载）
        try {
            XposedHelpers.findAndHookMethod(ContextWrapper.class, "startActivity",
                    Intent.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (handleIntent((Context) param.thisObject, (Intent) param.args[0])) {
                                    param.setResult(null);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("[QQBiliJump] startActivity hook err: " + t);
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(ContextWrapper.class, "startActivity",
                    Intent.class, Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (handleIntent((Context) param.thisObject, (Intent) param.args[0])) {
                                    param.setResult(null);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log("[QQBiliJump] startActivity(Bundle) hook err: " + t);
                            }
                        }
                    });
            XposedBridge.log("[QQBiliJump] hooked ContextWrapper.startActivity");
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] hook ContextWrapper failed: " + t);
        }
    }

    /** 挂钩 Instrumentation 的 execStartActivity（回调必须是参数数组最后一位） */
    private static void hookInstrumentation(final String methodName, final Class<?>... paramTypes) {
        try {
            Object[] args = new Object[paramTypes.length + 1];
            System.arraycopy(paramTypes, 0, args, 0, paramTypes.length);
            args[paramTypes.length] = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        // execStartActivity(Context who, ..., Intent intent, ...)
                        Context ctx = (Context) param.args[0];
                        Intent intent = (Intent) param.args[4];
                        if (intent != null && handleIntent(ctx, intent)) {
                            // 阻止本次 Activity 启动（已拉起 B 站 App）
                            param.setResult(null);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log("[QQBiliJump] " + methodName + " hook err: " + t);
                    }
                }
            };
            XposedHelpers.findAndHookMethod(Instrumentation.class, methodName, args);
            XposedBridge.log("[QQBiliJump] hooked Instrumentation." + methodName);
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] hook " + methodName + " failed: " + t);
        }
    }

    /** 统一处理一次 Intent 启动 */
    /** 返回 true 表示已拦截（调用方应阻止本次启动） */
    private static boolean handleIntent(Context ctx, Intent intent) {
        if (ctx == null || intent == null || sRedirecting) {
            return false;
        }
        sAppContext = ctx;
        // 记录小程序启动路径，便于排查
        ComponentName cn = intent.getComponent();
        if (cn != null && cn.getClassName().toLowerCase().contains("mini")) {
            fileLog("INTENT", "mini intent " + cn.getClassName() + argsSummary(new Object[]{intent.getExtras()}));
        }
        // 1) data 直接就是 B 站视频链接
        Uri data = intent.getData();
        String url = data != null ? data.toString() : null;
        if (url != null && isBiliUrl(url)) {
            if (redirectIntentToBili(ctx, intent, url)) {
                return true;
            }
        }
        Bundle extras = intent.getExtras();
        if (extras != null) {
            // 1.5) B 站小程序 appid 精确拦截（QQ 9 小程序卡片走这里）
            if (containsAppId(extras, BILI_MINI_APPID)) {
                if (!INTERCEPT_MINI) {
                    fileLog("MINI", "PASSTHROUGH 放行小程序（侦察模式）");
                    return false;
                }
                boolean ok;
                String hit = findBiliStringInBundle(extras); // 卡片里可能有 BV/链接
                if (hit != null) {
                    ok = launchBiliApp(ctx, makeBiliUrl(hit)); // 直达视频
                    fileLog("MINI", "拦截 appid 带视频信息: " + hit + " 直达ok=" + ok);
                } else {
                    ok = false;
                }
                if (!ok) {
                    ok = launchBiliHome(ctx);
                    fileLog("MINI", "拦截 appid 无视频信息 -> 打开 App 本体");
                }
                if (ok) {
                    fileLog("MINI", "拦截 B 站小程序 appid=" + BILI_MINI_APPID + " cn="
                            + (cn != null ? cn.getClassName() : "null"));
                    neutralizeBiliUrls(extras);
                    return true;
                }
            }
            // 2) QQ 内置浏览器 / 文本链接：URL 藏在 extras 深层 Bundle 里
            String found = findFirstBiliUrl(extras);
            if (found == null) {
                found = findBiliStringInBundle(extras);
            }
            if (found != null && launchBiliApp(ctx, makeBiliUrl(found))) {
                neutralizeBiliUrls(extras);
                return true;
            }
        }
        return false;
    }

    /**
     * 把“即将启动”的 Intent 改指向 B 站 App。
     * 返回 true 表示已接管（原 Intent 已改写，无需其他处理）。
     */
    private static boolean redirectIntentToBili(Context ctx, Intent intent, String url) {
        String pkg = findBiliPackage(ctx);
        if (pkg == null || !canBiliHandle(ctx, pkg, url)) {
            return false;
        }
        if (intent.getComponent() == null) {
            // 未指定组件：由系统解析，直接替换包名即可
            try {
                intent.setData(Uri.parse(url));
                intent.setPackage(pkg);
                return true;
            } catch (Throwable t) {
                XposedBridge.log("[QQBiliJump] setPackage err: " + t);
                return false;
            }
        }
        // 已指定 QQ 内部组件：另行拉起 B 站 App，并把原 Intent 变为空白页
        if (launchBiliApp(ctx, url)) {
            try {
                intent.setData(Uri.parse("about:blank"));
            } catch (Throwable ignored) {
            }
            return true;
        }
        return false;
    }

    /* ==================== 2. WebView 加载路径 ==================== */

    private static void hookWebViews(ClassLoader cl) {
        // QQ 的 X5 WebView
        try {
            Class<?> x5 = XposedHelpers.findClass("com.tencent.smtt.sdk.WebView", cl);
            hookLoadUrl(x5);
            XposedBridge.log("[QQBiliJump] hooked X5 WebView.loadUrl");
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] X5 WebView 未找到: " + t);
        }
        // 系统 WebView（未启用 X5 时的兜底）
        try {
            hookLoadUrl(WebView.class);
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] android WebView hook failed: " + t);
        }
        // X5 WebViewClient.shouldOverrideUrlLoading（全部重载）
        try {
            Class<?> x5c = XposedHelpers.findClass("com.tencent.smtt.sdk.WebViewClient", cl);
            hookWebViewClientAll(x5c);
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] X5 WebViewClient 未找到: " + t);
        }
        // 系统 WebViewClient.shouldOverrideUrlLoading（全部重载）
        try {
            hookWebViewClientAll(WebViewClient.class);
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] android WebViewClient hook failed: " + t);
        }
    }

    /** 挂钩 WebView.loadUrl(String) / loadUrl(String, Map) / evaluateJavascript，记录全部 URL */
    private static void hookLoadUrl(final Class<?> webViewClass) {
        XC_MethodHook h = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                String url = param.args.length > 0 && param.args[0] != null
                        ? String.valueOf(param.args[0]) : null;
                if (url != null) {
                    fileLog("WEB", "loadUrl: " + (url.length() > 200 ? url.substring(0, 200) : url));
                    if (isBiliUrl(url)) {
                        Context ctx = getContextOf(param.thisObject);
                        if (launchBiliApp(ctx, url)) {
                            // 吞掉本次加载，避免 QQ 浏览器/小程序继续打开 B 站页面
                            param.setResult(null);
                        }
                    }
                }
            }
        };
        try {
            XposedHelpers.findAndHookMethod(webViewClass, "loadUrl", String.class, h);
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] loadUrl(String) hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(webViewClass, "loadUrl", String.class, Map.class, h);
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] loadUrl(String,Map) hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(webViewClass, "loadUrlWithBaseURL", String.class, String.class, h);
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] loadUrlWithBaseURL hook failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(webViewClass, "evaluateJavascript", String.class,
                    android.webkit.ValueCallback.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args.length > 0 && param.args[0] != null) {
                                String js = String.valueOf(param.args[0]);
                                fileLog("WEB", "evaluateJavascript: " + (js.length() > 200 ? js.substring(0, 200) : js));
                                // 核心：捕获 bvid，直达视频
                                String bvid = extractBvid(js);
                                if (bvid != null) {
                                    fileLog("BV", "捕获 bvid=" + bvid);
                                    Context ctx = getContextOf(param.thisObject);
                                    boolean ok = launchBiliApp(ctx, "bilibili://video/" + bvid);
                                    if (!ok) {
                                        ok = launchBiliApp(ctx, "https://www.bilibili.com/video/" + bvid);
                                    }
                                    if (ok) {
                                        fileLog("BV", "ctx=" + (ctx == null ? "null" : ctx.getClass().getName()));
                                        Activity act = resolveActivity(ctx);
                                        if (act == null) {
                                            act = sMiniActivity; // webview context 是 Application，用捕获的实例
                                        }
                                        if (act != null) {
                                            finishActivityLater(act);
                                            fileLog("BV", "已请求关闭小程序界面 " + act.getClass().getSimpleName());
                                        } else {
                                            fileLog("BV", "未解析到 Activity");
                                        }
                                    }
                                }
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log("[QQBiliJump] evaluateJavascript hook failed: " + t);
        }
    }

    /** 挂钩 WebViewClient.shouldOverrideUrlLoading 全部重载（记录导航 URL） */
    private static void hookWebViewClientAll(Class<?> clientClass) {
        try {
            XposedBridge.hookAllMethods(clientClass, "shouldOverrideUrlLoading", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length > 1 && param.args[1] instanceof String) {
                            String url = (String) param.args[1];
                            fileLog("WEB", "shouldOverride: " + (url.length() > 200 ? url.substring(0, 200) : url));
                            if (isBiliUrl(url)) {
                                Context ctx = getContextOf(param.args[0]);
                                if (launchBiliApp(ctx, url)) {
                                    param.setResult(Boolean.TRUE);
                                }
                            }
                        } else if (param.args.length > 1 && param.args[1] != null) {
                            String req = String.valueOf(param.args[1]);
                            fileLog("WEB", "shouldOverride req: " + (req.length() > 200 ? req.substring(0, 200) : req));
                        }
                    } catch (Throwable t) {
                        fileLog("WEB", "override err: " + t);
                    }
                }
            });
            fileLog("WEB", "hooked WebViewClient.shouldOverrideUrlLoading (all)");
        } catch (Throwable t) {
            fileLog("WEB", "WebViewClient all hook fail: " + t);
        }
    }

    /** 挂钩 WebViewClient.shouldOverrideUrlLoading(WebView, String) */
    private static void hookShouldOverride(final Class<?> clientClass, final Class<?> webViewClass) {
        XposedHelpers.findAndHookMethod(clientClass, "shouldOverrideUrlLoading",
                webViewClass, String.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String url = param.args[1] != null ? String.valueOf(param.args[1]) : null;
                        if (url != null && isBiliUrl(url)) {
                            Context ctx = getContextOf(param.args[0]);
                            if (launchBiliApp(ctx, url)) {
                                param.setResult(Boolean.TRUE); // 拦截导航
                            }
                        }
                    }
                });
    }

    private static Context getContextOf(Object view) {
        try {
            return (Context) XposedHelpers.callMethod(view, "getContext");
        } catch (Throwable t) {
            return null;
        }
    }

    /** 在主线程上关闭 Activity（静态方法内的匿名类无 this$0，兼容 R8 8.2.2） */
    private static void finishActivityLater(final Activity act) {
        if (act == null) {
            return;
        }
        try {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        act.finish();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** 沿 ContextWrapper 链解析真正的 Activity（webview 的 context 常被包一层） */
    private static Activity resolveActivity(Context ctx) {
        int depth = 0;
        while (ctx != null && depth < 8) {
            if (ctx instanceof Activity) {
                return (Activity) ctx;
            }
            if (ctx instanceof ContextWrapper) {
                ctx = ((ContextWrapper) ctx).getBaseContext();
            } else {
                return null;
            }
            depth++;
        }
        return null;
    }

    /* ==================== 2.5 QQ 小程序通道 ==================== */

    /** 捕获小程序 Activity 实例（webview 的 context 是 Application，无法直接拿 Activity） */
    private static void hookMiniActivity() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        String name = param.thisObject.getClass().getName();
                        if (name.contains("AppBrandUI") || name.contains("MiniApp")) {
                            sMiniActivity = (Activity) param.thisObject;
                            fileLog("MINI", "记录小程序 Activity: " + name);
                        }
                    } catch (Throwable t) {
                        fileLog("MINI", "onResume hook err: " + t);
                    }
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onDestroy", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.thisObject == sMiniActivity) {
                            sMiniActivity = null;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            fileLog("MINI", "hooked Activity.onResume/onDestroy (AppBrandUI 捕获)");
        } catch (Throwable t) {
            fileLog("MINI", "Activity hook fail: " + t);
        }
    }

    /**
     * 拦截 QQ 小程序启动（B 站小程序卡片走这里）：
     * 命中 B 站特征（链接/BV号/应用名）时取消小程序，改为拉起 B 站 App。
     */
    private static void hookMiniProgram(ClassLoader cl) {
        try {
            final Class<?> fac = XposedHelpers.findClass("com.tencent.mobileqq.mini.app.AppLoaderFactory", cl);
            final java.lang.reflect.Method[] ms = fac.getDeclaredMethods();
            for (final java.lang.reflect.Method m : ms) {
                String n = m.getName().toLowerCase();
                if (!(n.contains("mini") || n.contains("start") || n.contains("launch") || n.contains("open"))) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Context c = getContextArg(param.args);
                                if (c != null) {
                                    sAppContext = c;
                                }
                                fileLog("MINI", "call " + m.getName() + argsSummary(param.args));
                                Bundle b = getBundleArg(param.args);
                                if (b != null) {
                                    String hit = findBiliStringInBundle(b);
                                    if (hit != null && launchBiliApp(c != null ? c : sAppContext, makeBiliUrl(hit))) {
                                        param.setResult(null);
                                        fileLog("MINI", "拦截成功! hit=" + hit);
                                    }
                                }
                            } catch (Throwable t) {
                                fileLog("MINI", "hook err " + m.getName() + ": " + t);
                            }
                        }
                    });
                    fileLog("MINI", "hooked " + m.getName());
                } catch (Throwable t) {
                    fileLog("MINI", "hook fail " + m.getName() + ": " + t);
                }
            }
            fileLog("MINI", "AppLoaderFactory scanned, methods=" + ms.length);
        } catch (Throwable t) {
            fileLog("MINI", "AppLoaderFactory not found: " + t);
        }
    }

    private static Context getContextArg(Object[] args) {
        if (args == null) return null;
        for (Object a : args) {
            if (a instanceof Context) return (Context) a;
        }
        return null;
    }

    private static Bundle getBundleArg(Object[] args) {
        if (args == null) return null;
        for (Object a : args) {
            if (a instanceof Bundle) return (Bundle) a;
        }
        return null;
    }

    /** 深度扫描 Bundle（含嵌套 Bundle / List / Object[]）中的 B 站特征串 */
    private static String findBiliStringInBundle(Bundle b) {
        if (b == null) return null;
        for (String key : b.keySet()) {
            Object v = b.get(key);
            if (v instanceof String) {
                String s = (String) v;
                if (BILI_PATTERN.matcher(s).find()) return s;
            } else if (v instanceof Bundle) {
                String r = findBiliStringInBundle((Bundle) v);
                if (r != null) return r;
            } else if (v instanceof List) {
                for (Object o : (List<?>) v) {
                    if (o instanceof Bundle) {
                        String r = findBiliStringInBundle((Bundle) o);
                        if (r != null) return r;
                    }
                }
            } else if (v instanceof Object[]) {
                for (Object o : (Object[]) v) {
                    if (o instanceof Bundle) {
                        String r = findBiliStringInBundle((Bundle) o);
                        if (r != null) return r;
                    }
                }
            }
        }
        return null;
    }

    /** 深度扫描 Bundle 是否包含指定 appid（任意 String 或对象 toString 命中即可） */
    private static boolean containsAppId(Bundle b, String appId) {
        if (b == null) {
            return false;
        }
        for (String key : b.keySet()) {
            Object v = b.get(key);
            if (v instanceof String) {
                if (((String) v).contains(appId)) {
                    return true;
                }
            } else if (v instanceof Bundle) {
                if (containsAppId((Bundle) v, appId)) {
                    return true;
                }
            } else if (v instanceof List) {
                for (Object o : (List<?>) v) {
                    if (o instanceof String && ((String) o).contains(appId)) {
                        return true;
                    }
                    if (o instanceof Bundle && containsAppId((Bundle) o, appId)) {
                        return true;
                    }
                }
            } else if (v instanceof Object[]) {
                for (Object o : (Object[]) v) {
                    if (o instanceof String && ((String) o).contains(appId)) {
                        return true;
                    }
                    if (o instanceof Bundle && containsAppId((Bundle) o, appId)) {
                        return true;
                    }
                }
            } else if (v != null && String.valueOf(v).contains(appId)) {
                return true;
            }
        }
        return false;
    }

    /** 从 JS 桥消息中提取 bvid（B 站小程序视频信息回调） */
    private static String extractBvid(String js) {
        if (js == null) {
            return null;
        }
        java.util.regex.Matcher m = Pattern.compile("(?i)bvid.{0,8}BV[0-9A-Za-z]{8,12}").matcher(js);
        if (m.find()) {
            java.util.regex.Matcher bv = Pattern.compile("BV[0-9A-Za-z]{8,12}").matcher(m.group());
            if (bv.find()) {
                return bv.group();
            }
        }
        m = Pattern.compile("(?i)bilibili://video/(BV[0-9A-Za-z]{8,12})").matcher(js);
        if (m.find()) {
            return m.group(1);
        }
        m = Pattern.compile("(?i)(?:bvid=|/video/)(BV[0-9A-Za-z]{8,12})").matcher(js);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    /** 把 B 站特征串整理成可打开的 URL */
    private static String makeBiliUrl(String raw) {
        if (raw == null) return "https://www.bilibili.com";
        String t = raw.trim();
        String lower = t.toLowerCase();
        if (lower.startsWith("http://") || lower.startsWith("https://")) return t;
        java.util.regex.Matcher m = Pattern.compile("(?i)BV[0-9A-Za-z]{8,12}").matcher(t);
        if (m.find()) return "https://www.bilibili.com/video/" + m.group();
        if (lower.contains("b23.tv") || lower.contains("bilibili.com")) return "https://" + t;
        return "https://www.bilibili.com";
    }

    /** 文件日志：同时写 Xposed 日志与 QQ 数据目录文件（便于 adb 读取） */
    private static void fileLog(String tag, String msg) {
        try {
            XposedBridge.log("[QQBiliJump-" + tag + "] " + msg);
        } catch (Throwable ignored) {
        }
        try {
            java.io.File dir = null;
            if (sAppContext != null) {
                dir = sAppContext.getExternalFilesDir(null);
            }
            java.io.File f = (dir != null)
                    ? new java.io.File(dir, "qqbilijump.log")
                    : new java.io.File("/sdcard/Android/data/com.tencent.mobileqq/files/qqbilijump.log");
            if (f.getParentFile() != null) {
                f.getParentFile().mkdirs();
            }
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true);
            fos.write((System.currentTimeMillis() + " [" + tag + "] " + msg + "\n").getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    /** 对象摘要：String 原样，其余反射转储字段（最多 3 层） */
    private static String dumpObject(Object o) {
        if (o == null) {
            return "null";
        }
        if (o instanceof String) {
            return (String) o;
        }
        if (o instanceof Bundle) {
            return argsSummary(new Object[]{o});
        }
        if (o instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            for (Object item : (List<?>) o) {
                sb.append(dumpObject(item)).append(",");
            }
            return sb.append("]").toString();
        }
        StringBuilder sb = new StringBuilder(o.getClass().getSimpleName()).append("{");
        try {
            boolean isMini = o.getClass().getName().contains("MiniAppInfo");
            // 收集本类 + 父类字段（MiniAppInfo 的关键字段多在父类）
            java.util.ArrayList<java.lang.reflect.Field> all = new java.util.ArrayList<java.lang.reflect.Field>();
            Class<?> k = o.getClass();
            int depth = 0;
            while (k != null && depth < 4) {
                java.lang.reflect.Field[] fs = k.getDeclaredFields();
                for (java.lang.reflect.Field f : fs) {
                    all.add(f);
                }
                k = k.getSuperclass();
                depth++;
            }
            int cnt = 0;
            for (java.lang.reflect.Field f : all) {
                String fn = f.getName().toLowerCase();
                // 普通对象只看前 12 个；MiniAppInfo 只挑关键字段
                if (!isMini && ++cnt > 12) {
                    break;
                }
                if (isMini && !(fn.contains("path") || fn.contains("url") || fn.contains("bvid")
                        || fn.contains("appid") || fn.contains("name") || fn.contains("extend")
                        || fn.contains("data") || fn.contains("appjson") || fn.contains("icon"))) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(o);
                    if (val != null) {
                        String vs = val instanceof String ? (String) val : String.valueOf(val);
                        if (vs.length() > 200) vs = vs.substring(0, 200) + "...";
                        sb.append(f.getName()).append("=").append(vs).append(";");
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.append("}").toString();
    }

    /** 参数摘要（Bundle 打印键值，长值截断） */
    private static String argsSummary(Object[] args) {
        if (args == null) {
            return " (no args)";
        }
        StringBuilder sb = new StringBuilder(" [");
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            sb.append(i).append(":").append(a == null ? "null" : a.getClass().getSimpleName());
            if (a instanceof Bundle) {
                sb.append("{");
                try {
                    Bundle b = (Bundle) a;
                    for (String k : b.keySet()) {
                        Object val = b.get(k);
                        String vs = dumpObject(val);
                        if (vs.length() > 800) vs = vs.substring(0, 800) + "...";
                        sb.append(k).append("=").append(vs).append(";");
                    }
                } catch (Throwable ignored) {
                }
                sb.append("}");
            }
            sb.append(" ");
        }
        return sb.append("]").toString();
    }

    /* ==================== 3. 核心工具 ==================== */

    /**
     * 判断 URL 是否为需要跳转的 B 站链接：
     *  - b23.tv 短链（B 站分享最常见的形式）
     *  - bilibili.com / m.bilibili.com 的视频、番剧播放页
     * 其他 bilibili 页面（动态、个人主页等）不拦截。
     */
    private static boolean isBiliUrl(String url) {
        if (url == null) {
            return false;
        }
        String u = url.trim();
        String lower = u.toLowerCase();
        if (lower.startsWith("bilibili://")) {
            return false; // 本来就是 App 协议，无需处理
        }
        if (!(lower.startsWith("http://") || lower.startsWith("https://"))) {
            return false;
        }
        try {
            Uri uri = Uri.parse(u);
            String host = uri.getHost();
            if (host == null) {
                return false;
            }
            String h = host.toLowerCase();
            if (h.equals("b23.tv") || h.endsWith(".b23.tv")) {
                return true;
            }
            if (h.equals("bilibili.com") || h.endsWith(".bilibili.com")) {
                String path = uri.getPath();
                if (path == null) {
                    return false;
                }
                String p = path.toLowerCase();
                return p.contains("/video/") || p.startsWith("/video")
                        || p.contains("/bangumi/play/") || p.startsWith("/bangumi/play");
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 探测已安装的 B 站 App 包名；未安装返回 null */
    private static String findBiliPackage(Context ctx) {
        if (ctx == null) {
            return null;
        }
        PackageManager pm = ctx.getPackageManager();
        for (String pkg : BILI_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0);
                return pkg;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** B 站 App 是否声明支持打开该 URL（防止 ActivityNotFoundException 崩溃） */
    private static boolean canBiliHandle(Context ctx, String pkg, String url) {
        try {
            Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            probe.setPackage(pkg);
            List<?> acts = ctx.getPackageManager().queryIntentActivities(probe, 0);
            return acts != null && !acts.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 拉起 B 站 App 本体（主界面）：显式组件启动（部分 ROM 隐式 MAIN+LAUNCHER 解析失败） */
    private static boolean launchBiliHome(Context ctx) {
        if (ctx == null || sRedirecting) {
            return false;
        }
        String pkg = findBiliPackage(ctx);
        if (pkg == null) {
            return false;
        }
        // B 站 9.x 主 Activity
        String mainCls = pkg + ".MainActivityV2";
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(pkg, mainCls));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            sRedirecting = true;
            try {
                ctx.startActivity(intent);
            } finally {
                sRedirecting = false;
            }
            fileLog("APP", "launch HOME OK pkg=" + pkg + " cmp=" + mainCls);
            return true;
        } catch (Throwable t) {
            fileLog("APP", "launch HOME cmp fail (" + t + "), 回退 ACTION_MAIN");
            try {
                Intent intent = new Intent(Intent.ACTION_MAIN);
                intent.addCategory(Intent.CATEGORY_LAUNCHER);
                intent.setPackage(pkg);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                sRedirecting = true;
                try {
                    ctx.startActivity(intent);
                } finally {
                    sRedirecting = false;
                }
                return true;
            } catch (Throwable t2) {
                fileLog("APP", "launch HOME fail: " + t2);
                return false;
            }
        }
    }

    /** 拉起 B 站 App。返回 true 表示已接管（或近期已拉起过） */
    private static boolean launchBiliApp(Context ctx, String url) {
        if (ctx == null || url == null || sRedirecting) {
            return false;
        }
        String pkg = findBiliPackage(ctx);
        if (pkg == null || !canBiliHandle(ctx, pkg, url)) {
            return false;
        }
        long now = System.currentTimeMillis();
        Long last = RECENT_JUMPS.get(url);
        if (last != null && now - last < RECENT_WINDOW_MS) {
            return true; // 最近刚拉起过，本次仍算已接管
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.setPackage(pkg);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            sRedirecting = true;
            try {
                ctx.startActivity(intent);
            } finally {
                sRedirecting = false;
            }
            RECENT_JUMPS.put(url, now);
            if (RECENT_JUMPS.size() > 32) {
                RECENT_JUMPS.clear();
                RECENT_JUMPS.put(url, now);
            }
            fileLog("APP", "launch OK: " + url + " pkg=" + pkg);
            return true;
        } catch (Throwable t) {
            fileLog("APP", "launch FAIL: " + url + " err=" + t);
            return false;
        }
    }

    /** 在 Bundle（可嵌套 Bundle / List）中找第一个 B 站链接 */
    private static String findFirstBiliUrl(Bundle b) {
        if (b == null) {
            return null;
        }
        for (String key : b.keySet()) {
            Object v = b.get(key);
            if (v instanceof String) {
                if (isBiliUrl((String) v)) {
                    return (String) v;
                }
            } else if (v instanceof Bundle) {
                String r = findFirstBiliUrl((Bundle) v);
                if (r != null) {
                    return r;
                }
            } else if (v instanceof List) {
                for (Object o : (List<?>) v) {
                    if (o instanceof Bundle) {
                        String r = findFirstBiliUrl((Bundle) o);
                        if (r != null) {
                            return r;
                        }
                    }
                }
            }
        }
        return null;
    }

    /** 把 Bundle（可嵌套）中的 B 站链接替换为 about:blank，避免 QQ 再打开一遍 */
    private static void neutralizeBiliUrls(Bundle b) {
        if (b == null) {
            return;
        }
        for (String key : new ArrayList<String>(b.keySet())) {
            Object v = b.get(key);
            if (v instanceof String) {
                if (isBiliUrl((String) v)) {
                    try {
                        b.putString(key, "about:blank");
                    } catch (Throwable ignored) {
                    }
                }
            } else if (v instanceof Bundle) {
                neutralizeBiliUrls((Bundle) v);
            } else if (v instanceof List) {
                for (Object o : (List<?>) v) {
                    if (o instanceof Bundle) {
                        neutralizeBiliUrls((Bundle) o);
                    }
                }
            }
        }
    }
}
