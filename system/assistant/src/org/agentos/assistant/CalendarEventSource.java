package org.agentos.assistant;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.UserManager;
import android.provider.CalendarContract;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The `calendar` proactive event source: reads upcoming instances from the system calendar provider
 * (the Assistant already holds READ_CALENDAR) and publishes each meeting once as it comes within 15
 * minutes. Runs on boot, unlock, update, clock changes and its own alarm; it keeps no state of its own
 * because the task service deduplicates by event ID and start time.
 */
public final class CalendarEventSource extends BroadcastReceiver {
    static final String SCAN = "org.agentos.assistant.CALENDAR_EVENT_SCAN";
    private static final String TAG = "TakuEvents";
    private static final String[] INSTANCE = {
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.TITLE, CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ORGANIZER, CalendarContract.Instances.CALENDAR_ID, CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
            CalendarContract.Instances.SELF_ATTENDEE_STATUS};
    private static final String[] ATTENDEE = {
            CalendarContract.Attendees.ATTENDEE_NAME, CalendarContract.Attendees.ATTENDEE_EMAIL, CalendarContract.Attendees.ATTENDEE_STATUS};

    @Override public void onReceive(Context context, Intent intent) {
        PendingResult pending = goAsync();
        Context app = context.getApplicationContext();
        new Thread(() -> {
            try { scan(app); }
            catch (Exception failure) { Log.w(TAG, "Calendar event scan failed", failure); }
            finally { pending.finish(); }
        }, "calendar-events").start();
    }

    static void scan(Context context) {
        long now = System.currentTimeMillis();
        UserManager users = context.getSystemService(UserManager.class);
        if (users != null && !users.isUserUnlocked()) return;
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            schedule(context, now + CalendarEventWindow.MAX_SLEEP_MS);
            return;
        }
        List<CalendarEventWindow.Instance> upcoming = new ArrayList<>();
        Uri.Builder range = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(range, now - 60_000);
        ContentUris.appendId(range, now + CalendarEventWindow.LOOKAHEAD_MS);
        try (Cursor row = context.getContentResolver().query(range.build(), INSTANCE, CalendarContract.Instances.VISIBLE + "=1", null,
                CalendarContract.Instances.BEGIN + " ASC")) {
            while (row != null && row.moveToNext()) {
                CalendarEventWindow.Instance instance = new CalendarEventWindow.Instance(row.getLong(0), row.getLong(1), row.getInt(3) != 0,
                        row.getInt(9) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED);
                upcoming.add(instance);
                if (!CalendarEventWindow.due(instance, now)) continue;
                JSONObject fields = new JSONObject().put("eventId", instance.eventId()).put("begin", instance.begin()).put("end", row.getLong(2))
                        .put("allDay", instance.allDay()).put("title", text(row, 4)).put("location", text(row, 5)).put("organizer", text(row, 6))
                        .put("calendarId", row.getLong(7)).put("calendarName", text(row, 8)).put("attendees", attendees(context, instance.eventId()));
                publish(fields);
            }
        } catch (Exception unavailable) {
            Log.w(TAG, "Calendar provider unavailable", unavailable);
        }
        schedule(context, CalendarEventWindow.nextScan(upcoming, now));
    }

    private static void publish(JSONObject fields) {
        try {
            NativeClient.exchange(new JSONObject().put("op", "proactiveEventSource").put("producer", "org.agentos.assistant")
                    .put("source", "calendar").put("fields", fields), 10_000);
        } catch (Exception failure) {
            // The next scan inside the window retries; the task service drops the repeat if this one landed.
            Log.w(TAG, "Calendar event not published: " + failure.getMessage());
        }
    }

    private static JSONArray attendees(Context context, long eventId) {
        JSONArray out = new JSONArray();
        try (Cursor row = CalendarContract.Attendees.query(context.getContentResolver(), eventId, ATTENDEE)) {
            while (row != null && row.moveToNext() && out.length() < 50) {
                int status = row.getInt(2);
                out.put(new JSONObject().put("name", text(row, 0)).put("email", text(row, 1)).put("status",
                        status == CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED ? "accepted"
                                : status == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED ? "declined"
                                : status == CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE ? "tentative" : "none"));
            }
        } catch (Exception unavailable) {
            Log.w(TAG, "Calendar attendees unavailable", unavailable);
        }
        return out;
    }

    private static String text(Cursor row, int column) {
        return row.isNull(column) ? "" : row.getString(column);
    }

    private static void schedule(Context context, long at) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        PendingIntent wake = PendingIntent.getBroadcast(context, 0, new Intent(context, CalendarEventSource.class).setAction(SCAN),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            if (alarms.canScheduleExactAlarms()) { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wake); return; }
        } catch (SecurityException notExact) {
            // Fall through to an inexact alarm: Android may defer it, the 15-minute window absorbs most of that.
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wake);
    }
}
