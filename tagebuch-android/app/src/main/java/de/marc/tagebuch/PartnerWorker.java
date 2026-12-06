package de.marc.tagebuch;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Prüft im Hintergrund (ca. alle 15 Min.), ob der Partner heute geschrieben hat. */
public class PartnerWorker extends Worker {
    private static final String CHANNEL = "partner";
    private static final String[] MOODS = {"😢","😕","😐","🙂","😄","🥰","😂","🤩","🥳","😴","😤","😰","🤒","🙏"};
    static volatile boolean appVisible = false;

    public PartnerWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("partner", Context.MODE_PRIVATE); }

    static boolean isOn(Context c) { return prefs(c).getBoolean("an", true); }

    static void setOn(Context c, boolean on) { prefs(c).edit().putBoolean("an", on).apply(); start(c); }

    /** Sync-Daten aus der App (Server, Schlüssel, Tagebuch-Raum, wer bin ich). */
    static void setSyncInfo(Context c, String json) { prefs(c).edit().putString("sync", json == null ? "" : json).apply(); start(c); }

    static void start(Context c) {
        WorkManager wm = WorkManager.getInstance(c);
        if (!isOn(c) || prefs(c).getString("sync", "").isEmpty()) { wm.cancelUniqueWork("partner"); return; }
        Constraints cons = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        PeriodicWorkRequest req = new PeriodicWorkRequest.Builder(PartnerWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(cons).build();
        wm.enqueueUniquePeriodicWork("partner", ExistingPeriodicWorkPolicy.KEEP, req);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context c = getApplicationContext();
        try {
            String s = prefs(c).getString("sync", "");
            if (!isOn(c) || s.isEmpty()) return Result.success();
            JSONObject cfg = new JSONObject(s);
            String me = cfg.optString("me", "Marc");
            String other = "Luna".equals(me) ? "Marc" : "Luna";
            String today = Reminder.today();
            String url = cfg.getString("u").replaceAll("/+$", "") + "/rest/v1/eintraege?select=id,data"
                    + "&room=eq." + URLEncoder.encode(cfg.getString("r"), "UTF-8")
                    + "&deleted=eq.false"
                    + "&data-%3E%3Ewho=eq." + URLEncoder.encode(other, "UTF-8")
                    + "&data-%3E%3Edate=eq." + today
                    + "&limit=5";
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(15000);
            h.setReadTimeout(20000);
            String key = cfg.getString("k");
            h.setRequestProperty("apikey", key);
            if (key.startsWith("eyJ")) h.setRequestProperty("Authorization", "Bearer " + key);
            h.setRequestProperty("x-room", cfg.getString("r"));
            h.setRequestProperty("Accept", "application/json");
            if (h.getResponseCode() != 200) return Result.success();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = h.getInputStream()) {
                byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            }
            JSONArray rows = new JSONArray(buf.toString("UTF-8"));
            // schon gemeldete Einträge von heute merken
            SharedPreferences p = prefs(c);
            Set<String> seen = new HashSet<>();
            if (today.equals(p.getString("tag", ""))) {
                String ids = p.getString("ids", "");
                if (!ids.isEmpty()) seen.addAll(Arrays.asList(ids.split(",")));
            }
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                String id = row.getString("id");
                if (seen.contains(id)) continue;
                seen.add(id);
                if (!appVisible) notify(c, other, row.optJSONObject("data"));
            }
            p.edit().putString("tag", today).putString("ids", android.text.TextUtils.join(",", seen)).apply();
        } catch (Exception ignored) { }
        return Result.success();
    }

    static void notify(Context c, String other, JSONObject d) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Partner hat geschrieben", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("Meldet sich, wenn dein Partner einen Eintrag gemacht hat");
            nm.createNotificationChannel(ch);
        }
        StringBuilder moods = new StringBuilder();
        String text = "";
        if (d != null) {
            JSONArray m = d.optJSONArray("moods");
            if (m != null) for (int i = 0; i < m.length(); i++) { int k = m.optInt(i, -1); if (k >= 0 && k < MOODS.length) moods.append(MOODS[k]); }
            else if (!d.isNull("mood")) { int k = d.optInt("mood", -1); if (k >= 0 && k < MOODS.length) moods.append(MOODS[k]); }
            text = d.optString("text", "");
        }
        if (text.length() > 120) text = text.substring(0, 117) + "…";
        String body = (moods.length() > 0 ? moods + " " : "") + (text.isEmpty() ? "Schau mal rein 💛" : text);
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 3, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_notif)
                .setColor(0xFFD0587E)
                .setContentTitle("💛 " + other + " hat heute geschrieben")
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setAutoCancel(true);
        try { nm.notify(8, b.build()); } catch (SecurityException ignored) { }
    }
}
