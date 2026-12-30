package snadworm.burrow;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;

/** A screen with a web page that can also ask for a file. */
abstract class Web extends Activity {
    private static final int FILE = 1;
    protected WebView web;
    private ValueCallback<Uri[]> waiting;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> result, FileChooserParams what) {
                if (waiting != null) waiting.onReceiveValue(null);
                waiting = result;
                try {
                    startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), FILE);
                } catch (Exception e) {
                    waiting = null;
                    return false;
                }
                return true;
            }
        });
        setContentView(web);
    }

    @Override protected void onActivityResult(int what, int result, Intent data) {
        super.onActivityResult(what, result, data);
        if (what == FILE && waiting != null) {
            waiting.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
            waiting = null;
        }
    }

    @Override protected void onDestroy() {
        web.destroy();
        super.onDestroy();
    }
}
