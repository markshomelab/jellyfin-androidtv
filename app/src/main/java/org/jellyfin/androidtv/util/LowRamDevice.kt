package org.jellyfin.androidtv.util

import android.app.ActivityManager
import android.content.Context
import androidx.core.content.getSystemService

/**
 * Whether the device says that it has little memory, like TV sticks with 1 GB. Apps should keep less in memory there.
 */
val Context.isLowRamDevice get() = getSystemService<ActivityManager>()?.isLowRamDevice == true
