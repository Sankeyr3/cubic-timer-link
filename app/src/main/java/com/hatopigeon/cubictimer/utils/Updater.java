package com.hatopigeon.cubictimer.utils;

import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import com.afollestad.materialdialogs.MaterialDialog;
import com.hatopigeon.cubicify.BuildConfig;
import com.hatopigeon.cubicify.R;
import com.hatopigeon.cubictimer.activity.MainActivity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * When the app is opened, looks for a newer release on GitHub and offers to download and install it.
 */
public final class Updater {
    static final String LATEST = "https://api.github.com/repos/Sankeyr3/cubic-timer-link/releases/latest";
    private static final int RETRY_MS = 3000;

    /** A published release. */
    static final class Release {
        final String version, apk;

        private Release(String version, String apk) {
            this.version = version;
            this.apk = apk;
        }

        /** Reads the answer of GitHub. Null if the release has no APK. */
        static Release parse(String json) throws JSONException {
            JSONObject release = new JSONObject(json);
            JSONArray assets = release.getJSONArray("assets");
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                if (asset.getString("name").endsWith(".apk")) {
                    return new Release(release.getString("tag_name").replaceFirst("^[vV]", ""),
                            asset.getString("browser_download_url"));
                }
            }
            return null;
        }
    }

    private Updater() {
    }

    public static void check(MainActivity activity) {
        if (BuildConfig.DEBUG) return;
        new Thread(() -> {
            try (Response response = new OkHttpClient().newCall(new Request.Builder().url(LATEST)
                    .header("Accept", "application/vnd.github+json").build()).execute()) {
                if (!response.isSuccessful() || response.body() == null) return;
                Release release = Release.parse(response.body().string());
                if (release == null || compare(release.version, BuildConfig.VERSION_NAME) <= 0) return;
                new Handler(Looper.getMainLooper()).post(() -> offer(activity, release));
            } catch (Exception ignored) {
                // Without connection, or with an answer that is not the expected one: the next time.
            }
        }).start();
    }

    /** Shows the new version, but never during a solve. */
    private static void offer(MainActivity activity, Release release) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (activity.isTimerBusy()) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> offer(activity, release), RETRY_MS);
            return;
        }
        ThemeUtils.roundAndShowDialog(activity, new MaterialDialog.Builder(activity)
                .title(activity.getString(R.string.update_title, release.version))
                .positiveText(R.string.update_button)
                .negativeText(R.string.update_later)
                .onPositive((dialog, which) -> download(activity.getApplicationContext(), release))
                .build());
    }

    private static void download(Context context, Release release) {
        DownloadManager manager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
        long id = manager.enqueue(new DownloadManager.Request(Uri.parse(release.apk))
                .setTitle(context.getString(R.string.app_name) + " " + release.version)
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS,
                        "CubicTimerLink-" + release.version + ".apk"));
        Toast.makeText(context, R.string.update_downloading, Toast.LENGTH_SHORT).show();
        ContextCompat.registerReceiver(context, new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return;
                context.unregisterReceiver(this);
                try {
                    // The address is null if the download has failed.
                    Uri apk = manager.getUriForDownloadedFile(id);
                    if (apk == null) throw new IllegalStateException();
                    context.startActivity(new Intent(Intent.ACTION_VIEW)
                            .setDataAndType(apk, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (RuntimeException e) {
                    Toast.makeText(context, R.string.update_failed, Toast.LENGTH_LONG).show();
                }
            }
        }, new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED);
    }

    /** Compares all the numbers of two versions: 3.9.0-link10 is newer than 3.9.0-link9. */
    static int compare(String x, String y) {
        Matcher a = Pattern.compile("\\d+").matcher(x), b = Pattern.compile("\\d+").matcher(y);
        while (true) {
            boolean hasA = a.find(), hasB = b.find();
            if (!hasA && !hasB) return 0;
            int result = Integer.compare(hasA ? Integer.parseInt(a.group()) : 0,
                    hasB ? Integer.parseInt(b.group()) : 0);
            if (result != 0) return result;
        }
    }
}
