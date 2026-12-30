package snadworm.burrow;

import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.webkit.SslErrorHandler;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;

/** Shows a service. Its certificate is accepted only if this phone's own Burrow made it for exactly this address. */
public class Viewer extends Web {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        web.setWebViewClient(new WebViewClient() {
            @Override public void onReceivedSslError(WebView v, SslErrorHandler answer, SslError error) {
                if (ours(error)) answer.proceed(); else answer.cancel();
            }
        });
        if (saved == null) web.loadUrl(getIntent().getStringExtra("url")); else web.restoreState(saved);
    }

    private boolean ours(SslError error) {
        try {
            String host = Uri.parse(error.getUrl()).getHost();
            X509Certificate shown = error.getCertificate().getX509Certificate();
            byte[] file = Files.readAllBytes(new File(getFilesDir(), "burrow/burrow-ca.crt").toPath());
            X509Certificate ca = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(file));
            shown.checkValidity();
            shown.verify(ca.getPublicKey());
            for (List<?> name : shown.getSubjectAlternativeNames()) {
                if (host != null && host.endsWith(".scales") && host.equals(name.get(1))) return true;
            }
        } catch (Exception ignored) { } // anything unclear is a no
        return false;
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else super.onBackPressed();
    }
}
