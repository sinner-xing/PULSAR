package dev.pulsar.home;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Let the same Guangya web client that signed in renew its own session. */
final class GuangyaSession extends WebViewClient {
    private static final String HOME = CloudAccountConfig.webLoginUrl(CloudAccountConfig.PROVIDER_GUANGYA);
    static final String READ =
        "(()=>{if(location.origin!=='https://www.guangyapan.com')return null;"
        + "let token='',refresh='';for(const st of [localStorage,sessionStorage])for(let i=0;i<st.length;i++){"
        + "const k=st.key(i);if(!/token|cred|auth|user/i.test(k))continue;"
        + "const v=st.getItem(k);if(!v)continue;if(!v.trim().startsWith('{')){"
        + "if(/^(authorToken|access_token|token)$/i.test(k))token=v.replace(/^\"|\"$/g,'');"
        + "if(/^refresh_token$/i.test(k))refresh=v.replace(/^\"|\"$/g,'');continue;}"
        + "const a=JSON.parse(v);const at=a.access_token||a.accessToken;"
        + "if(at)return {access:at,refresh:a.refresh_token||a.refreshToken||'',sub:a.sub||''};}"
        + "return token?{access:token,refresh,sub:''}:null;})()";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final CompletableFuture<CloudAccountConfig> result = new CompletableFuture<>();
    private final CloudAccountConfig previous;
    private WebView page;

    private GuangyaSession(CloudAccountConfig previous) { this.previous = previous; }

    // Subject is a local account-matching hint only. The file API validates the new bearer.
    static String subject(String token) throws IOException {
        String[] parts = token.split("\\.");
        if (parts.length != 3) return "";
        try {
            byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
            return new JSONObject(new String(payload, StandardCharsets.UTF_8)).optString("sub", "");
        } catch (IllegalArgumentException | JSONException e) {
            throw new IOException("无法核对光鸭账号，请重新保存网页登录", e);
        }
    }

    static void bind(Context context, CloudAccountConfig account) {
        if (!CloudAccountConfig.PROVIDER_GUANGYA.equals(account.provider)) return;
        Context app = context.getApplicationContext();
        account.saveGuangya = renewed -> CloudAccountConfig.upsert(app, renewed);
        account.renewGuangya = expired -> {
            synchronized (GuangyaSession.class) {
                CloudAccountConfig saved = CloudAccountConfig.findById(app, expired.id);
                if (saved == null) throw new IOException("光鸭账号已移除");
                if (!saved.accessToken.equals(expired.accessToken)) return saved;
                if (saved.guangyaSubject.isEmpty() && saved.refreshToken.isEmpty() && subject(saved.accessToken).isEmpty())
                    throw new IOException("光鸭令牌无效 (117)，请在平板通过内置网页重新保存登录");
                return new GuangyaSession(saved).renew(app);
            }
        };
    }

    private CloudAccountConfig renew(Context app) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IOException("光鸭续期不能阻塞主线程");
        main.post(() -> open(app));
        try {
            return result.get(15, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IOException("光鸭网页未更新令牌，请在平板重新保存网页登录", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("光鸭续期已中断",e);
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(),e.getCause());
        } finally {
            result.cancel(false);
            main.post(() -> {
                main.removeCallbacksAndMessages(null);
                if (page != null) page.destroy();
            });
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void open(Context app) {
        if (result.isDone()) return;
        try {
            page = new WebView(app);
            page.getSettings().setJavaScriptEnabled(true);
            page.getSettings().setDomStorageEnabled(true);
            page.getSettings().setUserAgentString(CloudDriveClient.UA_DESKTOP);
            CookieManager.getInstance().setAcceptThirdPartyCookies(page,true);
            page.setWebViewClient(this);
            page.loadUrl(HOME);
        } catch (RuntimeException e) {
            result.completeExceptionally(new IOException("光鸭网页登录页启动失败", e));
        }
    }

    @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
        if (request.isForMainFrame())
            result.completeExceptionally(new IOException("光鸭网页登录页加载失败 ("+error.getErrorCode()+")"));
    }

    @Override public void onPageFinished(WebView view, String url) {
        if (!result.isDone() && url.startsWith(HOME)) read();
    }

    static void applyWebLogin(CloudAccountConfig target, String raw, boolean renewal) throws IOException, JSONException {
        JSONObject tokens = new JSONObject(raw);
        String access = tokens.getString("access");
        String refresh = tokens.getString("refresh");
        String nextId = tokens.optString("sub","");
        if (access.isEmpty()) throw new IOException("未取得光鸭访问令牌");
        if (nextId.isEmpty()) nextId = subject(access);
        if (renewal) {
            String id = target.guangyaSubject.isEmpty() ? subject(target.accessToken) : target.guangyaSubject;
            if (id.isEmpty() ? refresh.isEmpty() || !refresh.equals(target.refreshToken) : !id.equals(nextId))
                throw new IOException("光鸭网页与已保存账号不匹配，请在平板重新保存网页登录");
        }
        target.accessToken = access;
        target.refreshToken = refresh;
        target.guangyaSubject = nextId;
    }

    private void read() {
        if (result.isDone()) return;
        page.evaluateJavascript(READ, raw -> {
            if (result.isDone()) return;
            try {
                if (raw == null || "null".equals(raw)) {
                    main.postDelayed(this::read, 400);
                    return;
                }
                if (new JSONObject(raw).getString("access").equals(previous.accessToken)) {
                    main.postDelayed(this::read, 400);
                    return;
                }
                applyWebLogin(previous,raw,true);
                String cookie = CookieManager.getInstance().getCookie(HOME);
                previous.cookie = cookie == null ? "" : cookie;
                result.complete(previous);
            } catch (JSONException e) {
                result.completeExceptionally(new IOException("光鸭网页登录数据格式异常", e));
            } catch (IOException e) {
                result.completeExceptionally(e);
            }
        });
    }
}
