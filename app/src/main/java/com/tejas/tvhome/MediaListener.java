package com.tejas.tvhome;

import android.service.notification.NotificationListenerService;

/**
 * Empty on purpose. Android lets an app read other apps' media sessions (song, artist, art,
 * play/pause) only while it holds notification-listener access, granted once over adb:
 *   cmd notification allow_listener com.tejas.tvhome/com.tejas.tvhome.MediaListener
 * Notifications themselves are never read.
 */
public class MediaListener extends NotificationListenerService {
}
