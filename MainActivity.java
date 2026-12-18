package ticker;

import android.app.*;
import android.app.job.*;
import android.appwidget.*;
import android.content.*;
import android.graphics.BitmapFactory;
import android.os.*;
import android.util.Base64;
import android.view.ViewGroup;
import android.webkit.*;
import android.widget.RemoteViews;
import java.io.*;
import java.net.URL;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;
import static android.appwidget.AppWidgetManager.*;
import static android.app.PendingIntent.*;

public final class MainActivity extends Activity {
    static App app;
    static final int FIXED = FLAG_IMMUTABLE | FLAG_UPDATE_CURRENT;
    static final int AUTO = 1, MANUAL = 2;

    public static final class App extends Application {
        final Map<Integer, Runnable> jobs = new ConcurrentHashMap<>();
        final CompletableFuture<WebView> loaded = new CompletableFuture<>();
        SharedPreferences prefs;
        AppWidgetManager home;
        ComponentName provider;
        MutableContextWrapper context;
        WebView view;

        public void onCreate() {
            super.onCreate();
            app = this;
            prefs = getSharedPreferences("quotes", MODE_PRIVATE);
            home = AppWidgetManager.getInstance(this);
            provider = new ComponentName(this, Widgets.class);
            context = new MutableContextWrapper(this);
            view = new WebView(context);
            view.setFitsSystemWindows(true);
            view.getSettings().setJavaScriptEnabled(true);
            view.getSettings().setBlockNetworkLoads(true);
            view.getSettings().setAllowContentAccess(false);
            view.getSettings().setAllowFileAccess(false);
            view.setWebViewClient(new WebViewClient() {
                public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; }
                public void onPageFinished(WebView v, String url) { loaded.complete(v); }
            });
            view.addJavascriptInterface(this, "phone");
            view.loadUrl("file:///android_asset/ticker.html");
        }

        void call(String name, Object... args) {
            String js = name + "(..." + new JSONArray(Arrays.asList(args)) + ")";
            loaded.thenAccept(v -> v.evaluateJavascript(js, null));
        }

        @JavascriptInterface public String read(String key) { return prefs.getString(key, ""); }
        @JavascriptInterface public void write(String key, String value) { prefs.edit().putString(key, value).apply(); }
        @JavascriptInterface public String sizes() {
            Map<String, int[]> result = new HashMap<>();
            for (int id : home.getAppWidgetIds(provider)) {
                Bundle size = home.getAppWidgetOptions(id);
                int width = size.getInt(OPTION_APPWIDGET_MIN_WIDTH, 64);
                int height = size.getInt(OPTION_APPWIDGET_MAX_HEIGHT, 64);
                result.put(String.valueOf(id), new int[]{width, height});
            }
            return new JSONObject(result).toString();
        }

        @JavascriptInterface public void get(int token, String address) {
            CompletableFuture.supplyAsync(() -> {
                try {
                    URL url = new URL(address);
                    if (!url.getProtocol().equals("https")) throw new IOException();
                    HttpsURLConnection c = (HttpsURLConnection)url.openConnection();
                    c.setConnectTimeout(6000);
                    c.setReadTimeout(7000);
                    c.setUseCaches(false);
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/132 Mobile Safari/537.36");
                    try (InputStream in = c.getInputStream()) {
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        for (int n; (n = in.read(buf)) > 0 && bytes.size() < 524288;) bytes.write(buf, 0, n);
                        if (address.endsWith(".png")) return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
                        return bytes.toString("UTF-8");
                    } finally { c.disconnect(); }
                } catch (IOException unavailable) { return ""; }
            }).thenAcceptAsync(result -> call("receive", token, result), getMainExecutor());
        }

        @JavascriptInterface public void schedule(int minutes, long wake, int job) {
            Runnable finish = jobs.remove(job);
            if (finish != null) finish.run();
            if (minutes == 0 || home.getAppWidgetIds(provider).length == 0) {
                getSystemService(JobScheduler.class).cancel(AUTO);
                return;
            }
            long delay = Math.max(minutes * 60000L, wake - System.currentTimeMillis());
            getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(AUTO, new ComponentName(this, Refresh.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).setMinimumLatency(delay).build());
        }

        RemoteViews artwork(String png) {
            RemoteViews card = new RemoteViews(getPackageName(), R.layout.card);
            byte[] pixels = Base64.decode(png, Base64.DEFAULT);
            card.setImageViewBitmap(R.id.art, BitmapFactory.decodeByteArray(pixels, 0, pixels.length));
            return card;
        }

        @JavascriptInterface public void paint(int id, String png, String desc) {
            RemoteViews card = artwork(png);
            Intent open = new Intent(this, MainActivity.class).putExtra(EXTRA_APPWIDGET_ID, id);
            open.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            card.setContentDescription(R.id.price, desc);
            card.setOnClickPendingIntent(R.id.price, getActivity(this, id, open, FIXED));
            for (int button : new int[]{R.id.move, R.id.foot}) {
                String action = button == R.id.move ? "toggle" : "refresh";
                Intent tap = new Intent(this, Widgets.class).setAction(action).putExtra(EXTRA_APPWIDGET_ID, id);
                card.setOnClickPendingIntent(button, getBroadcast(this, id, tap, FIXED));
                card.setContentDescription(button, action);
            }
            home.updateAppWidget(id, card);
        }

        @JavascriptInterface public boolean pin(String spec, String png) {
            Intent callback = new Intent(this, Widgets.class).setAction("pin").putExtra("spec", spec);
            callback.setData(android.net.Uri.parse("ticker:" + UUID.randomUUID()));
            int flags = FLAG_ONE_SHOT | (Build.VERSION.SDK_INT >= 31 ? FLAG_MUTABLE : 0);
            Bundle extras = new Bundle();
            extras.putParcelable(EXTRA_APPWIDGET_PREVIEW, artwork(png));
            return home.isRequestPinAppWidgetSupported() && home.requestPinAppWidget(provider, extras,
                getBroadcast(this, 0, callback, flags));
        }

        @JavascriptInterface public void saved(int id) {
            if (context.getBaseContext() instanceof MainActivity screen)
                screen.runOnUiThread(() -> {
                    screen.setResult(RESULT_OK, new Intent().putExtra(EXTRA_APPWIDGET_ID, id));
                    screen.finish();
                });
        }
    }

    public static final class Widgets extends AppWidgetProvider {
        public void onReceive(Context context, Intent intent) {
            int id = intent.getIntExtra(EXTRA_APPWIDGET_ID, 0);
            String action = intent.getAction();
            if (ACTION_APPWIDGET_DELETED.equals(action)) app.write("widget."+id, "");
            if (ACTION_APPWIDGET_RESTORED.equals(action)) super.onReceive(context, intent);
            if ("refresh".equals(action))
                app.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(MANUAL, new ComponentName(app, Refresh.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setMinimumLatency(0).build());
            else app.call("update", action, id, intent.getStringExtra("spec"));
        }
        public void onRestored(Context context, int[] old, int[] ids) {
            for (int i = 0; i < ids.length; i++) app.write("widget."+ids[i], app.read("widget."+old[i]));
        }
    }

    public static final class Refresh extends JobService {
        public boolean onStartJob(JobParameters job) {
            int id = job.getJobId();
            app.jobs.put(id, () -> jobFinished(job, false));
            app.call("check", id, id == MANUAL);
            return true;
        }
        public boolean onStopJob(JobParameters job) {
            return app.jobs.remove(job.getJobId()) != null;
        }
    }

    protected void onResume() {
        super.onResume();
        app.context.setBaseContext(this);
        setContentView(app.view);
        Intent i = getIntent();
        app.call("openQuote", i.getIntExtra(EXTRA_APPWIDGET_ID, 0),
            ACTION_APPWIDGET_CONFIGURE.equals(i.getAction()));
    }

    protected void onPause() {
        app.call("pause");
        ((ViewGroup)app.view.getParent()).removeView(app.view);
        app.context.setBaseContext(app);
        super.onPause();
    }
}
