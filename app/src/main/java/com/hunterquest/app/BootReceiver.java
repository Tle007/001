package com.hunterquest.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** เปิดเครื่องใหม่ / อัปเดตแอป / เปลี่ยนเวลา → ตั้งแจ้งเตือนทั้งหมดใหม่ */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        ReminderStore.rescheduleAll(c);
    }
}
