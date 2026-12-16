package com.hunterquest.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONObject;

import java.util.Iterator;

/** เก็บรายการแจ้งเตือนไว้ในเครื่อง และตั้งปลุกกับ AlarmManager (ตั้งใหม่ได้หลังรีสตาร์ทเครื่อง) */
final class ReminderStore {
    private static final String PREFS = "reminders";
    static final long DAY = 24L * 60 * 60 * 1000;

    private ReminderStore() {}

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static void schedule(Context c, int id, long at, String title, String body, boolean daily) {
        try {
            JSONObject o = new JSONObject();
            o.put("at", at); o.put("title", title); o.put("body", body); o.put("daily", daily);
            prefs(c).edit().putString(String.valueOf(id), o.toString()).apply();
        } catch (Exception ignored) {}
        setAlarm(c, id, nextTime(at, daily));
    }

    static void cancel(Context c, int id) {
        prefs(c).edit().remove(String.valueOf(id)).apply();
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(pending(c, id));
    }

    static JSONObject get(Context c, int id) {
        try {
            String s = prefs(c).getString(String.valueOf(id), null);
            return s == null ? null : new JSONObject(s);
        } catch (Exception e) { return null; }
    }

    /** หลังแจ้งเตือนแล้ว: ถ้าเป็นรายวันให้ตั้งรอบถัดไป ถ้าไม่ใช่ให้ลบทิ้ง */
    static void afterFired(Context c, int id) {
        JSONObject o = get(c, id);
        if (o == null) return;
        if (o.optBoolean("daily")) {
            long next = nextTime(o.optLong("at"), true);
            try { o.put("at", next); } catch (Exception ignored) {}
            prefs(c).edit().putString(String.valueOf(id), o.toString()).apply();
            setAlarm(c, id, next);
        } else {
            prefs(c).edit().remove(String.valueOf(id)).apply();
        }
    }

    static void rescheduleAll(Context c) {
        Iterator<String> it = prefs(c).getAll().keySet().iterator();
        long now = System.currentTimeMillis();
        while (it.hasNext()) {
            String k = it.next();
            try {
                int id = Integer.parseInt(k);
                JSONObject o = get(c, id);
                if (o == null) continue;
                long at = o.optLong("at");
                boolean daily = o.optBoolean("daily");
                if (!daily && at < now - 60000) { // แจ้งเตือนที่เลยเวลาไปแล้วระหว่างปิดเครื่อง → แจ้งทันที
                    setAlarm(c, id, now + 5000);
                } else {
                    setAlarm(c, id, nextTime(at, daily));
                }
            } catch (Exception ignored) {}
        }
    }

    static long nextTime(long at, boolean daily) {
        long now = System.currentTimeMillis();
        if (!daily) return at;
        while (at <= now) at += DAY;
        return at;
    }

    private static PendingIntent pending(Context c, int id) {
        Intent i = new Intent(c, ReminderReceiver.class);
        i.putExtra("id", id);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getBroadcast(c, id, i, flags);
    }

    private static void setAlarm(Context c, int id, long at) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = pending(c, id);
        try {
            boolean exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        }
    }
}
