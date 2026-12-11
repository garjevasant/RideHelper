package com.vasant.cab

import org.junit.After
import org.junit.Assert.assertFalse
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
        TurboRuntime.olaMinFare = 400.0
        TurboRuntime.uberMinFare = 500.0
        TurboRuntime.rapidoMinFare = 300.0
        TurboRuntime.minFare = 400.0
        TurboRuntime.minFarePerKm = 0.0
        TurboRuntime.maxPickupKm = 0.0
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
        org.junit.Assert.assertEquals(40L, TapPolicy.gapFor("Uber"))
        org.junit.Assert.assertEquals(40L, TapPolicy.gapFor("Rapido"))
        assertFalse(OlaCountdown.oneTapBackupDue(0, 39_000_000L, 0L))
        assertTrue(OlaCountdown.oneTapBackupDue(0, 40_000_000L, 0L))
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
    fun authValidatorEnforcesSuperAdminMobileAndSingleDeviceLock() {
        assertTrue(AuthValidator.isSuperAdmin("VasantMonu@gmail.com "))
        assertFalse(AuthValidator.isSuperAdmin("driver@gmail.com"))
        org.junit.Assert.assertEquals("8622006644", AuthValidator.normalizeMobile10("+91 86220-06644"))
        assertTrue(AuthValidator.isValidMobile10("+918622006644"))
        assertFalse(AuthValidator.isValidMobile10("12345"))
        assertTrue(AuthValidator.checkDeviceBinding("", "dev-a"))
        assertTrue(AuthValidator.checkDeviceBinding("dev-a", "dev-a"))
        assertFalse(AuthValidator.checkDeviceBinding("dev-a", "dev-b"))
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
        org.junit.Assert.assertEquals(15L, TapPolicy.gapFor("Uber"))
        org.junit.Assert.assertEquals(120, TapPolicy.holdFor("Uber"))
        org.junit.Assert.assertEquals(30, TapPolicy.maxTaps("Uber"))
        org.junit.Assert.assertEquals(10L, TapPolicy.UBER_ONE_GAPS_MS[0])

        TapPolicy.resetDefaults()
        org.junit.Assert.assertEquals(40L, TapPolicy.gapFor("Uber"))
        org.junit.Assert.assertEquals(25, TapPolicy.holdFor("Uber"))
        org.junit.Assert.assertEquals(20, TapPolicy.maxTaps("Uber"))
        org.junit.Assert.assertEquals(18L, TapPolicy.UBER_ONE_GAPS_MS[0])

        org.junit.Assert.assertEquals(DeviceTuning.ROM_HYPEROS, DeviceTuning.detectRom("Xiaomi", "Redmi", "OS1.0", ""))
        org.junit.Assert.assertEquals(DeviceTuning.ROM_SAMSUNG, DeviceTuning.detectRom("samsung", "samsung", "", ""))

        DuplicateDetector.clear()
        val dk = DuplicateDetector.key("Uber", 250.0, 1.2, 5.0, "Kharadi, Pune", "Airport")
        assertFalse(DuplicateDetector.isDuplicate(dk, 1000L, 30))
        assertTrue(DuplicateDetector.isDuplicate(dk, 5000L, 30))
        assertTrue(AddressEvidence.found("Kharadi Bypass, Pune", null, listOf("Pickup at Kharadi Bypass")))
    }
}
