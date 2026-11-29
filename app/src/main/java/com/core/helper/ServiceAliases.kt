package com.core.helper

import com.vasant.cab.HelperReceiver
import com.vasant.cab.HelperService
import com.vasant.cab.TripAccessibilityService
import com.vasant.cab.TripNotificationService
import com.vasant.cab.TurboBootReceiver
import com.vasant.cab.TurboForegroundService

class UiAssistService : TripAccessibilityService()

class NoticeBridgeService : TripNotificationService()

class BackgroundKeepService : TurboForegroundService()

class SyncHelperService : HelperService()

class SyncHelperReceiver : HelperReceiver()

class StateRecoverReceiver : TurboBootReceiver()
