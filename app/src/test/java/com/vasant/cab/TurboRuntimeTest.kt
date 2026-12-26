package com.vasant.cab

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TurboRuntimeTest {
    @Before
    fun setUp() {
        TurboRuntime.enabled = true
        TurboRuntime.pause = false
        TurboRuntime.dryRun = false
        TurboRuntime.manualConfirm = false
        TurboRuntime.targetOla = true
        TurboRuntime.targetUber = true
        TurboRuntime.targetRapido = true
        TurboRuntime.targetBharatTaxi = true
        TurboRuntime.olaMinFare = 400.0
        TurboRuntime.uberMinFare = 500.0
        TurboRuntime.rapidoMinFare = 300.0
        TurboRuntime.minFare = 400.0
        TurboRuntime.minFarePerKm = 0.0
        TurboRuntime.maxPickupKm = 0.0
        TurboRuntime.maxDropKm = 0.0
        TurboRuntime.airportOnly = false
        TurboRuntime.longTripOnly = false
        TurboRuntime.surgeRequired = false
        TurboRuntime.dailyLimit = 0
        TurboRuntime.acceptedToday = 0
        TurboRuntime.workingStartHour = 0
        TurboRuntime.workingEndHour = 0
        TurboRuntime.perAppFareRulesCustom = false
        TurboRuntime.lastClickAt.set(0L)
    }

    @After
    fun tearDown() { TurboRuntime.enabled = false }

    @Test
    fun acceptsPerAppFareRules() {
        TurboRuntime.perAppFareRulesCustom = true
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.OLA, 400.0, -1.0, false, false, false))
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.UBER, 499.0, -1.0, false, false, false))
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.RAPIDO, 300.0, -1.0, false, false, false))
    }

    @Test
    fun globalFareFieldOverridesLegacyPerAppDefaults() {
        TurboRuntime.minFare = 50.0
        TurboRuntime.olaMinFare = 400.0
        TurboRuntime.perAppFareRulesCustom = false
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.OLA, 78.0, -1.0, false, false, false))
    }

    @Test
    fun everyDriverAppRequiresConfiguredMinimumFare() {
        TurboRuntime.minFare = 500.0
        val apps = arrayOf(TurboRuntime.OLA, TurboRuntime.UBER, TurboRuntime.RAPIDO, TurboRuntime.BHARAT_TAXI)
        for (app in apps) {
            assertFalse("$app accepted below minimum", TurboRuntime.shouldAccept(app, 499.99, -1.0, false, false, false))
            assertTrue("$app rejected at minimum", TurboRuntime.shouldAccept(app, 500.0, -1.0, false, false, false))
        }
    }

    @Test
    fun invalidFareOrMinimumFailsClosed() {
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.OLA, Double.NaN, -1.0, false, false, false))
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.UBER, Double.POSITIVE_INFINITY, -1.0, false, false, false))
        TurboRuntime.minFare = Double.NaN
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.RAPIDO, 10_000.0, -1.0, false, false, false))
    }

    @Test
    fun displayedOlaFarePerKmIsUsedWhenConfigured() {
        TurboRuntime.minFare = 50.0
        TurboRuntime.perAppFareRulesCustom = false
        TurboRuntime.minFarePerKm = 20.0
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.OLA, 78.0, 1.1, false, false, false, 20.0))
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.OLA, 78.0, 1.1, false, false, false, 19.0))
    }

    @Test
    fun appliesSmartRulesAndSafetyLimits() {
        TurboRuntime.minFarePerKm = 150.0
        TurboRuntime.maxPickupKm = 5.0
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.OLA, 600.0, 4.0, false, false, false))
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.OLA, 600.0, 6.0, false, false, false))
        TurboRuntime.dailyLimit = 1
        TurboRuntime.acceptedToday = 1
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.OLA, 600.0, 2.0, false, false, false))
    }

    @Test
    fun appliesScheduleAndModes() {
        TurboRuntime.workingStartHour = 9
        TurboRuntime.workingEndHour = 17
        assertTrue(TurboRuntime.isWithinWorkingHours(9))
        assertFalse(TurboRuntime.isWithinWorkingHours(17))
        TurboRuntime.dryRun = true
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.OLA, 800.0, -1.0, false, false, false))
        TurboRuntime.dryRun = false
        TurboRuntime.manualConfirm = true
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.OLA, 800.0, -1.0, false, false, false))
    }

    @Test
    fun cooldownClaimIsAtomic() {
        assertTrue(TurboRuntime.tryClaimClick(10_000L))
        assertFalse(TurboRuntime.tryClaimClick(10_001L))
        assertTrue(TurboRuntime.tryClaimClick(13_001L))
    }

    @Test
    fun staleBatteryAlertOverrideIsIgnoredButAccessibilityWatchdogOverrideIsKept() {
        assertEquals(
            null,
            resolveAlertIssue(null, AccessibilityAlertManager.MandatoryIssue.BATTERY)
        )
        assertEquals(
            AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY,
            resolveAlertIssue(null, AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY)
        )
        assertEquals(
            AccessibilityAlertManager.MandatoryIssue.BATTERY,
            resolveAlertIssue(
                AccessibilityAlertManager.MandatoryIssue.BATTERY,
                AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY
            )
        )
    }

    @Test
    fun accessibilityAlertSnoozePersistsForSameIssueUntilExpiry() {
        val until = 1_000_000L
        assertTrue(
            isAlertSnoozed(
                issue = AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY,
                snoozedIssue = AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY,
                snoozedUntilMs = until,
                nowMs = 500_000L,
                forceNow = false
            )
        )
        assertFalse(
            isAlertSnoozed(
                issue = AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY,
                snoozedIssue = AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY,
                snoozedUntilMs = until,
                nowMs = 1_000_001L,
                forceNow = false
            )
        )
        assertFalse(
            isAlertSnoozed(
                issue = AccessibilityAlertManager.MandatoryIssue.OVERLAY,
                snoozedIssue = AccessibilityAlertManager.MandatoryIssue.ACCESSIBILITY,
                snoozedUntilMs = until,
                nowMs = 500_000L,
                forceNow = false
            )
        )
    }

    @Test
    fun settingsAndInstallerPackagesSuppressRedOverlayAlert() {
        assertTrue(TripAccessibilityService.isSettingsOrInstallerApp("com.android.settings"))
        assertTrue(TripAccessibilityService.isSettingsOrInstallerApp("com.vivo.permissionmanager"))
        assertTrue(TripAccessibilityService.isSettingsOrInstallerApp("com.miui.securitycenter"))
        assertFalse(TripAccessibilityService.isSettingsOrInstallerApp("com.olacabs.oladriver"))
    }

    @Test
    fun sameTripFingerprintIsSuppressedBriefly() {
        assertTrue(TurboRuntime.tryClaimTrip(TurboRuntime.OLA, 450.0, 1.1, 20.0, 20_000L))
        assertFalse(TurboRuntime.tryClaimTrip(TurboRuntime.OLA, 450.0, 1.1, 20.0, 20_001L))
        assertTrue(TurboRuntime.tryClaimTrip(TurboRuntime.OLA, 450.0, 1.1, 20.0, 35_001L))
    }

    @Test
    fun differentFareIsNotBlockedByPreviousOffer() {
        assertTrue(TurboRuntime.tryClaimTrip(TurboRuntime.OLA, 450.0, 1.1, 20.0, 60_000L))
        assertTrue(TurboRuntime.tryClaimTrip(TurboRuntime.OLA, 500.0, 1.1, 20.0, 60_001L))
    }

    @Test
    fun sameFareTripsWithDifferentRouteSignaturesAreNotDeduplicated() {
        val firstTrip = RideParser.Trip(
            fare = 450.0,
            pickupKm = 1.1,
            tripKm = 12.0,
            pickupAddr = "Kharadi",
            dropAddr = "Wagholi"
        )
        val differentRoute = firstTrip.copy(dropAddr = "Viman Nagar")

        assertTrue(TurboRuntime.tryClaimTrip(TurboRuntime.UBER, firstTrip, 70_000L))
        assertFalse(TurboRuntime.tryClaimTrip(TurboRuntime.UBER, firstTrip, 70_001L))
        assertTrue(TurboRuntime.tryClaimTrip(TurboRuntime.UBER, differentRoute, 70_002L))
    }

    @Test
    fun olaCountdownRejectsDigitsAndAcceptsLiveAccept() {
        val words = TurboRuntime.defaultKeywords()
        assertTrue(OlaCountdown.counting("ACCEPT IN 1"))
        assertFalse(OlaCountdown.live("ACCEPT IN 1", words))
        assertFalse(OlaCountdown.live("Accepting...", words))
        assertTrue(OlaCountdown.live("ACCEPT", words))
        assertFalse(OlaCountdown.live("Decline", words))
    }

    @Test
    fun offerLabelChangesOnlyIndicateProgressForRecognizedStates() {
        assertFalse(OutcomeText.isPending("Accept in 1"))
        assertTrue(OutcomeText.isPending("Accepting..."))
        assertTrue(OutcomeText.isPostAccept("Ride accepted"))
    }

    @Test
    fun uberButtonScoringExcludesJobBoardAndRejectControls() {
        assertTrue(UberIds.kindScore("com.uber:id/dispatch_accept_tap", "Match", "") > 0)
        assertTrue(UberIds.kindScore("com.uber:id/job_board_offer_accept_tap", "Accept", "") == 0)
        assertTrue(UberIds.kindScore("com.uber:id/dispatch_reject_tap", "Accept", "") == 0)
    }

    @Test
    fun rideParserHandlesSplitTokensRatePerKmAndDevanagari() {
        val lines = listOf("OLA Auto", "₹", "194", "₹20/km", "१.१ किमी", "9.7 km", "ACCEPT")
        val trip = RideParser.parse(lines)
        org.junit.Assert.assertEquals(194.0, trip.fare, 0.01)
        org.junit.Assert.assertEquals(20.0, trip.displayedFarePerKm, 0.01)
        org.junit.Assert.assertEquals(1.1, trip.pickupKm, 0.01)
        org.junit.Assert.assertEquals(9.7, trip.tripKm, 0.01)
    }

    @Test
    fun uberAutoSaverFareBelowConfiguredMinimumIsRejected() {
        val trip = RideParser.parse(
            listOf(
                "Auto Saver",
                "₹40.85",
                "₹29.18/km est.",
                "Cash payment",
                "4 min (0.8 km)",
                "Grant Rd, Kharadi, Pune",
                "5 mins (1.4 km)",
                "Pune - Nagar Rd, Tulaja Bhawani Nagar, Kharadi, Pune",
                "Match"
            ),
            TurboRuntime.effectiveKeywordsFor(TurboRuntime.UBER)
        )

        org.junit.Assert.assertEquals(40.85, trip.fare, 0.01)
        org.junit.Assert.assertEquals(29.18, trip.displayedFarePerKm, 0.01)
        TurboRuntime.minFare = 50.0
        assertFalse(
            TurboRuntime.shouldAccept(
                TurboRuntime.UBER,
                trip.fare,
                trip.pickupKm,
                trip.airport,
                trip.longTrip,
                trip.surge,
                trip.displayedFarePerKm
            )
        )
    }

    @Test
    fun rapidoYellowAcceptCardHonorsConfiguredMinimumFare() {
        val trip = RideParser.parse(
            listOf(
                "₹240",
                "0.1 km",
                "Sec 3, HSR - 1087a, 14th Main road, Sector 3, HSR Layout",
                "14 km",
                "M.G.Road - Villa Concorde 1st main, 2nd cross, 3rd block, M.G.Road",
                "Accept"
            ),
            TurboRuntime.effectiveKeywordsFor(TurboRuntime.RAPIDO)
        )

        org.junit.Assert.assertEquals(240.0, trip.fare, 0.01)
        org.junit.Assert.assertEquals(0.1, trip.pickupKm, 0.01)
        org.junit.Assert.assertEquals(14.0, trip.tripKm, 0.01)
        TurboRuntime.minFare = 250.0
        assertFalse(
            TurboRuntime.shouldAccept(
                TurboRuntime.RAPIDO,
                trip.fare,
                trip.pickupKm,
                trip.airport,
                trip.longTrip,
                trip.surge,
                trip.displayedFarePerKm
            )
        )
    }

    @Test
    fun rideParserAddsSurgeExtrasAndIgnoresRateTokens() {
        val trip = RideParser.parse(listOf("Uber", "₹22/km", "₹150", "+ ₹30", "1.2 km", "6.0 km"))
        org.junit.Assert.assertEquals(180.0, trip.fare, 0.01)
        org.junit.Assert.assertEquals(22.0, trip.displayedFarePerKm, 0.01)
    }

    @Test
    fun uberIdsScoreAcceptHigherThanReject() {
        val acceptScore = UberIds.score("com.ubercab.driver:id/dispatch_accept_tap", "Match", "", true, true, true)
        val rejectScore = UberIds.score("com.ubercab.driver:id/dispatch_reject_tap", "Decline", "", true, true, true)
        assertTrue(acceptScore > 0)
        assertTrue(rejectScore < 0)
        val disabledScore = UberIds.score("com.ubercab.driver:id/dispatch_accept_tap", "Match", "", false, true, true)
        assertTrue(disabledScore > 0 && acceptScore > disabledScore)
    }

    @Test
    fun driverAppsAndKeywordsSyncCorrectly() {
        org.junit.Assert.assertEquals("Ola", DriverApps.nameOf("com.olacabs.oladriver"))
        org.junit.Assert.assertEquals("Uber", DriverApps.nameOf("com.ubercab.driver"))
        org.junit.Assert.assertEquals("Rapido", DriverApps.nameOf("com.rapido.rider"))
        org.junit.Assert.assertEquals("BharatTaxi", DriverApps.nameOf("in.bharattaxi.driver"))
        org.junit.Assert.assertNull(DriverApps.nameOf("com.rapido.passenger"))
        org.junit.Assert.assertNull(DriverApps.nameOf("com.bharattaxi.customer"))
        TurboRuntime.perAppKeywordsCustom = false
        TurboRuntime.keywords = arrayOf("custom_phrase")
        assertTrue("custom_phrase" in TurboRuntime.keywordsFor(TurboRuntime.OLA))
        assertTrue("custom_phrase" in TurboRuntime.keywordsFor(TurboRuntime.BHARAT_TAXI))
    }

    @Test
    fun rideParserExtractsPickupDropAddressesAndMinutes() {
        val lines = listOf(
            "Rapido",
            "₹45",
            "1 km · 3 mins",
            "Kharadi Pune - RH/21/21, Wagholi Rd, Kharadi, Pune, 411014",
            "1.8 km · 8 mins",
            "Viman Nagar Pune - Lane No. 2, Tulaja Bhawani Nagar, Kharadi, Pune",
            "Accept"
        )
        val trip = RideParser.parse(lines, TurboRuntime.defaultKeywords())
        org.junit.Assert.assertEquals(45.0, trip.fare, 0.01)
        org.junit.Assert.assertEquals(1.0, trip.pickupKm, 0.01)
        org.junit.Assert.assertEquals(1.8, trip.tripKm, 0.01)
        org.junit.Assert.assertEquals(3, trip.pickupMin)
        org.junit.Assert.assertEquals(8, trip.tripMin)
        assertTrue(trip.pickupAddr?.contains("Wagholi Rd") == true)
        assertTrue(trip.dropAddr?.contains("Tulaja Bhawani Nagar") == true)
    }

    @Test
    fun olaMarathiAndHindiAcceptWordsWorkEvenWithCustomKeywords() {
        TurboRuntime.keywords = arrayOf("accept")
        val words = TurboRuntime.effectiveKeywordsFor(TurboRuntime.OLA)
        assertTrue(OlaCountdown.live("स्वीकार करा", words))
        assertTrue(OlaCountdown.live("स्वीकारा", words))
        assertTrue(OlaCountdown.live("स्वीकार करें", words))
        assertFalse(OlaCountdown.live("स्वीकार करा (2)", words))
        assertTrue(OlaCountdown.counting("स्वीकार करा (2)"))
        assertFalse(OlaCountdown.counting("ACCEPT ₹145"))
        assertTrue(OlaCountdown.live("ACCEPT ₹145", words))
        assertFalse(OlaCountdown.counting("स्वीकार करा 1.8 km"))
        assertTrue(OlaCountdown.live("स्वीकार करा 1.8 km", words))
        assertFalse(OlaCountdown.live("नाकार", words))
        val norm = RideParser.normalize("१.२ किमी · ५ मि")
        assertTrue(norm.contains("km") && norm.contains("min"))
    }

    @Test
    fun rideRetryIntervalsStartWithinFortyMilliseconds() {
        org.junit.Assert.assertEquals(15L, TapPolicy.gapFor("Uber"))
        org.junit.Assert.assertEquals(15L, TapPolicy.gapFor("Rapido"))
        assertFalse(OlaCountdown.oneTapBackupDue(0, 17_000_000L, 0L))
        assertTrue(OlaCountdown.oneTapBackupDue(0, 18_000_000L, 0L))
        assertEquals(0L, OlaCountdown.predictedLiveFromFirstOneNs(0L))
        assertEquals(1_250_000_000L, OlaCountdown.predictedLiveFromFirstOneNs(1_000_000_000L))
    }

    @Test
    fun helperParseCodeAcceptsCodePortAndIpPortInAnyOrder() {
        org.junit.Assert.assertArrayEquals(arrayOf("529050", ""), HelperProto.parseCode("529050"))
        org.junit.Assert.assertArrayEquals(arrayOf("529050", ""), HelperProto.parseCode("529 050"))
        org.junit.Assert.assertArrayEquals(arrayOf("529050", "41309"), HelperProto.parseCode("529050 41309"))
        org.junit.Assert.assertArrayEquals(arrayOf("353357", "39535"), HelperProto.parseCode("39535 353357"))
        org.junit.Assert.assertArrayEquals(arrayOf("529050", "41309"), HelperProto.parseCode("100.67.222.120:41309 529050"))
        org.junit.Assert.assertNull(HelperProto.parseCode("12345"))
    }

    @Test
    fun adbKeysGenerateAndSelfSignedCertSucceeds() {
        val generated = AdbKeys.generate()
        assertTrue(generated.certDer.isNotEmpty())
        assertTrue(generated.adbPublicKey("service@helper").contains("service@helper"))
        val reloaded = AdbKeys.load(generated.pkcs8(), generated.certDer)
        org.junit.Assert.assertEquals(generated.fingerprint(), reloaded.fingerprint())
    }

    @Test
    fun rideParserIgnoresNonTripPromoAmountsLike15000() {
        val promoLines = listOf(
            "Earn up to ₹15,000 bonus this week",
            "Subscription Plan",
            "2.1 km",
            "5.4 km"
        )
        val trip = RideParser.parse(promoLines)
        org.junit.Assert.assertEquals(-1.0, trip.fare, 0.01)
        assertTrue(RideParser.isNonTripPromo(promoLines.joinToString(" ")))

        val adLines = listOf("AD", "Ad Choices Icon", "Hero Exchange Bike Deal", "₹15000")
        assertTrue(RideParser.isNonTripPromo(adLines.joinToString(" ")))
    }

    @Test
    fun authValidatorEnforcesSuperAdminMobileAndUnlimitedDevices() {
        assertTrue(AuthValidator.isSuperAdmin("VasantMonu@gmail.com "))
        assertFalse(AuthValidator.isSuperAdmin("driver@gmail.com"))
        org.junit.Assert.assertEquals("8622006644", AuthValidator.normalizeMobile10("+91 86220-06644"))
        assertTrue(AuthValidator.isValidMobile10("+918622006644"))
        assertFalse(AuthValidator.isValidMobile10("12345"))
        assertTrue(AuthValidator.checkDeviceBinding("", "dev-a"))
        assertTrue(AuthValidator.checkDeviceBinding("dev-a", "dev-a"))
        assertTrue(AuthValidator.checkDeviceBinding("dev-a", "dev-b"))
    }

    @Test
    fun appUpdaterVersionComparisonHandlesSemverTags() {
        assertTrue(com.vasant.cab.update.AppUpdater.isNewerVersion("v2.4", "2.3"))
        assertTrue(com.vasant.cab.update.AppUpdater.isNewerVersion("v2.3.1", "2.3"))
        assertTrue(com.vasant.cab.update.AppUpdater.isNewerVersion("3.0", "2.9.9"))
        assertFalse(com.vasant.cab.update.AppUpdater.isNewerVersion("v2.3", "2.3"))
        assertFalse(com.vasant.cab.update.AppUpdater.isNewerVersion("v2.2", "2.3"))
    }

    @Test
    fun trustedClockBlocksClockRollbackForExpiredPro() {
        try {
            val futureServerMs = System.currentTimeMillis() + 10L * 86_400_000L
            TrustedClock.recordServerTime(null, futureServerMs)
            assertTrue(TrustedClock.nowMs() >= futureServerMs)

            TurboRuntime.enabled = true
            TurboRuntime.pause = false
            TurboRuntime.dryRun = false
            TurboRuntime.manualConfirm = false
            TurboRuntime.targetOla = true
            TurboRuntime.minFare = 100.0
            TurboRuntime.perAppFareRulesCustom = false
            TurboRuntime.workingStartHour = 0
            TurboRuntime.workingEndHour = 0
            TurboRuntime.proUntilAt = futureServerMs - 1_000L

            // Even though System.currentTimeMillis() is 10 days earlier than proUntilAt,
            // TrustedClock keeps the server high-water mark and rejects the expired Pro.
            assertFalse(TurboRuntime.shouldAccept(TurboRuntime.OLA, 500.0, 1.0, false, false, false))
        } finally {
            TurboRuntime.proUntilAt = Long.MAX_VALUE
            TrustedClock.resetForTest()
        }
    }

    @Test
    fun placeMatchSupportsEnglishHindiMarathiAndTypos() {
        val targets = arrayOf("Airport", "Wakad", "पुणे स्टेशन")
        assertTrue(PlaceMatch.match("Drop at Wakad Bridge, Pune", targets) == "Wakad")
        assertTrue(PlaceMatch.match("Wakd Chowk", targets) == "Wakad")
        assertTrue(PlaceMatch.match("Pune Station Gate 2", targets) == "पुणे स्टेशन")
        assertTrue(PlaceMatch.match("वाकड फाटा", targets) == "Wakad")
        assertTrue(PlaceMatch.match("Hinjewadi Phase 2", targets) == null)
    }

    @Test
    fun declinePickSelectsRejectButtonInsideCard() {
        val accept = DeclinePick.Node(text = "Accept", left = 180, top = 800, right = 900, bottom = 900, clickable = true)
        val reject = DeclinePick.Node(text = "×", left = 40, top = 800, right = 140, bottom = 900, clickable = true)
        val fare = DeclinePick.Node(text = "₹120", left = 40, top = 500, right = 240, bottom = 560, clickable = false)
        val idx = DeclinePick.pick(listOf(fare, reject, accept), accept, 2.5f, arrayOf("accept"))
        org.junit.Assert.assertEquals(1, idx)
    }

    @Test
    fun buttonTextRejectsMatchedStateAndDevOptionsGuideProvidesHint() {
        val words = arrayOf("accept", "match", "confirm")
        assertFalse(ButtonText.isAccept("Matched", words))
        assertFalse(ButtonText.isAccept("Ride matched", words))
        assertFalse(ButtonText.isAccept("Accept Bookings In", words))
        assertFalse(ButtonText.isAccept("Accept Bookings In 14s", words))
        assertFalse(ButtonText.isAccept("We are unable to accept this trip", words))
        assertFalse(ButtonText.isAccept("1 request matching", words))
        assertFalse(ButtonText.isAccept("acceptance", words))
        assertFalse(ButtonText.isAccept("Acceptance rate 85%", words))
        assertTrue(ButtonText.isAccept("Match", words))
        assertTrue(ButtonText.isAccept("Accept", words))
        assertTrue(ButtonText.isAccept("Accept Ride", words))
        assertTrue(DevOptionsGuide.tapHint().contains("7 times"))
    }

    @Test
    fun remoteSpeedConfigClampsAndResetsDefaults() {
        val extreme = RemoteSpeedConfig(
            uberGapMs = 1L,
            uberHoldMs = 999,
            uberMaxTaps = 100,
            uberBackup1Ms = 2L
        )
        TapPolicy.applyRemote(extreme)
        org.junit.Assert.assertEquals(10L, TapPolicy.gapFor("Uber"))
        org.junit.Assert.assertEquals(120, TapPolicy.holdFor("Uber"))
        org.junit.Assert.assertEquals(30, TapPolicy.maxTaps("Uber"))
        org.junit.Assert.assertEquals(6L, TapPolicy.UBER_ONE_GAPS_MS[0])

        TapPolicy.resetDefaults()
        org.junit.Assert.assertEquals(15L, TapPolicy.gapFor("Uber"))
        org.junit.Assert.assertEquals(14, TapPolicy.holdFor("Uber"))
        org.junit.Assert.assertEquals(24, TapPolicy.maxTaps("Uber"))
        org.junit.Assert.assertEquals(10L, TapPolicy.UBER_ONE_GAPS_MS[0])

        org.junit.Assert.assertEquals(DeviceTuning.ROM_HYPEROS, DeviceTuning.detectRom("Xiaomi", "Redmi", "OS1.0", ""))
        org.junit.Assert.assertEquals(DeviceTuning.ROM_SAMSUNG, DeviceTuning.detectRom("samsung", "samsung", "", ""))

        assertTrue(HelperProto.settingAllowed("mobile_data_always_active", "1"))
        assertTrue(HelperProto.settingAllowed("wifi_scan_throttle_enabled", "0"))
        assertTrue(HelperProto.settingAllowed("cached_apps_freezer", "disabled"))
        assertFalse(HelperProto.settingAllowed("cached_apps_freezer", "rm -rf"))
        assertFalse(HelperProto.settingAllowed("private_dns_mode", "hostname"))
        assertFalse(HelperProto.settingAllowed("private_dns_specifier", "one.one.one.one"))
        assertTrue(HelperProto.systemSettingAllowed("peak_refresh_rate", "120.0"))
        assertFalse(HelperProto.systemSettingAllowed("peak_refresh_rate", "abc"))

        DuplicateDetector.clear()
        val dk = DuplicateDetector.key("Uber", 250.0, 1.2, 5.0, "Kharadi, Pune", "Airport")
        assertFalse(DuplicateDetector.isDuplicate(dk, 1000L, 30))
        assertTrue(DuplicateDetector.isDuplicate(dk, 5000L, 30))
        assertTrue(AddressEvidence.found("Kharadi Bypass, Pune", null, listOf("Pickup at Kharadi Bypass")))
    }

    @Test
    fun appUpdaterRecognizesNew101TrackOverLegacy4x() {
        assertTrue(com.vasant.cab.update.AppUpdater.isNewerVersion("1.0.1", "4.2.0.78"))
        assertTrue(com.vasant.cab.update.AppUpdater.isNewerVersion("Ver. 1.0.1", "4.2.0.78"))
        assertTrue(com.vasant.cab.update.AppUpdater.isNewerVersion("1.0.2", "1.0.1"))
        assertFalse(com.vasant.cab.update.AppUpdater.isNewerVersion("1.0.1", "1.0.1"))
        assertFalse(com.vasant.cab.update.AppUpdater.isNewerVersion("1.0.1", "1.0.2"))
        assertFalse(com.vasant.cab.update.AppUpdater.isNewerVersion("4.2.0.78", "1.0.1"))
        assertTrue(com.vasant.cab.update.AppUpdater.isNewerVersion("4.2.0.79", "4.2.0.78"))
        assertFalse(com.vasant.cab.update.AppUpdater.isNewerVersion("4.2.0.78", "4.2.0.78"))
    }

    @Test
    fun installStateClassifiesActiveIdleAndUninstalledDrivers() {
        val now = 1_800_000_000_000L
        val activeUser = RegisteredUser(email = "a@test.com", username = "A", mobile = "9999999999", appVersion = "1.0.1", lastSeenAt = now - 3_600_000L)
        val idleUser = RegisteredUser(email = "b@test.com", username = "B", mobile = "9999999998", appVersion = "1.0.1", lastSeenAt = now - 3L * 86_400_000L)
        val goneUser = RegisteredUser(email = "c@test.com", username = "C", mobile = "9999999997", appVersion = "1.0.1", lastSeenAt = now - 7L * 86_400_000L)
        val oldUser = RegisteredUser(email = "d@test.com", username = "D", mobile = "9999999996", appVersion = "", lastSeenAt = now)
        org.junit.Assert.assertEquals(AppInstallState.ACTIVE, activeUser.installState(now))
        org.junit.Assert.assertEquals(AppInstallState.IDLE, idleUser.installState(now))
        org.junit.Assert.assertEquals(AppInstallState.LIKELY_UNINSTALLED, goneUser.installState(now))
        org.junit.Assert.assertEquals(AppInstallState.UNKNOWN, oldUser.installState(now))
    }

    @Test
    fun pendingAcceptanceRetainsRideIdAndWindowAcrossDelayedConfirm() {
        TurboRuntime.clearPendingAcceptance()
        TurboRuntime.armPendingAcceptance(
            packageName = TurboRuntime.UBER,
            fare = 340.0,
            pickupKm = 1.4,
            farePerKm = 24.0,
            clickMs = 85L,
            now = 10_000L,
            rideId = 77L
        )
        assertTrue(TurboRuntime.hasPendingAcceptance(TurboRuntime.UBER, now = 130_000L))
        val peeked = TurboRuntime.peekPendingAcceptance(TurboRuntime.UBER, now = 130_000L)
        org.junit.Assert.assertNotNull(peeked)
        org.junit.Assert.assertEquals(340.0, peeked!!.first, 0.01)
        org.junit.Assert.assertEquals(1.4, peeked.second, 0.01)
        org.junit.Assert.assertEquals(85L, peeked.third.first)
        org.junit.Assert.assertEquals(77L, peeked.third.second)

        assertFalse(TurboRuntime.hasPendingAcceptance(TurboRuntime.UBER, now = 200_000L))
        org.junit.Assert.assertNull(TurboRuntime.peekPendingAcceptance(TurboRuntime.UBER, now = 200_000L))
    }

    @Test
    fun rideParserExtractsRapidoTopBadgeAndLabeledAddresses() {
        val singleLineDistTrip = RideParser.parse(
            listOf(
                "Rapido",
                "₹185",
                "0.9 km · 6.4 km",
                "Pickup",
                "Solapur Road, Hadapsar",
                "Drop",
                "Viman Nagar",
                "Accept"
            ),
            TurboRuntime.effectiveKeywordsFor(TurboRuntime.RAPIDO)
        )
        org.junit.Assert.assertEquals(185.0, singleLineDistTrip.fare, 0.01)
        org.junit.Assert.assertEquals(0.9, singleLineDistTrip.pickupKm, 0.01)
        org.junit.Assert.assertEquals(6.4, singleLineDistTrip.tripKm, 0.01)
        org.junit.Assert.assertEquals("Solapur Road, Hadapsar", singleLineDistTrip.pickupAddr)
        org.junit.Assert.assertEquals("Viman Nagar", singleLineDistTrip.dropAddr)

        val headerBadgesTrip = RideParser.parse(
            listOf(
                "₹145",
                "0.8 km",
                "5.4 km",
                "Kharadi Bypass, Pune",
                "Magarpatta City",
                "Accept"
            ),
            TurboRuntime.effectiveKeywordsFor(TurboRuntime.RAPIDO)
        )
        org.junit.Assert.assertEquals("Kharadi Bypass, Pune", headerBadgesTrip.pickupAddr)
        org.junit.Assert.assertEquals("Magarpatta City", headerBadgesTrip.dropAddr)
    }

    @Test
    fun pendingAcceptanceRetainsPickupAndDropAddresses() {
        TurboRuntime.clearPendingAcceptance()
        TurboRuntime.armPendingAcceptance(
            packageName = TurboRuntime.RAPIDO,
            fare = 160.0,
            pickupKm = 0.7,
            farePerKm = 22.0,
            clickMs = 19L,
            now = 5_000L,
            rideId = 91L,
            pickupAddr = "Kharadi, Pune",
            dropAddr = "Baner, Pune"
        )
        val addrs = TurboRuntime.peekPendingAddresses(TurboRuntime.RAPIDO, now = 50_000L)
        org.junit.Assert.assertNotNull(addrs)
        org.junit.Assert.assertEquals("Kharadi, Pune", addrs!!.first)
        org.junit.Assert.assertEquals("Baner, Pune", addrs.second)
    }

    @Test
    fun adminBookingsCsvIncludesPickupDropAndDistances() {
        val booking = FirebaseUserRepo.BookingSummary(
            id = "abc123",
            driverEmail = "driver@test.com",
            app = "Rapido",
            fare = 185.0,
            bookedAt = 1_800_000_000_000L,
            pickupAddr = "Kharadi Bypass, Pune",
            dropAddr = "Viman Nagar, Pune",
            pickupKm = 0.8,
            tripKm = 5.4
        )
        val csv = AdminExport.bookingsCsv(listOf(booking)) { "Ramesh" }
        val expectedHeader = AdminFormat.csv("Date", "Time", "Driver", "Email", "App", "Fare", "Pickup", "Drop", "Pickup Km", "Trip Km")
        assertTrue(csv.contains(expectedHeader))
        assertTrue(csv.contains("Kharadi Bypass, Pune"))
        assertTrue(csv.contains("Viman Nagar, Pune"))
        assertTrue(csv.contains("0.8"))
        assertTrue(csv.contains("5.4"))
    }

    @Test
    fun rapidoTabRankerHandlesFourQueuedOrdersByHighestEligibleFare() {
        val t1 = RapidoTabRanker.tabFare(listOf("₹39"))
        val t2 = RapidoTabRanker.tabFare(listOf("₹51", "+₹8"))
        val t3 = RapidoTabRanker.tabFare(listOf("₹220"))
        val t4 = RapidoTabRanker.tabFare(listOf("₹250", "+₹10"))
        org.junit.Assert.assertEquals(39.0, t1, 0.01)
        org.junit.Assert.assertEquals(59.0, t2, 0.01)
        org.junit.Assert.assertEquals(220.0, t3, 0.01)
        org.junit.Assert.assertEquals(260.0, t4, 0.01)

        val tabs = listOf(
            RapidoTabRanker.TabCandidate(0, "264:39", t1),
            RapidoTabRanker.TabCandidate(1, "520:59", t2),
            RapidoTabRanker.TabCandidate(2, "776:220", t3),
            RapidoTabRanker.TabCandidate(3, "1032:260", t4)
        )
        TurboRuntime.minFare = 200.0
        val tried = HashMap<String, Long>()
        val firstPick = RapidoTabRanker.pickNext(tabs, tried, 10_000L, { TurboRuntime.meetsMinFare(TurboRuntime.RAPIDO, it) })
        org.junit.Assert.assertNotNull(firstPick)
        org.junit.Assert.assertEquals(260.0, firstPick!!.fare, 0.01)

        tried[firstPick.key] = 10_000L
        val secondPick = RapidoTabRanker.pickNext(tabs, tried, 10_300L, { TurboRuntime.meetsMinFare(TurboRuntime.RAPIDO, it) })
        org.junit.Assert.assertNotNull(secondPick)
        org.junit.Assert.assertEquals(220.0, secondPick!!.fare, 0.01)

        tried[secondPick.key] = 10_300L
        val thirdPick = RapidoTabRanker.pickNext(tabs, tried, 10_500L, { TurboRuntime.meetsMinFare(TurboRuntime.RAPIDO, it) })
        org.junit.Assert.assertNull(thirdPick)
    }

    @Test
    fun rideParserPreventsDuplicateDropAddressConsecutiveDistanceAndPromoHeader() {
        val dupTrip = RideParser.parse(
            listOf(
                "₹1,111",
                "आज की कमाई",
                "₹260",
                "56.0 km",
                "56.0 km",
                "Unnamed Road, bhawad, 412207",
                "Unnamed Road, bhawad, 412207",
                "Match"
            ),
            TurboRuntime.effectiveKeywordsFor(TurboRuntime.UBER)
        )
        org.junit.Assert.assertEquals(260.0, dupTrip.fare, 0.01)
        org.junit.Assert.assertEquals(56.0, dupTrip.pickupKm, 0.01)
        org.junit.Assert.assertEquals(-1.0, dupTrip.tripKm, 0.01)
        org.junit.Assert.assertEquals("Unnamed Road, bhawad, 412207", dupTrip.pickupAddr)
        org.junit.Assert.assertNull(dupTrip.dropAddr)
    }

    @Test
    fun shouldAcceptHonorsOptionalMaxFareBoundsWithoutBreakingUnlimitedDefault() {
        TurboRuntime.enabled = true
        TurboRuntime.pause = false
        TurboRuntime.proUntilAt = Long.MAX_VALUE
        TurboRuntime.targetUber = true
        TurboRuntime.minFare = 200.0
        TurboRuntime.maxFare = 0.0
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.UBER, 1500.0, 1.0, false, false, false))

        TurboRuntime.maxFare = 800.0
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.UBER, 800.0, 1.0, false, false, false))
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.UBER, 801.0, 1.0, false, false, false))
        assertTrue(TurboRuntime.fareSkipReason(TurboRuntime.UBER, 801.0).contains("Above maximum fare"))

        TurboRuntime.maxFare = 0.0
    }

    @Test
    fun appUpdaterParsesWebReleaseTagAndExpandedAssetsApkUrl() {
        val tag = com.vasant.cab.update.AppUpdater.extractTagFromReleaseUrl(
            "https://github.com/garjevasant/RideHelper/releases/tag/v1.0.4"
        )
        org.junit.Assert.assertEquals("v1.0.4", tag)
        val html = """
            <a href="/garjevasant/RideHelper/releases/download/v1.0.4/RideHelper-v1.0.4.apk" rel="nofollow">
              <span class="text-bold">RideHelper-v1.0.4.apk</span>
            </a>
        """.trimIndent()
        org.junit.Assert.assertEquals(
            "/garjevasant/RideHelper/releases/download/v1.0.4/RideHelper-v1.0.4.apk",
            com.vasant.cab.update.AppUpdater.parseApkAssetPathFromExpandedHtml(html)
        )
    }

    @Test
    fun accessibilityWatchdogIgnoresBriefRebindAndDetachDuringActiveWatchdog() {
        // Brief OS unbind (<6s) must not trigger false "Accessibility off" popup.
        assertFalse(
            TurboForegroundService.shouldReportUnboundAccessibility(
                bound = false,
                unboundElapsedMs = 2_500L,
                serviceUptimeMs = 60_000L
            )
        )
        // Sustained unbind (>=6s) after startup still alerts cleanly.
        assertTrue(
            TurboForegroundService.shouldReportUnboundAccessibility(
                bound = false,
                unboundElapsedMs = 6_000L,
                serviceUptimeMs = 60_000L
            )
        )
        // Never alert when service is bound.
        assertFalse(
            TurboForegroundService.shouldReportUnboundAccessibility(
                bound = true,
                unboundElapsedMs = 30_000L,
                serviceUptimeMs = 60_000L
            )
        )

        // Detach during brief OS rebind (OS setting still ON + foreground watchdog running) must not flash alert.
        assertFalse(
            TripAccessibilityService.shouldAlertFromServiceDetach(
                turboEnabled = true,
                pausedForUpi = false,
                upiSafetyPaused = false,
                accessibilityEnabledInOs = true,
                foregroundWatchdogActive = true
            )
        )
        // Genuine disable in OS Settings or detach while foreground watchdog is inactive must still alert.
        assertTrue(
            TripAccessibilityService.shouldAlertFromServiceDetach(
                turboEnabled = true,
                pausedForUpi = false,
                upiSafetyPaused = false,
                accessibilityEnabledInOs = false,
                foregroundWatchdogActive = true
            )
        )
        assertTrue(
            TripAccessibilityService.shouldAlertFromServiceDetach(
                turboEnabled = true,
                pausedForUpi = false,
                upiSafetyPaused = false,
                accessibilityEnabledInOs = true,
                foregroundWatchdogActive = false
            )
        )
        // Never alert when UPI-paused or disabled.
        assertFalse(
            TripAccessibilityService.shouldAlertFromServiceDetach(
                turboEnabled = true,
                pausedForUpi = true,
                upiSafetyPaused = false,
                accessibilityEnabledInOs = false,
                foregroundWatchdogActive = false
            )
        )
    }

    @Test
    fun referralCodeFormatAndExtensionMathWorkCleanly() {
        val rng = java.util.Random(42L)
        repeat(40) {
            val code = ReferralRepo.generateCodeCandidate(rng)
            assertEquals(6, code.length)
            assertTrue(ReferralRepo.isValidCodeFormat(code))
            assertTrue("Expected letter in $code", code.any { it in 'A'..'Z' })
            assertTrue("Expected digit in $code", code.any { it in '0'..'9' })
        }

        assertEquals("AB7K9M", ReferralRepo.normalizeCode(" ab-7k 9m "))
        assertTrue(ReferralRepo.isValidCodeFormat("ab7k9m"))
        assertFalse(ReferralRepo.isValidCodeFormat("AB7K9"))
        assertFalse(ReferralRepo.isValidCodeFormat(""))

        assertTrue(
            ReferralRepo.rtdbKey("a.b@gmail.com") != ReferralRepo.rtdbKey("a_b@gmail.com")
        )

        val now = 1_700_000_000_000L
        val threeDaysMs = java.util.concurrent.TimeUnit.DAYS.toMillis(3)
        // Expired or new plan: adds 3 days from now
        val (freshStart, freshEnd) = ReferralRepo.computeExtendedPlanWindow(now, 0L, 0L, 3)
        assertEquals(now, freshStart)
        assertEquals(now + threeDaysMs, freshEnd)

        // Active plan: extends existing expiry by +3 days while preserving start
        val oldStart = now - 86_400_000L
        val oldEnd = now + 5 * 86_400_000L
        val (keptStart, extendedEnd) = ReferralRepo.computeExtendedPlanWindow(now, oldStart, oldEnd, 3)
        assertEquals(oldStart, keptStart)
        assertEquals(oldEnd + threeDaysMs, extendedEnd)

        // Referred driver auto-gets +1 day welcome bonus; direct signups get 4-hour New Member Bonus.
        assertEquals(1, ReferralRepo.REFEREE_WELCOME_DAYS)
        assertEquals(4, ReferralRepo.NEW_MEMBER_BONUS_HOURS)
        assertEquals(3, ReferralRepo.REFERRAL_BONUS_DAYS)
        val oneDayMs = java.util.concurrent.TimeUnit.DAYS.toMillis(1)
        val fourHoursMs = java.util.concurrent.TimeUnit.HOURS.toMillis(4)
        assertEquals(now + oneDayMs, ReferralRepo.computeWelcomeBonusUntil(now, hasReferral = true))
        assertEquals(now + fourHoursMs, ReferralRepo.computeWelcomeBonusUntil(now, hasReferral = false))
        assertEquals(0L, ReferralRepo.computeWelcomeBonusUntil(0L, hasReferral = false))
    }

    @Test
    fun adminBookingsFilterSearchSortMetricsAndExcelExportWork() {
        val cal = java.util.Calendar.getInstance().apply {
            set(2026, 11, 13, 14, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val now = cal.timeInMillis
        val yesterday = AdminTime.addDays(now, -1)

        val rows = listOf(
            Booking(
                id = "a1b2c3d4e5f6",
                driverEmail = "santosh@gmail.com",
                app = "Rapido",
                fare = 102.0,
                bookedAt = now - 60_000L,
                pickupAddr = "D-Mart Hinjewadi, Pune",
                dropAddr = "Pashan Pune",
                pickupKm = 0.9,
                tripKm = 5.5
            ),
            Booking(
                id = "f9e8d7c6b5a4",
                driverEmail = "rushikesh@gmail.com",
                app = "Ola",
                fare = 350.0,
                bookedAt = now - 120_000L,
                pickupAddr = "Chakan, Maharashtra",
                dropAddr = "Chinchwad Gaon Bus Stop",
                pickupKm = 1.2,
                tripKm = 8.0
            ),
            Booking(
                id = "112233445566",
                driverEmail = "olddriver@gmail.com",
                app = "Uber",
                fare = 220.0,
                bookedAt = yesterday,
                pickupAddr = "Baner Road",
                dropAddr = "Shivajinagar",
                pickupKm = 0.5,
                tripKm = 6.0
            )
        )
        val resolver: (String) -> String = { email ->
            when (email) {
                "santosh@gmail.com" -> "Santosh Dole"
                "rushikesh@gmail.com" -> "Rushikesh Kambalkar"
                else -> "Old Driver"
            }
        }

        // Default TODAY filter excludes yesterday
        val todayFiltered = AdminBookingsHelper.filterAndSort(rows, BookingFilterCriteria(), resolver, now)
        assertEquals(2, todayFiltered.size)
        assertEquals("a1b2c3d4e5f6", todayFiltered.first().id)

        // Highest fare sort puts Ola ₹350 first
        val sortedByFare = AdminBookingsHelper.filterAndSort(
            rows,
            BookingFilterCriteria(sort = BookingSort.HIGHEST_FARE),
            resolver,
            now
        )
        assertEquals("f9e8d7c6b5a4", sortedByFare.first().id)

        // Search by booking ID & drop address
        val byId = AdminBookingsHelper.filterAndSort(
            rows,
            BookingFilterCriteria(dateFilter = BookingDateFilter.ALL, query = "f9e8d7"),
            resolver,
            now
        )
        assertEquals(1, byId.size)
        val byDrop = AdminBookingsHelper.filterAndSort(
            rows,
            BookingFilterCriteria(dateFilter = BookingDateFilter.ALL, query = "Baner"),
            resolver,
            now
        )
        assertEquals(1, byDrop.size)
        assertEquals("Uber", byDrop.first().app)

        // Metrics calculation
        val metrics = AdminBookingsHelper.computeMetrics(todayFiltered)
        assertEquals(2, metrics.totalBookings)
        assertEquals(452.0, metrics.totalEarnings, 0.01)
        assertEquals(2, metrics.completedCount)
        assertEquals(0, metrics.cancelledCount)

        // CSV and Excel SpreadsheetML exports preserve fields cleanly
        val csv = AdminExport.bookingsCsv(todayFiltered, resolver)
        assertTrue(csv.contains("Booking ID") && csv.contains("Santosh Dole") && csv.contains("a1b2c3d4e5f6"))
        val xls = AdminExport.bookingsExcelXml(todayFiltered, resolver)
        assertTrue(xls.contains("<Workbook") && xls.contains("D-Mart Hinjewadi, Pune") && xls.contains("350.00"))
    }

    @Test
    fun connectivityMonitorSanitizesTechnicalHostErrorsCleanly() {
        assertTrue(
            ConnectivityMonitor.isTechnicalNetworkMessage(
                "Unable to resolve host \"firestore.googleapis.com\": No address associated with hostname"
            )
        )
        assertTrue(ConnectivityMonitor.isTechnicalNetworkMessage("Network error: SocketTimeoutException"))
        assertTrue(
            ConnectivityMonitor.isNetworkThrowable(
                java.net.UnknownHostException("firestore.googleapis.com")
            )
        )
        assertFalse(ConnectivityMonitor.isTechnicalNetworkMessage("Please contact admin to activate your plan."))
        assertFalse(ConnectivityMonitor.isNetworkThrowable(IllegalArgumentException("Enter valid mobile")))
    }

    @Test
    fun adminExportUsersVcardDeduplicatesAndFormatsContacts() {
        val users = listOf(
            RegisteredUser(email = "a@gmail.com", username = "Ramesh Patil", mobile = "+91 9876543210", vehicleNo = "MH12AB1234"),
            RegisteredUser(email = "dup@gmail.com", username = "Ramesh Dup", mobile = "9876543210", vehicleNo = "MH12AB1234"),
            RegisteredUser(email = "bad@gmail.com", username = "No Phone", mobile = "123", vehicleNo = "")
        )
        val vcf = AdminExport.usersVcard(users)
        assertTrue(vcf.contains("BEGIN:VCARD") && vcf.contains("FN:RH - Ramesh Patil (MH12AB1234)"))
        assertTrue(vcf.contains("TEL;TYPE=CELL:+919876543210"))
        assertFalse(vcf.contains("Ramesh Dup"))
        assertFalse(vcf.contains("No Phone"))
    }

    @Test
    fun admin7DayRetentionAndAllTimeArchivedTotalsCombineCleanly() {
        val cal = java.util.Calendar.getInstance().apply {
            set(2026, 11, 14, 10, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val now = cal.timeInMillis
        val expectedCutoff = AdminTime.addDays(AdminTime.dayStart(now), -6)
        assertEquals(expectedCutoff, AdminTime.retentionCutoff7d(now))

        val users = listOf(
            RegisteredUser(
                email = "ram@gmail.com",
                username = "Ram",
                mobile = "9876543210",
                archivedRides = 40L,
                archivedEarnings = 12000.0
            ),
            RegisteredUser(
                email = "shyam@gmail.com",
                username = "Shyam",
                mobile = "9876543211",
                archivedRides = 10L,
                archivedEarnings = 2500.0
            )
        )
        val recentBookings = listOf(
            Booking(id = "b1", driverEmail = "ram@gmail.com", app = "Ola", fare = 300.0, bookedAt = now - 60_000L),
            Booking(id = "b2", driverEmail = "shyam@gmail.com", app = "Uber", fare = 500.0, bookedAt = now - 120_000L)
        )
        val resolver = AdminAnalytics.nameResolver(users)

        val allTimeRanked = AdminAnalytics.driverTotalsWithArchived(users, recentBookings, Period.ALL, now, resolver)
        assertEquals(2, allTimeRanked.size)
        assertEquals("ram@gmail.com", allTimeRanked[0].email)
        assertEquals(41, allTimeRanked[0].rides)
        assertEquals(12300.0, allTimeRanked[0].total, 0.01)
        assertEquals(11, allTimeRanked[1].rides)
        assertEquals(3000.0, allTimeRanked[1].total, 0.01)

        val perDriverMap = AdminAnalytics.driverAllTimeMap(users, recentBookings)
        assertEquals(41, perDriverMap["ram@gmail.com"]?.rides)
        assertEquals(12300.0, perDriverMap["ram@gmail.com"]?.total ?: 0.0, 0.01)

        val dash = AdminAnalytics.build(users, recentBookings, now)
        assertEquals(52L, dash.allTimeRides)
        assertEquals(15300.0, dash.allTimeRevenue, 0.01)

        assertFalse(AdminBookingsHelper.VISIBLE_7D_DATE_FILTERS.contains(BookingDateFilter.ALL))
        assertFalse(AdminBookingsHelper.VISIBLE_7D_DATE_FILTERS.contains(BookingDateFilter.MONTH))
        assertTrue(AdminBookingsHelper.VISIBLE_7D_DATE_FILTERS.contains(BookingDateFilter.WEEK))
    }

    @Test
    fun tripForegroundSafetyAndParentDescPreserveValidOffers() {
        // Stale background/notification lastForegroundPkg must not block taps when live active window is valid.
        assertTrue(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = TurboRuntime.UBER,
                fallbackLastFg = "com.android.settings",
                expectedPkg = TurboRuntime.UBER,
                ownPkg = "com.vasant.ridehelper",
                requireSameForeground = true
            )
        )
        // Overlay offer over Google Maps must still allow taps when requireSameForeground = false.
        assertTrue(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = "com.google.android.apps.maps",
                fallbackLastFg = "com.vasant.ridehelper",
                expectedPkg = TurboRuntime.RAPIDO,
                ownPkg = "com.vasant.ridehelper",
                requireSameForeground = false
            )
        )
        // Live Settings, own app, or UPI app must still block taps.
        assertFalse(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = "com.android.settings",
                fallbackLastFg = TurboRuntime.OLA,
                expectedPkg = TurboRuntime.OLA,
                ownPkg = "com.vasant.ridehelper",
                requireSameForeground = false
            )
        )
        assertFalse(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = "com.google.android.apps.nbu.paisa.user",
                fallbackLastFg = TurboRuntime.OLA,
                expectedPkg = TurboRuntime.OLA,
                ownPkg = "com.vasant.ridehelper",
                requireSameForeground = false
            )
        )

        // Parent contentDescription carrying fare/details must NOT be dropped just because one child has distance.
        assertFalse(
            TripAccessibilityService.shouldSkipParentDescription(
                parentDesc = "₹245 · 1.5 km · Indiranagar",
                childTexts = listOf("1.5 km")
            )
        )
        // Full TalkBack wrapper repeating children text IS safely deduplicated.
        assertTrue(
            TripAccessibilityService.shouldSkipParentDescription(
                parentDesc = "₹260 · 2.1 km · Match",
                childTexts = listOf("₹260", "2.1 km", "Match")
            )
        )
    }

    @Test
    fun upiUsageTransitionPausesSmoothlyAndResumesOnExit() {
        val gpay = "com.google.android.apps.nbu.paisa.user"
        assertTrue(TripAccessibilityService.isSensitivePaymentOrBankingApp(gpay))
        assertFalse(TripAccessibilityService.isSensitivePaymentOrBankingApp("com.google.android.inputmethod.latin"))
        assertFalse(TripAccessibilityService.isSensitivePaymentOrBankingApp(TurboRuntime.UBER))

        // 1. Entering GPay marks UPI foreground active
        val enter = TurboForegroundService.stepUpiUsageEvent(
            pkg = gpay,
            eventTs = 10_000L,
            isForegroundEv = true,
            isBackgroundEv = false,
            isStoppedEv = false,
            latestPkg = TurboRuntime.UBER,
            latestTs = 9_000L,
            activeUpiPkg = "",
            newestSensitiveTs = 0L,
            upiClosedAfterSeen = false
        )
        assertEquals(gpay, enter.latestPkg)
        assertFalse(enter.upiClosedAfterSeen)

        // 2. Brief internal GPay activity pause (<250ms) does not flicker/resume prematurely
        val innerPause = TurboForegroundService.stepUpiUsageEvent(
            pkg = gpay,
            eventTs = 10_100L,
            isForegroundEv = false,
            isBackgroundEv = true,
            isStoppedEv = false,
            latestPkg = enter.latestPkg,
            latestTs = enter.latestTs,
            activeUpiPkg = enter.activeUpiPkg,
            newestSensitiveTs = enter.newestSensitiveTs,
            upiClosedAfterSeen = enter.upiClosedAfterSeen
        )
        assertFalse(innerPause.upiClosedAfterSeen)

        // 3. Returning to Uber (or stopping GPay) marks UPI closed immediately
        val backToUber = TurboForegroundService.stepUpiUsageEvent(
            pkg = TurboRuntime.UBER,
            eventTs = 10_500L,
            isForegroundEv = true,
            isBackgroundEv = false,
            isStoppedEv = false,
            latestPkg = innerPause.latestPkg,
            latestTs = innerPause.latestTs,
            activeUpiPkg = innerPause.activeUpiPkg,
            newestSensitiveTs = innerPause.newestSensitiveTs,
            upiClosedAfterSeen = innerPause.upiClosedAfterSeen
        )
        assertTrue(backToUber.upiClosedAfterSeen)
        assertEquals(TurboRuntime.UBER, backToUber.latestPkg)

        // 4. Stopping UPI directly (even without next foreground event) also triggers immediate resume
        val stoppedUpi = TurboForegroundService.stepUpiUsageEvent(
            pkg = gpay,
            eventTs = 10_400L,
            isForegroundEv = false,
            isBackgroundEv = true,
            isStoppedEv = true,
            latestPkg = enter.latestPkg,
            latestTs = enter.latestTs,
            activeUpiPkg = enter.activeUpiPkg,
            newestSensitiveTs = enter.newestSensitiveTs,
            upiClosedAfterSeen = enter.upiClosedAfterSeen
        )
        assertTrue(stoppedUpi.upiClosedAfterSeen)
    }

    @Test
    fun uberTripRadarLostAndNonAddressLabelsNeverFalseConfirmOrPolluteAddresses() {
        assertTrue(OutcomeText.isLost("Another driver nmatched to this"))
        assertTrue(OutcomeText.isLost("Another driver matched to this"))
        assertTrue(OutcomeText.isLost("Matched to another driver"))
        assertFalse(OutcomeText.isLost("You matched to this trip"))

        assertFalse(OutcomeText.buttonChangeIsProof("Uber", "k", "k"))
        assertFalse(OutcomeText.placesAreProof("Uber", 5_000L))
        assertTrue(OutcomeText.buttonChangeIsProof("Rapido", "k", "k"))
        assertTrue(OutcomeText.placesAreProof("Rapido", 1_000L))
        assertFalse(OutcomeText.placesAreProof("Ola", 1_000L))
        assertTrue(OutcomeText.placesAreProof("Ola", 2_500L))

        val poisoned = RideParser.parse(
            listOf("Uber", "₹819", "4.0 km", "Ride Helper", "Another driver nmatched to this"),
            TurboRuntime.defaultKeywords()
        )
        org.junit.Assert.assertNull(poisoned.pickupAddr)
        org.junit.Assert.assertNull(poisoned.dropAddr)

        val reminderPoisoned = RideParser.parse(
            listOf("₹352", "Important reminders (2)", "Review items soon", "Uber Ride"),
            TurboRuntime.defaultKeywords()
        )
        org.junit.Assert.assertNull(reminderPoisoned.pickupAddr)
        org.junit.Assert.assertNull(reminderPoisoned.dropAddr)

        val olaListHeaderPoisoned = RideParser.parse(
            listOf("1 ride", "Old to New", "Recommended for you", "₹210", "Live 1", "Available 0"),
            TurboRuntime.defaultKeywords()
        )
        org.junit.Assert.assertNull(olaListHeaderPoisoned.pickupAddr)
        org.junit.Assert.assertNull(olaListHeaderPoisoned.dropAddr)

        val olaListRealCard = RideParser.parse(
            listOf(
                "1 ride", "Old to New", "Auto · Cash", "₹210", "₹20/km",
                "1.5 km · 6 mins", "King's Way, Ghorpadi, Pune",
                "4.1 km · 17 mins", "PVR Cinemas Koregaon Park", "Accept"
            ),
            TurboRuntime.defaultKeywords()
        )
        assertEquals(210.0, olaListRealCard.fare, 0.01)
        assertEquals(1.5, olaListRealCard.pickupKm, 0.01)
        assertEquals(4.1, olaListRealCard.tripKm, 0.01)
        assertEquals("King's Way, Ghorpadi, Pune", olaListRealCard.pickupAddr)
        assertEquals("PVR Cinemas Koregaon Park", olaListRealCard.dropAddr)
    }

    @Test
    fun updateAnnouncementOnlyShowsToOlderVersionsAndKeepsNonUpdateBroadcasts() {
        val updateTemplate = com.vasant.cab.FirebaseUserRepo.Announcement(
            message = "A new version of the app is available. Please update for the best experience.",
            active = true,
            showAlert = true,
            mandatoryUpdate = false,
            minAppVersion = "1.0.8"
        )
        assertEquals(true, com.vasant.cab.update.AppUpdater.shouldShowAnnouncement(updateTemplate, "1.0.7"))
        assertEquals(false, com.vasant.cab.update.AppUpdater.shouldShowAnnouncement(updateTemplate, "1.0.8"))
        assertEquals(false, com.vasant.cab.update.AppUpdater.shouldShowAnnouncement(updateTemplate, "1.0.9"))

        val legacyUpdateNoMin = updateTemplate.copy(minAppVersion = "")
        org.junit.Assert.assertNull(
            com.vasant.cab.update.AppUpdater.shouldShowAnnouncement(legacyUpdateNoMin, "1.0.8", null)
        )
        assertEquals(
            false,
            com.vasant.cab.update.AppUpdater.shouldShowAnnouncement(legacyUpdateNoMin, "1.0.8", "1.0.8")
        )
        assertEquals(
            true,
            com.vasant.cab.update.AppUpdater.shouldShowAnnouncement(legacyUpdateNoMin, "1.0.7", "1.0.8")
        )

        val generalNotice = com.vasant.cab.FirebaseUserRepo.Announcement(
            message = "We will be doing short maintenance tonight. The app may be slow for a few minutes.",
            active = true,
            showAlert = true,
            mandatoryUpdate = false,
            minAppVersion = ""
        )
        assertEquals(true, com.vasant.cab.update.AppUpdater.shouldShowAnnouncement(generalNotice, "1.0.8"))
        assertEquals(true, com.vasant.cab.update.AppUpdater.shouldShowAnnouncement(generalNotice, "1.0.9"))

        assertTrue(com.vasant.cab.update.AppUpdater.isUpdateAnnouncementText("New update v1.0.15 ready — tap Install update now"))
        assertTrue(com.vasant.cab.update.AppUpdater.isUpdateAnnouncementText("नवीन व्हर्जन इंस्टॉल करा"))
        assertFalse(com.vasant.cab.update.AppUpdater.isUpdateAnnouncementText("Good morning drivers, drive safely today"))
    }

    @Test
    fun rapidoMultiOrderDistinctFaresDetectsMixedTabAndCardWithoutFlaggingSingleCardExtras() {
        val singleCardWithExtras = listOf("Rapido", "₹68", "+ ₹10", "₹15/km", "1.2 km", "4.0 km", "Accept")
        assertEquals(setOf(78), RideParser.distinctFares(singleCardWithExtras))
        assertFalse(RideParser.hasMultipleDistinctFares(singleCardWithExtras))

        val mixedTabAndCard = listOf("₹438", "₹68", "1.2 km", "Kharadi", "4.0 km", "Viman Nagar", "Accept")
        assertEquals(setOf(438, 68), RideParser.distinctFares(mixedTabAndCard))
        assertTrue(RideParser.hasMultipleDistinctFares(mixedTabAndCard))
    }

    @Test
    fun declinePickIgnoresAddressWordsAndRapidoTabRankerPrioritizesStrictlyHigherTab() {
        val accept = DeclinePick.Node(text = "Accept", left = 180, top = 800, right = 900, bottom = 900, clickable = true)
        val bypassAddr = DeclinePick.Node(text = "Bypass Road, Pune", left = 40, top = 520, right = 700, bottom = 580, clickable = false)
        val closeAddr = DeclinePick.Node(text = "Close to Station", left = 40, top = 600, right = 700, bottom = 660, clickable = false)
        val closeIcon = DeclinePick.Node(text = "×", left = 40, top = 800, right = 140, bottom = 900, clickable = true)
        val picked = DeclinePick.pick(listOf(bypassAddr, closeAddr, closeIcon, accept), accept, 2.5f, arrayOf("accept"))
        org.junit.Assert.assertEquals(2, picked)

        val tabs = listOf(
            RapidoTabRanker.TabCandidate(0, "200:68", 68.0),
            RapidoTabRanker.TabCandidate(1, "400:438", 438.0)
        )
        val higher = RapidoTabRanker.pickNext(
            tabs = tabs,
            triedAtMs = emptyMap(),
            nowMs = 10_000L,
            minFareOk = { it >= 50.0 },
            minExclusiveFare = 69.0
        )
        org.junit.Assert.assertNotNull(higher)
        org.junit.Assert.assertEquals(438.0, higher!!.fare, 0.01)

        val noneHigher = RapidoTabRanker.pickNext(
            tabs = tabs,
            triedAtMs = emptyMap(),
            nowMs = 10_000L,
            minFareOk = { it >= 50.0 },
            minExclusiveFare = 439.0
        )
        org.junit.Assert.assertNull(noneHigher)

        // Sensitive banking matcher rejects false-positive words like playback/credentialmanager/powerbank
        assertFalse(TripAccessibilityService.isSensitivePaymentOrBankingApp("com.example.playback"))
        assertFalse(TripAccessibilityService.isSensitivePaymentOrBankingApp("com.android.credentialmanager"))
        assertFalse(TripAccessibilityService.isSensitivePaymentOrBankingApp("com.company.powerbank"))
        assertTrue(TripAccessibilityService.isSensitivePaymentOrBankingApp("com.hdfcbank.pay"))
        assertTrue(TripAccessibilityService.isSensitivePaymentOrBankingApp("com.bankofindia.mobile"))
        assertTrue(TripAccessibilityService.isSensitivePaymentOrBankingApp("com.dreamplug.androidapp"))
    }

    @Test
    fun paytmNotificationParserReadsOnlyPaytmIncomingCreditsAndBookingsDefaultToday() {
        assertEquals(BookingDateFilter.TODAY, BookingFilterCriteria().dateFilter)
        assertTrue(PaytmNotificationParser.isAdminSessionAuthorized(isLoggedIn = true, isSuperAdmin = true))
        assertFalse(PaytmNotificationParser.isAdminSessionAuthorized(isLoggedIn = true, isSuperAdmin = false))
        assertFalse(PaytmNotificationParser.isAdminSessionAuthorized(isLoggedIn = false, isSuperAdmin = true))
        assertFalse(PaytmNotificationParser.isAdminSessionAuthorized(isLoggedIn = false, isSuperAdmin = false))

        // Strictly rejects non-PhonePe packages (Paytm, GPay, SMS, etc.)
        assertNull(
            PaytmNotificationParser.parseIncomingCredit(
                "net.one97.paytm",
                listOf("Received ₹299 from Rahul Sharma"),
                1_700_000_000_000L
            )
        )
        assertNull(
            PaytmNotificationParser.parseIncomingCredit(
                "com.google.android.apps.nbu.paisa.user",
                listOf("Rahul paid you ₹299"),
                1_700_000_000_000L
            )
        )

        // Parses consumer PhonePe incoming payment notifications cleanly
        val credit1 = PaytmNotificationParser.parseIncomingCredit(
            PaytmNotificationParser.PKG_PHONEPE,
            listOf("Money Received!", "Received ₹299.00 from Rahul Sharma. Balance ₹1,500"),
            1_700_000_001_000L
        )
        assertNotNull(credit1)
        assertEquals(299, credit1!!.amountRs)
        assertEquals("Rahul Sharma", credit1.payerName)

        // Parses PhonePe Business & "sent ₹X to you" incoming notifications
        val credit2 = PaytmNotificationParser.parseIncomingCredit(
            PaytmNotificationParser.PKG_PHONEPE_BUSINESS,
            listOf("Payment Received", "₹180 received from Suresh Patil via PhonePe UPI"),
            1_700_000_002_000L
        )
        assertNotNull(credit2)
        assertEquals(180, credit2!!.amountRs)
        assertEquals("Suresh Patil", credit2.payerName)

        val credit3 = PaytmNotificationParser.parseIncomingCredit(
            PaytmNotificationParser.PKG_PHONEPE,
            listOf("Vikram Kale sent ₹100 to you"),
            1_700_000_003_000L
        )
        assertNotNull(credit3)
        assertEquals(100, credit3!!.amountRs)
        assertEquals("Vikram Kale", credit3.payerName)

        assertTrue(PaytmNotificationParser.isSupportedPaymentPackage(PaytmNotificationParser.PKG_PAYTM_BUSINESS))
        val paytmCredit = PaytmNotificationParser.parseIncomingCredit(
            PaytmNotificationParser.PKG_PAYTM_BUSINESS,
            listOf("Payment Received", "Received ₹250 from Meera Shah via Paytm"),
            1_700_000_002_500L
        )
        assertNotNull(paytmCredit)
        assertEquals(250, paytmCredit!!.amountRs)
        assertEquals("Paytm Business", paytmCredit.appLabel())

        // Rejects outgoing payments, failed alerts, promos, settlements, and collect requests
        assertNull(
            PaytmNotificationParser.parseIncomingCredit(
                PaytmNotificationParser.PKG_PHONEPE,
                listOf("Paid ₹299 to Rahul Sharma"),
                1_700_000_004_000L
            )
        )
        assertNull(
            PaytmNotificationParser.parseIncomingCredit(
                PaytmNotificationParser.PKG_PHONEPE,
                listOf("You sent ₹299 to Rahul Sharma"),
                1_700_000_004_500L
            )
        )
        assertNull(
            PaytmNotificationParser.parseIncomingCredit(
                PaytmNotificationParser.PKG_PHONEPE,
                listOf("₹299 debited from PhonePe Bank Account"),
                1_700_000_005_000L
            )
        )
        assertNull(
            PaytmNotificationParser.parseIncomingCredit(
                PaytmNotificationParser.PKG_PHONEPE,
                listOf("Win cashback up to ₹500 received on your next order!"),
                1_700_000_006_000L
            )
        )
        assertNull(
            PaytmNotificationParser.parseIncomingCredit(
                PaytmNotificationParser.PKG_PHONEPE,
                listOf("Payment of ₹299 failed"),
                1_700_000_007_000L
            )
        )
        assertNull(
            PaytmNotificationParser.parseIncomingCredit(
                PaytmNotificationParser.PKG_PHONEPE_BUSINESS,
                listOf("Settlement of ₹1,500.00 processed to your bank"),
                1_700_000_008_000L
            )
        )
        val hindiCredit = PaytmNotificationParser.parseIncomingCredit(
            PaytmNotificationParser.PKG_PHONEPE_BUSINESS,
            listOf("₹299 मिले"),
            1_700_000_009_000L
        )
        assertNotNull(hindiCredit)
        assertEquals(299, hindiCredit!!.amountRs)
    }

    @Test
    fun upiPaymentHelperBuildsMerchantUriAndValidQrMatrix() {
        val uri = UpiPaymentHelper.buildPaymentUriString(
            amountRs = 299,
            planLabel = "30 Days",
            driverName = "Rahul & Patil!",
            driverMobile = "+91 98765 43210"
        )
        assertTrue(uri.startsWith("upi://pay?"))
        assertTrue(uri.contains("pa=garjevithal%40ybl"))
        assertTrue(uri.contains("pn=Garje%20Vasant"))
        assertTrue(uri.contains("am=299.00"))
        assertTrue(uri.contains("cu=INR"))
        assertTrue(uri.contains("tn=Rahul%20Patil%2030%20Days%203210"))

        val grid = QrMatrixEncoder.encode(uri)
        assertNotNull(grid)
        assertEquals(grid!!.size, grid[0].size)
        assertTrue("Expected valid QR grid >= 29x29", grid.size >= 29)
        // Top-left finder corners and dark module check
        assertTrue(grid[0][0])
        assertTrue(grid[0][6])
        assertTrue(grid[6][0])
        assertTrue(grid[6][6])
        assertTrue(grid[grid.size - 8][8])
    }

    @Test
    fun safeForegroundForTapAllowsOverlayPillWhileBlockingUpiAndSettings() {
        val own = "com.vasant.ridehelper"
        val driver = "com.olacabs.oladriver"

        // Transient overlay/ownPkg focus must not abort driver-card tap when requireSameForeground == false
        assertTrue(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = own,
                fallbackLastFg = driver,
                expectedPkg = driver,
                ownPkg = own,
                requireSameForeground = false
            )
        )
        assertTrue(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = null,
                fallbackLastFg = own,
                expectedPkg = driver,
                ownPkg = own,
                requireSameForeground = false
            )
        )

        // Settings, installers, and UPI/banking apps must always block taps
        assertFalse(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = "com.android.settings",
                fallbackLastFg = driver,
                expectedPkg = driver,
                ownPkg = own,
                requireSameForeground = false
            )
        )
        assertFalse(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = "com.phonepe.app",
                fallbackLastFg = driver,
                expectedPkg = driver,
                ownPkg = own,
                requireSameForeground = false
            )
        )
        assertFalse(
            TripAccessibilityService.isSafeForegroundForTap(
                activePkg = own,
                fallbackLastFg = own,
                expectedPkg = driver,
                ownPkg = own,
                requireSameForeground = true
            )
        )
    }

    @Test
    fun maxPickupAndMaxDropKmFilterAndSkipReasons() {
        TurboRuntime.minFare = 100.0
        TurboRuntime.maxPickupKm = 0.0
        TurboRuntime.maxDropKm = 0.0
        // 0 means no limit
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.RAPIDO, 150.0, 8.5, false, false, false, -1.0, 25.0))

        TurboRuntime.maxPickupKm = 3.0
        TurboRuntime.maxDropKm = 12.0
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.RAPIDO, 150.0, 3.0, false, false, false, -1.0, 12.0))
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.RAPIDO, 150.0, -1.0, false, false, false, -1.0, -1.0))
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.RAPIDO, 150.0, 3.1, false, false, false, -1.0, 5.0))
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.RAPIDO, 150.0, 2.0, false, false, false, -1.0, 12.5))

        assertEquals(
            "Pickup 3.1 km > max 3 km",
            TurboRuntime.skipReason(TurboRuntime.RAPIDO, 150.0, 3.1, 5.0)
        )
        assertEquals(
            "Drop 12.5 km > max 12 km",
            TurboRuntime.skipReason(TurboRuntime.RAPIDO, 150.0, 2.0, 12.5)
        )
    }

    @Test
    fun parseAreasCapsAtTwoHundredAndDeduplicates() {
        val raw = (1..205).joinToString(", ") { "Pune Area $it" } + ", Pune Area 1"
        val parsed = TurboRuntime.parseAreas(raw)
        assertEquals(TurboRuntime.MAX_GOTO_AREAS, parsed.size)
        assertEquals("Pune Area 1", parsed.first())
        assertEquals("Pune Area 200", parsed.last())
        assertEquals(200, parsed.distinctBy { it.lowercase() }.size)
    }

    @Test
    fun driverHealthStatusAndExactFormattingWorkSafely() {
        val healthy = DriverHealthStatus(
            engineEnabled = true,
            rtActive = true,
            rtPaired = true,
            rtStatus = "Running",
            accessibilityOn = true,
            devOptionsOn = false,
            overlayOk = true,
            notifAccessOk = true,
            batteryOk = true,
            oemSecurityBlocked = false,
            deviceModel = "OnePlus CPH2447",
            updatedAt = 1_797_400_000_000L
        )
        assertTrue(healthy.isHealthy())
        assertFalse(healthy.hasCriticalIssue())
        assertTrue(healthy.summaryBadge().contains("Settings OK"))
        assertTrue(healthy.summaryBadge().contains("RT ON"))
        assertNull(DriverHealthStatus.fromJson(null))

        val broken = healthy.copy(accessibilityOn = false, rtActive = false)
        assertFalse(broken.isHealthy())
        assertTrue(broken.hasCriticalIssue())
        assertTrue(broken.issuesList().contains("Accessibility OFF"))
        assertTrue(broken.summaryBadge().contains("Acc OFF"))
        assertFalse(healthy.fingerprint() == broken.fingerprint())

        val cal = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 16, 14, 25, 45)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val secFormatted = AdminFormat.dateTimeSec(cal.timeInMillis)
        assertTrue("Expected :45 seconds in '$secFormatted'", secFormatted.contains(":25:45"))
    }

    @Test
    fun skipReasonNeverBlamesBelowMinFareWhenRuleIsDifferent() {
        TurboRuntime.minFare = 100.0
        assertEquals(
            "Below minimum fare (₹80 < ₹100)",
            TurboRuntime.skipReason(TurboRuntime.RAPIDO, 80.0)
        )
        TurboRuntime.dryRun = true
        assertEquals(
            "Dry run mode active",
            TurboRuntime.skipReason(TurboRuntime.RAPIDO, 250.0)
        )
        TurboRuntime.dryRun = false
        TurboRuntime.dailyLimit = 2
        TurboRuntime.acceptedToday = 2
        assertEquals(
            "Daily trip limit reached (2/2)",
            TurboRuntime.skipReason(TurboRuntime.RAPIDO, 250.0)
        )
        TurboRuntime.dailyLimit = 0
        TurboRuntime.acceptedToday = 0
    }

    @Test
    fun actionableTelemetryRejectsFilterSkipsAndKeepsCrashesAndLogicErrors() {
        assertFalse(FirebaseUserRepo.isActionableTelemetryReason("Skipped: Below minimum fare (₹45 < ₹200)"))
        assertFalse(FirebaseUserRepo.isActionableTelemetryReason("Skipped (auto-decline): Pickup 4.2 km > max 3 km"))
        assertFalse(FirebaseUserRepo.isActionableTelemetryReason("Outside Go-To areas (Airport)"))
        assertFalse(FirebaseUserRepo.isActionableTelemetryReason("Dry run mode active"))
        assertTrue(FirebaseUserRepo.isActionableTelemetryReason("CRASH: main: android.app.RemoteServiceException"))
        assertTrue(FirebaseUserRepo.isActionableTelemetryReason("Logic: Real-Touch blocked by OEM (Xiaomi)"))
        assertTrue(FirebaseUserRepo.isActionableTelemetryReason("Slow tap 148ms (>80ms target) via Helper touch"))
        assertTrue(FirebaseUserRepo.isActionableTelemetryReason("Driver app notification: ride unavailable"))
        assertTrue(FirebaseUserRepo.isActionableTelemetryReason("Offer vanished before Accept enabled"))
        assertTrue(FirebaseUserRepo.isActionableTelemetryReason("Accepted: rideId=12; via=HelperTap(0ms); q=1ms; s=18ms"))
        assertTrue(FirebaseUserRepo.isActionableTelemetryReason("Offer closed without confirmation screen clues=[Accept|₹345]"))
    }

    @Test
    fun retainTelemetryIndicesKeepsMissedAndLogicOverRoutineAccepted() {
        val reasons = mutableListOf(
            "Accepted: rideId=1",
            "Driver app reported ride unavailable | q=2ms",
            "Accepted: rideId=2",
            "Logic: Offer parsed (₹210) but Accept unmatched",
            "Accepted: rideId=3",
            "Accepted: rideId=4",
            "Accepted: rideId=5"
        )
        val retained = FirebaseUserRepo.retainTelemetryIndices(reasons, maxEvents = 4)
        val keptReasons = retained.map { reasons[it] }
        assertEquals(4, keptReasons.size)
        assertTrue(keptReasons.contains("Driver app reported ride unavailable | q=2ms"))
        assertTrue(keptReasons.contains("Logic: Offer parsed (₹210) but Accept unmatched"))
        assertTrue(keptReasons.contains("Accepted: rideId=4"))
        assertTrue(keptReasons.contains("Accepted: rideId=5"))
        assertFalse(keptReasons.contains("Accepted: rideId=1"))
    }

    @Test
    fun olaSubscriptionModalAndGoogleMapAreNeverTreatedAsOfferOrAddress() {
        assertTrue(ButtonText.isDialogAck("योजना सम्पूर्ण चुन"))
        assertTrue(ButtonText.isDialogAck("Pay ₹25"))
        val modalLines = listOf(
            "कालबाह्य - वैधता संपली",
            "₹849",
            "20 Dec 2026, 12:01 am",
            "Pay ₹25",
            "More Options",
            "योजना सम्पूर्ण चुन"
        )
        assertTrue(OutcomeText.isNonOfferScreen(modalLines))
        assertTrue(RideParser.isNonTripPromo(modalLines.joinToString(" ")))
        val parsedModal = RideParser.parse(modalLines, TurboRuntime.defaultKeywords())
        assertNull(parsedModal.pickupAddr)
        assertNull(parsedModal.dropAddr)

        val realOffer = listOf(
            "₹208",
            "0.5 km",
            "Dr. Pet, Lane Number 6 Madhav Nagar Dhanori Pune",
            "3.2 km",
            "Google Map",
            "Accept"
        )
        val parsedOffer = RideParser.parse(realOffer, TurboRuntime.defaultKeywords())
        assertEquals(208.0, parsedOffer.fare, 0.01)
        assertEquals("Dr. Pet, Lane Number 6 Madhav Nagar Dhanori Pune", parsedOffer.pickupAddr)
        assertNull(parsedOffer.dropAddr)
        assertTrue(OutcomeText.looksLikeOffer(realOffer, TurboRuntime.defaultKeywords()))

        val navOverlay = listOf("₹194", "1.0 km", "Map Marker", "2.0 km", "पिक-अप वर जा")
        assertTrue(OutcomeText.isPostAccept("पिक-अप वर जा"))
        assertTrue(OutcomeText.hasStrongPostAccept(listOf("पिक-अप वर जा")))
        val parsedNav = RideParser.parse(navOverlay, TurboRuntime.defaultKeywords())
        assertNull(parsedNav.pickupAddr)
        assertNull(parsedNav.dropAddr)
    }

    @Test
    fun formatTapAxisAndSafeTapPointGuardBounds() {
        assertEquals("66%,50%@1080x2400", TripAccessibilityService.formatTapAxis(722, 1206, 1080, 2400))
        assertEquals("", TripAccessibilityService.formatTapAxis(0, 1206, 1080, 2400))
        assertTrue(TripAccessibilityService.isSafeTapPoint(722, 1206, 1080, 2400))
        assertFalse(TripAccessibilityService.isSafeTapPoint(3, 1206, 1080, 2400))
        assertFalse(TripAccessibilityService.isSafeTapPoint(722, 2390, 1080, 2400))
        assertTrue(HelperTap.isTouchInjectionFailureLine("ERR inject refused (down=false, up=false)"))
        assertFalse(HelperTap.isTouchInjectionFailureLine("WARN fast tap refused; using normal touch fallback"))
        assertFalse(HelperTap.isTouchInjectionFailureLine("WARN fast-tap exception: SecurityException"))
        assertTrue(HelperTap.isTouchInjectionFailureLine("ERR input tap SecurityException"))
        assertFalse(HelperTap.isTouchInjectionFailureLine("OK fast tap injected at 425,786"))
        assertEquals("0", DeviceTuning.fastScaleValueFor("window_animation_scale"))
        assertEquals("0", DeviceTuning.fastScaleValueFor("transition_animation_scale"))
        assertEquals("0", DeviceTuning.fastScaleValueFor("animator_duration_scale"))
    }

    @Test
    fun rideCardWithWalletOrSingleDistanceIsNotRejectedAsAdPromo() {
        val walletCard = listOf(
            "Auto • Wallet",
            "₹145",
            "1.4 km · 5 mins",
            "Shivaji Nagar, Pune",
            "Bonus ₹15",
            "Accept"
        )
        val trip = RideParser.parse(walletCard, TurboRuntime.defaultKeywords())
        org.junit.Assert.assertEquals(145.0, trip.fare, 0.01)
        assertTrue(trip.pickupKm >= 1.4)
        assertFalse(RideParser.isHardAdPromo(walletCard.joinToString(" ")))
        assertTrue(RideParser.isHardAdPromo("Ad Choices Icon Sponsored Hero Exchange Bike"))
    }

    @Test
    fun adminSoundBoxLanguageTextAndRingerRulesWork() {
        assertEquals(AdminSoundBox.MODE_HI, AdminSoundBox.resolveLanguage("hi", AdminSoundBox.MODE_AUTO))
        assertEquals(AdminSoundBox.MODE_HI, AdminSoundBox.resolveLanguage("mr", AdminSoundBox.MODE_AUTO))
        assertEquals(AdminSoundBox.MODE_EN, AdminSoundBox.resolveLanguage("en", AdminSoundBox.MODE_AUTO))
        assertEquals(AdminSoundBox.MODE_HI, AdminSoundBox.resolveLanguage("en", AdminSoundBox.MODE_HI))
        assertEquals(AdminSoundBox.MODE_EN, AdminSoundBox.resolveLanguage("hi", AdminSoundBox.MODE_EN))

        assertEquals(
            "फ़ोनपे पर Rahul Sharma से 299 रुपये प्राप्त हुए",
            AdminSoundBox.buildAnnouncementText(AdminSoundBox.MODE_HI, 299, "Rahul   Sharma")
        )
        assertEquals(
            "फ़ोनपे पर 149 रुपये प्राप्त हुए",
            AdminSoundBox.buildAnnouncementText(AdminSoundBox.MODE_HI, 149, "")
        )
        assertEquals(
            "299 rupees received from Rahul Sharma on PhonePe",
            AdminSoundBox.buildAnnouncementText(AdminSoundBox.MODE_EN, 299, "Rahul Sharma")
        )
        assertEquals(
            "149 rupees received on PhonePe",
            AdminSoundBox.buildAnnouncementText(AdminSoundBox.MODE_EN, 149, "")
        )

        // Normal ringer: audio + vibrate ON when SoundBox enabled & not in call
        assertTrue(
            AdminSoundBox.shouldPlayAudio(
                android.media.AudioManager.RINGER_MODE_NORMAL,
                android.media.AudioManager.MODE_NORMAL,
                true
            )
        )
        assertTrue(
            AdminSoundBox.shouldVibrate(
                android.media.AudioManager.RINGER_MODE_NORMAL,
                true
            )
        )

        // Vibrate mode: vibrate ON, audio OFF
        assertFalse(
            AdminSoundBox.shouldPlayAudio(
                android.media.AudioManager.RINGER_MODE_VIBRATE,
                android.media.AudioManager.MODE_NORMAL,
                true
            )
        )
        assertTrue(
            AdminSoundBox.shouldVibrate(
                android.media.AudioManager.RINGER_MODE_VIBRATE,
                true
            )
        )

        // Silent mode: both OFF
        assertFalse(
            AdminSoundBox.shouldPlayAudio(
                android.media.AudioManager.RINGER_MODE_SILENT,
                android.media.AudioManager.MODE_NORMAL,
                true
            )
        )
        assertFalse(
            AdminSoundBox.shouldVibrate(
                android.media.AudioManager.RINGER_MODE_SILENT,
                true
            )
        )

        // Active phone call mutes voice, SoundBox OFF disables both
        assertFalse(
            AdminSoundBox.shouldPlayAudio(
                android.media.AudioManager.RINGER_MODE_NORMAL,
                android.media.AudioManager.MODE_IN_CALL,
                true
            )
        )
        assertFalse(
            AdminSoundBox.shouldPlayAudio(
                android.media.AudioManager.RINGER_MODE_NORMAL,
                android.media.AudioManager.MODE_NORMAL,
                false
            )
        )
        assertFalse(
            AdminSoundBox.shouldVibrate(
                android.media.AudioManager.RINGER_MODE_NORMAL,
                false
            )
        )
    }

    @Test
    fun nonOfferDialogsAndConfirmedStatusLabelsAreIgnored() {
        // Real cases captured in v1.0.12 Admin telemetry
        assertTrue(ButtonText.isDialogAck("ठीक आहे"))
        assertTrue(ButtonText.isDialogAck("सक्षम करा"))
        assertTrue(ButtonText.isDialogAck("OK"))
        assertFalse(ButtonText.isDialogAck("Accept"))
        assertFalse(ButtonText.isDialogAck("ACCEPT IN 2"))
        assertFalse(ButtonText.isDialogAck("Confirm"))

        assertTrue(ButtonText.isNonButtonLabel("Pune_East_MC Confirmed"))
        assertTrue(ButtonText.isNonButtonLabel("View"))
        assertTrue(ButtonText.isNonButtonLabel("View Details"))
        assertFalse(ButtonText.isAccept("View", arrayOf("Accept", "Confirm")))
        assertFalse(ButtonText.isAccept("Pune_East_MC Confirmed", arrayOf("Accept", "Confirm")))
        assertTrue(ButtonText.isAccept("Confirm", arrayOf("Accept", "Confirm")))
        assertTrue(ButtonText.isAccept("ACCEPT", TurboRuntime.defaultKeywords()))

        val autoPriority = RideParser.parse(listOf("ऑटो प्रायोरिटी", "₹60 + ₹10", "0.3 km", "Accept"), arrayOf("Accept"))
        assertEquals(70.0, autoPriority.fare, 0.01)
        assertEquals(0.3, autoPriority.pickupKm, 0.01)
        assertFalse(RideParser.hasMultipleDistinctFares(listOf("ऑटो प्रायोरिटी", "₹60 + ₹10", "0.3 km", "Accept")))

        val autoCard = RideParser.parse(listOf("ऑटो", "₹45 + ₹10", "0.7 km", "Accept"), arrayOf("Accept"))
        assertEquals(55.0, autoCard.fare, 0.01)
        assertEquals(0.7, autoCard.pickupKm, 0.01)
        assertFalse(RideParser.hasMultipleDistinctFares(listOf("ऑटो", "₹45 + ₹10", "0.7 km", "Accept")))

        assertTrue(OutcomeText.isNonOfferScreen(listOf("बुकिंग रद्द झाली आहे", "बुकिंग यशस्वीरित्या रद्द झाली.", "ठीक आहे")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("रद्द का करायचे?", "Customer asked me to cancel", "Unable to contact the customer")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("मोबाइल डेटा अक्षम केला आहे", "हा अँप वापरण्यासाठी, कृपया मोबाइल डेटा सक्षम करा")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("Close sheet", "sheet icon", "Pune_East_MC Confirmed")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("मिस्ड", "गो टू", "तुमची ऑर्डर चुकली")))
        assertTrue(OutcomeText.isLost("तुमची ऑर्डर चुकली"))
        assertTrue(OutcomeText.isLost("मिस्ड"))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("Google Map", "260 meters, Emerald Isle Row House", "260 m")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("Battery is low or draining fast", "Connect charger and try killing the apps")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("Category Icon", "ola_logo", "Auto")))

        assertFalse(OutcomeText.isNonOfferScreen(listOf("OLA Auto · Cash", "₹40", "₹21/km", "1.8 km · 7 mins", "1.9 km · 9 mins", "ACCEPT")))
        assertFalse(OutcomeText.isNonOfferScreen(listOf("Bike", "₹85", "1.2 km", "3.4 km", "Accept")))
    }

    @Test
    fun englishHindiMarathiAcceptButtonsMatchAcrossOlaUberRapidoAndBharatTaxi() {
        val pkgs = listOf(TurboRuntime.OLA, TurboRuntime.UBER, TurboRuntime.RAPIDO, TurboRuntime.BHARAT_TAXI)
        val acceptLabels = listOf(
            "Accept", "Confirm", "Match", "Accept Ride",
            "स्वीकार करें", "पुष्टि करें", "मंज़ूर", "कन्फर्म करें", "मैच करें", "एक्सेप्ट करें",
            "स्वीकारा", "स्वीकार करा", "पुष्टी करा", "मान्य करा", "कन्फर्म करा", "मॅच करा", "होकार"
        )
        val nonAcceptLabels = listOf(
            "Reject", "Decline", "नाकारा", "इनकार", "नको",
            "Accepting", "स्वीकारत आहे", "राइड स्वीकारली", "पुष्टी झाली", "मैच हो गया"
        )
        for (pkg in pkgs) {
            val words = TurboRuntime.effectiveKeywordsFor(pkg)
            for (lbl in acceptLabels) {
                assertTrue("$pkg should match accept label: $lbl", ButtonText.isAccept(lbl, words))
            }
            for (lbl in nonAcceptLabels) {
                assertFalse("$pkg must reject non-accept label: $lbl", ButtonText.isAccept(lbl, words))
            }
        }
    }

    @Test
    fun gotoFilterChecksDropAddressOnlyAndNeverAcceptsOnPickupMatch() {
        val targets = arrayOf("Hadapsar", "Kharadi")
        val cardPickupOnlyMatch = listOf(
            "₹213",
            "1.8 km",
            "Hadapsar Pune - Seasons Mall",
            "18.5 km",
            "Pimpri Chinchwad, Maharashtra",
            "Accept"
        )
        val parsedWrongDrop = RideParser.parse(cardPickupOnlyMatch, arrayOf("Accept"))
        assertEquals("Hadapsar Pune - Seasons Mall", parsedWrongDrop.pickupAddr)
        assertEquals("Pimpri Chinchwad, Maharashtra", parsedWrongDrop.dropAddr)
        assertFalse(PlaceMatch.matchesTrip(parsedWrongDrop.pickupAddr, parsedWrongDrop.dropAddr, cardPickupOnlyMatch, targets))

        val cardDropMatch = listOf(
            "₹195",
            "2.1 km",
            "Pimpri Chinchwad, Maharashtra",
            "19.0 km",
            "Hadapsar Pune - Magarpatta",
            "Accept"
        )
        val parsedRightDrop = RideParser.parse(cardDropMatch, arrayOf("Accept"))
        assertTrue(PlaceMatch.matchesTrip(parsedRightDrop.pickupAddr, parsedRightDrop.dropAddr, cardDropMatch, targets))
    }

    @Test
    fun fareLooksWrongBlocksMisreadFaresWhileAllowingGenuineLongTrips() {
        assertTrue(RideParser.fareLooksWrong(2400.0, 3.0))
        assertTrue(RideParser.fareLooksWrong(6000.0, -1.0))
        assertTrue(RideParser.fareLooksWrong(25000.0, 300.0))
        assertFalse(RideParser.fareLooksWrong(2200.0, 60.0))
        assertFalse(RideParser.fareLooksWrong(1500.0, 1.0))

        TurboRuntime.minFare = 100.0
        assertFalse(TurboRuntime.shouldAccept(TurboRuntime.RAPIDO, 2400.0, 1.0, false, false, false, -1.0, 3.0))
        assertTrue(TurboRuntime.skipReason(TurboRuntime.RAPIDO, 2400.0, 1.0, 3.0).startsWith("Fare looks misread"))
        assertTrue(TurboRuntime.shouldAccept(TurboRuntime.OLA, 2200.0, 2.0, false, true, false, -1.0, 60.0))
    }

    @Test
    fun rapidoExtraTipBannerDoesNotTriggerMultiFareAndMarathiDialogsAreIgnored() {
        val singleRapidoWithTip = listOf(
            "Auto",
            "₹45 + ₹10",
            "Customer added ₹20.0 extra",
            "1.2 km",
            "4.5 km",
            "Accept"
        )
        val parsed = RideParser.parse(singleRapidoWithTip, arrayOf("Accept"))
        assertEquals(55.0, parsed.fare, 0.01)
        assertFalse(RideParser.hasMultipleDistinctFares(singleRapidoWithTip))

        val splitRapidoWithTip = listOf(
            "Auto",
            "₹45 + ₹10",
            "Customer added",
            "₹20.0 extra",
            "1.2 km",
            "Accept"
        )
        assertEquals(55.0, RideParser.parse(splitRapidoWithTip, arrayOf("Accept")).fare, 0.01)
        assertFalse(RideParser.hasMultipleDistinctFares(splitRapidoWithTip))

        assertTrue(OutcomeText.isNonOfferScreen(listOf("मोबाईल डेटा अक्षम केला आहे", "हा अ‍ॅप वापरण्यासाठी, कृपया मोबाईल डेटा सक्षम क")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("ऑर्डरची पुष्टी करत आहे")))
        assertTrue(OutcomeText.isPending("ऑर्डरची पुष्टी करत आहे"))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("शीट बंद करा", "सर्व्हिस बंद करायची का?", "तुम्ही सर्व्हिस का स्विच ऑफ करू इच्")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("Google नकाशा", "६० meters, गोळीबार मैदान", "६० m")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("Google Map", "350 meters, Keep right to stay")))
        assertTrue(OutcomeText.isNonOfferScreen(listOf("Close", "Take a photo of yourself to confirm it's your account")))
    }

    @Test
    fun phonePeColonAndParenPayerNamesParseCleanly() {
        val now = 1_766_000_000_000L
        val ev1 = PaytmNotificationParser.parseIncomingCredit(
            PaytmNotificationParser.PKG_PHONEPE,
            listOf("RH - Vishal Garje (MH12SK2886):", "sent ₹30 to you."),
            now
        )
        assertNotNull(ev1)
        assertEquals(30, ev1!!.amountRs)
        assertEquals("RH - Vishal Garje (MH12SK2886)", ev1.payerName)

        val ev2 = PaytmNotificationParser.parseIncomingCredit(
            PaytmNotificationParser.PKG_PHONEPE,
            listOf("Sreeram Andhale:", "sent ₹100 to you."),
            now
        )
        assertNotNull(ev2)
        assertEquals(100, ev2!!.amountRs)
        assertEquals("Sreeram Andhale", ev2.payerName)

        assertEquals(
            "Sachin Sadashiv Mundhe",
            PaytmNotificationParser.extractPayerNameFromSummary("Money received · Sachin Sadashiv Mundhe has sent ₹30 to your bank")
        )
    }

    @Test
    fun allTimeAnalyticsAccumulatesLaunchToDateAcrossArchivedOrphanAndUnarchived() {
        val now = 1_766_000_000_000L
        val tenDaysAgo = now - java.util.concurrent.TimeUnit.DAYS.toMillis(10)
        val users = listOf(
            RegisteredUser(
                email = "ram@gmail.com",
                username = "Ram",
                mobile = "9876543210",
                archivedRides = 20L,
                archivedEarnings = 5000.0
            )
        )
        val bookings7d = listOf(
            Booking(id = "r1", driverEmail = "ram@gmail.com", app = "Rapido", fare = 250.0, bookedAt = now - 60_000L),
            Booking(id = "r2", driverEmail = "ram@gmail.com", app = "Ola", fare = 150.0, bookedAt = now - 120_000L)
        )
        val unarchivedOld = listOf(
            Booking(id = "old1", driverEmail = "ram@gmail.com", app = "Ola", fare = 400.0, bookedAt = tenDaysAgo),
            Booking(id = "old2", driverEmail = "deleted@gmail.com", app = "Rapido", fare = 100.0, bookedAt = tenDaysAgo - 60_000L)
        )
        val snap = AdminAnalytics.build(
            users = users,
            bookings = bookings7d,
            now = now,
            orphanArchivedRides = 5L,
            orphanArchivedEarnings = 900.0,
            unarchivedOldBookings = unarchivedOld
        )
        // 7-day metrics reflect strictly bookings7d
        assertEquals(2, snap.weekRides)
        assertEquals(400.0, snap.weekRevenue, 0.01)
        // All-Time combines archived (20/5000) + orphan (5/900) + unarchived >7d (2/500) + 7d (2/400) = 29 rides / 6800
        assertEquals(29L, snap.allTimeRides)
        assertEquals(6800.0, snap.allTimeRevenue, 0.01)

        val driverAll = AdminAnalytics.driverAllTimeMap(users, bookings7d, unarchivedOld)
        assertEquals(23, driverAll["ram@gmail.com"]?.rides)
        assertEquals(5800.0, driverAll["ram@gmail.com"]?.total ?: 0.0, 0.01)

        val ranked = AdminAnalytics.driverTotalsWithArchived(
            users, bookings7d, Period.ALL, now, AdminAnalytics.nameResolver(users), unarchivedOld
        )
        assertEquals(23, ranked.first { it.email == "ram@gmail.com" }.rides)
        assertEquals(5800.0, ranked.first { it.email == "ram@gmail.com" }.total, 0.01)
    }

    @Test
    fun uberFloatingBubbleWindowIsSkippedWhileRealOfferPopupPasses() {
        assertFalse(TripAccessibilityService.isSubstantialWindowBounds(false, 180, 180, 1080, 2392))
        assertFalse(TripAccessibilityService.isSubstantialWindowBounds(false, 1080, 220, 1080, 2392))
        assertTrue(TripAccessibilityService.isSubstantialWindowBounds(false, 980, 720, 1080, 2392))
        assertTrue(TripAccessibilityService.isSubstantialWindowBounds(true, 0, 0, 1080, 2392))
    }
}
