package com.andrerinas.openheadunit.main

import android.service.notification.NotificationListenerService
import androidx.annotation.RequiresApi

/**
 * Reads no notifications. Being an enabled notification listener is what lets the dashboard
 * ask the system which media session is playing.
 */
@RequiresApi(18)
class DashboardMediaListener : NotificationListenerService()
