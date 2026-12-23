package com.xinhaoshaobin.app.publicedition;

import android.app.Activity;
import android.os.Bundle;
import android.graphics.Bitmap;
import android.net.http.SslError;
import android.view.ViewGroup;
import android.webkit.*;
import android.widget.*;

/** Official public speed test, with no native bridge or embedded credentials. */
public final class SpeedTestActivity extends Activity {
    private WebView web;
    private TextView status;
    private ProgressBar progress;
    private boolean failed;
    private String current = SpeedTestPolicy.HOME;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_app);
        LinearLayout bar = Ui.horizontal(this);
        bar.setBackgroundResource(R.drawable.bg_header);
        int pad = Ui.dp(this, 8);
        bar.setPadding(pad, pad, pad, pad);
        bar.addView(Ui.chipGhost(this, "返回", v -> onBackPressed()));
        TextView title = Ui.text(this, "  网速测试", 16, Ui.color(this, R.color.accent));
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(Ui.chipGhost(this, "重新加载", v -> web.loadUrl(current)));
        root.addView(bar);
        status = Ui.text(this, "", 11, Ui.color(this, R.color.text));
        status.setPadding(pad, pad, pad, pad);
        status.setText("官方测速页面；测速会消耗流量，请在页面中自行开始。需要最新 Android System WebView。");
        root.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        root.addView(progress);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setGeolocationEnabled(false);
        if (android.os.Build.VERSION.SDK_INT >= 26) s.setSafeBrowsingEnabled(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int value) { progress.setProgress(value); }
            @Override public void onPermissionRequest(PermissionRequest request) { request.deny(); }
            @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                cb.invoke(origin, false, false);
            }
        });
        web.setWebViewClient(new WebViewClient() {
            private boolean navigate(String raw) {
                String safe = SpeedTestPolicy.trustedNavigation(raw);
                if (safe == null) {
                    status.setText("已阻止非官方或不安全的页面导航。");
                    return true;
                }
                if (!safe.equals(raw)) { web.loadUrl(safe); return true; }
                current = safe; return false;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return request.isForMainFrame() ? navigate(request.getUrl().toString()) : false;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) { return navigate(url); }
            @Override public void onPageStarted(WebView view, String url, Bitmap icon) {
                String safe = SpeedTestPolicy.trustedNavigation(url);
                if (safe != null) current = safe;
                failed = false; progress.setVisibility(android.view.View.VISIBLE);
                status.setText("正在加载官方测速页面…");
            }
            @Override public void onPageFinished(WebView view, String url) {
                progress.setVisibility(android.view.View.GONE);
                if (!failed) status.setText("测速由中国科学技术大学页面提供；会消耗流量。验证或加载失败时请更新 WebView、检查网络后重试。");
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError error) {
                if (req.isForMainFrame()) showFailure();
            }
            @Override public void onReceivedHttpError(WebView view, WebResourceRequest req, WebResourceResponse response) {
                if (req.isForMainFrame()) showFailure();
            }
            @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel(); showFailure();
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        web.loadUrl(current);
    }
    private void showFailure() {
        failed = true; progress.setVisibility(android.view.View.GONE);
        status.setText("页面加载失败：请检查网络、系统时间、证书和 WebView 版本，点击重新加载。不会忽略证书错误。");
    }
    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else super.onBackPressed();
    }
    @Override protected void onPause() { if (web != null) web.onPause(); super.onPause(); }
    @Override protected void onResume() { super.onResume(); if (web != null) web.onResume(); }
    @Override protected void onDestroy() {
        if (web != null) {
            web.stopLoading(); web.setWebChromeClient(null); web.setWebViewClient(null);
            ((ViewGroup)web.getParent()).removeView(web); web.removeAllViews(); web.destroy(); web = null;
        }
        super.onDestroy();
    }
}
