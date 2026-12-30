package snadworm.burrow;

import android.Manifest;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Burrow's own page. */
public class Main extends Web {
    private static final int VPN = 2;
    private static final String PAGE = "http://127.0.0.1:47880/";
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean shown, front;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
        web.setWebViewClient(new WebViewClient() { // this screen can sign in to Burrow, so it never shows any other page
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return !r.getUrl().toString().startsWith(PAGE); }
        });
        web.addJavascriptInterface(new Phone(), "phone");
    }

    @Override protected void onStart() {
        super.onStart();
        front = true;
        Burrow.wake(this);
        look();
    }

    @Override protected void onStop() {
        front = false;
        main.removeCallbacksAndMessages(null);
        super.onStop();
    }

    /** Shows the page once Burrow answers, and again after it had stopped. */
    private void look() {
        if (!front || isDestroyed()) return;
        if (Burrow.awake && !shown) web.loadUrl(PAGE);
        if (!Burrow.awake && !Burrow.trouble.isEmpty()) {
            Toast.makeText(this, Burrow.trouble, Toast.LENGTH_LONG).show();
            Burrow.trouble = "";
        }
        if (shown && !Burrow.awake && !Burrow.settings(this).getBoolean("run", false)) { // the owner chose Stop Burrow
            finishAndRemoveTask();
            return;
        }
        shown = Burrow.awake;
        main.postDelayed(this::look, shown ? 500 : 300);
    }

    @Override protected void onActivityResult(int what, int result, Intent data) {
        super.onActivityResult(what, result, data);
        if (what == VPN) saveVpn(result == RESULT_OK);
    }

    private void saveVpn(boolean on) {
        Burrow.settings(this).edit().putBoolean("vpn", on).apply();
        Burrow.wake(this);
        web.postDelayed(() -> web.evaluateJavascript("drawn = ''; refresh()", null), 500);
    }

    private static String save(String name, byte[] data) {
        File folder = Burrow.folder();
        folder.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(folder, new File(name).getName()))) {
            out.write(data);
            return name + " is in Downloads, in the folder Burrow.";
        } catch (IOException e) {
            return "The sand swallowed the file. It could not be saved: " + e.getMessage();
        }
    }

    /** What the page can ask of the phone. */
    private class Phone {
        @JavascriptInterface public String key() { return Burrow.key; }
        @JavascriptInterface public boolean vpn() { return Burrow.vpn; }
        @JavascriptInterface public String save(String name, String text) { return Main.save(name, text.getBytes(StandardCharsets.UTF_8)); }

        @JavascriptInterface public void setVpn(boolean on) {
            runOnUiThread(() -> {
                Intent ask = on ? VpnService.prepare(Main.this) : null;
                if (ask != null) startActivityForResult(ask, VPN);
                else saveVpn(on);
            });
        }

        @JavascriptInterface public boolean open(String url) {
            if (!Burrow.vpn) return false;
            startActivity(new Intent(Main.this, Viewer.class).putExtra("url", url));
            return true;
        }

        @JavascriptInterface public String certificate() {
            try {
                String text = Main.save("burrow-ca.crt", Files.readAllBytes(new File(getFilesDir(), "burrow/burrow-ca.crt").toPath()));
                startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
                return text + " Android's security settings are open: look for Install a certificate, then CA certificate, and choose it.";
            } catch (IOException e) {
                return "No seal yet. The certificate could not be read: " + e.getMessage();
            }
        }
    }
}
