package io.github.homoland.ohealthconnect.healthconnect

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineType
import io.github.homoland.ohealthconnect.device.ftms.FtmsQrTarget
import io.github.homoland.ohealthconnect.device.ftms.FtmsVendor
import io.github.homoland.ohealthconnect.hook.ftms.FtmsSessionRuntime
import io.github.homoland.ohealthconnect.hook.oppo.HealthConnectHook
import io.github.homoland.ohealthconnect.hook.oppo.OppoHealthDbReader
import io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient
import io.github.homoland.ohealthconnect.xiaomi.MiHomeCallerPolicy
import io.github.homoland.ohealthconnect.xiaomi.MiHomeProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.LocalDate
import java.time.ZoneId

class HealthConnectChainTest {
    private fun memoryPrefsContext(): Pair<Context, MutableMap<String, Any?>> {
        val loader = javaClass.classLoader!!
        val values = linkedMapOf<String, Any?>()
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
            when (method.name) {
                "putString" -> {
                    values[args!![0] as String] = args[1] as? String
                    editor
                }
                "putInt" -> {
                    values[args!![0] as String] = args[1] as Int
                    editor
                }
                "putLong" -> {
                    values[args!![0] as String] = args[1] as Long
                    editor
                }
                "putBoolean" -> {
                    values[args!![0] as String] = args[1] as Boolean
                    editor
                }
                "remove" -> {
                    values.remove(args!![0] as String)
                    editor
                }
                "clear" -> {
                    values.clear()
                    editor
                }
                "commit" -> true
                "apply" -> null
                else -> editor
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args!![0] as String] as? String ?: args[1] as? String
                "getInt" -> values[args!![0] as String] as? Int ?: args[1] as Int
                "getLong" -> values[args!![0] as String] as? Long ?: args[1] as Long
                "getBoolean" -> values[args!![0] as String] as? Boolean ?: args[1] as Boolean
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
        val ctx = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
        return ctx to values
    }

    private fun scaleSample(ts: Long, lbm: Double? = 48.0, bone: Double? = 2.6): ExtractedScaleSample =
        ExtractedScaleSample(
            timestampMs = ts,
            zoneOffsetSeconds = 28800,
            weightKg = 62.5,
            bodyFatPct = 20.0,
            heartRateBpm = 72,
            leanBodyMassKg = lbm,
            boneMassKg = bone,
            bodyWaterMassKg = null,
            bmrKcalPerDay = null,
            deviceModel = "小米体脂秤 S400",
        )

    @Test
    fun insertRecordsWithStrategyBisectsInvalidArgumentAndBreaksEarlyOnTerminalErrors() {
        val items = listOf("ok-0", "ok-1", "bad-2", "ok-3", "ok-4", "ok-5")
        val seenBatches = mutableListOf<List<String>>()
        val progressUpdates = mutableListOf<Pair<Int, Int>>()

        val res = PlatformHealthConnectApi34.insertRecordsWithStrategy(
            items = items,
            batchSize = 4,
            onProgress = { done, total -> progressUpdates += done to total },
        ) { batch ->
            seenBatches += batch.toList()
            if ("bad-2" in batch) {
                PlatformHealthConnectApi34.InsertErrorKind.INVALID_ARGUMENT
            } else {
                PlatformHealthConnectApi34.InsertErrorKind.NONE
            }
        }

        assertTrue(res.allSucceeded)
        assertEquals(5, res.insertedCount)
        assertEquals(setOf(0, 1, 3, 4, 5), res.succeededIndices)
        assertEquals(setOf(2), res.invalidDroppedIndices)
        assertTrue(progressUpdates.isNotEmpty())
        assertEquals(6 to 6, progressUpdates.last())

        val rateLimitBatches = mutableListOf<List<String>>()
        val rateLimited = PlatformHealthConnectApi34.insertRecordsWithStrategy(
            items = listOf("a", "b", "c", "d", "e", "f"),
            batchSize = 2,
        ) { batch ->
            rateLimitBatches += batch.toList()
            if ("c" in batch) PlatformHealthConnectApi34.InsertErrorKind.RATE_LIMITED
            else PlatformHealthConnectApi34.InsertErrorKind.NONE
        }
        assertFalse(rateLimited.allSucceeded)
        assertEquals(2, rateLimited.insertedCount)
        assertEquals(setOf(0, 1), rateLimited.succeededIndices)
        assertEquals(PlatformHealthConnectApi34.InsertErrorKind.RATE_LIMITED, rateLimited.terminalError)
        assertEquals(2, rateLimitBatches.size)

        val timeoutBatches = mutableListOf<List<String>>()
        val timedOut = PlatformHealthConnectApi34.insertRecordsWithStrategy(
            items = listOf("1", "2", "3", "4", "5", "6"),
            batchSize = 2,
        ) { batch ->
            timeoutBatches += batch.toList()
            PlatformHealthConnectApi34.InsertErrorKind.TIMEOUT
        }
        assertFalse(timedOut.allSucceeded)
        assertEquals(0, timedOut.insertedCount)
        assertEquals(PlatformHealthConnectApi34.InsertErrorKind.TIMEOUT, timedOut.terminalError)
        assertEquals(2, timeoutBatches.size)
    }

    @Test
    fun companionWriterPrunesSucceededBatchesAndDropsSingleInvalidRecordAndDeletesSuperseded() {
        val (ctx, _) = memoryPrefsContext()
        val s1 = scaleSample(1_700_000_001_000L, lbm = 48.0, bone = null)
        val s2 = scaleSample(1_700_000_002_000L, lbm = 49.0, bone = null)
        val t1 = WristTempSession(
            startTimeMs = 1_700_000_100_000L,
            endTimeMs = 1_700_000_160_000L,
            zoneOffsetSeconds = 28800,
            baselineCelsius = 34.0,
            deltas = listOf(WristTempDelta(1_700_000_100_000L, 0.5)),
            deviceModel = "OPPO Watch",
        )
        val tBad = WristTempSession(
            startTimeMs = 1_700_000_200_000L,
            endTimeMs = 1_700_000_260_000L,
            zoneOffsetSeconds = 28800,
            baselineCelsius = 34.0,
            deltas = listOf(WristTempDelta(1_700_000_200_000L, 0.7)),
            deviceModel = "OPPO Watch",
        )
        val deletedIds = mutableListOf<String>()

        val fakeBuilder = object : HealthConnectCompanionWriter.RecordBuilder<String> {
            override fun leanBodyMass(sample: ExtractedScaleSample) = "lbm:${sample.timestampMs}"
            override fun boneMass(sample: ExtractedScaleSample) = "bone:${sample.timestampMs}"
            override fun bodyWaterMass(sample: ExtractedScaleSample) = "water:${sample.timestampMs}"
            override fun bmr(sample: ExtractedScaleSample) = "bmr:${sample.timestampMs}"
            override fun skinTemperature(session: WristTempSession) = "temp:${session.startTimeMs}"
            override fun activeCalories(entry: ActiveCalorieEntry) = "acal:${entry.clientRecordId}"
        }

        val summary = HealthConnectCompanionWriter.flushWithPlatform(
            context = ctx,
            pending = CompanionSyncPayload(
                scaleSamples = listOf(s1, s2),
                wristTempSessions = listOf(t1, tBad),
                supersededSkinTempClientIds = listOf("ohealthconnect-skintemp-1699999000000"),
            ),
            allowLbm = true,
            allowBone = false,
            allowWater = false,
            allowBmr = false,
            allowSkinTemp = true,
            recordBuilder = fakeBuilder,
            insertRecords = { recs, _ ->
                if (recs.any { it.startsWith("lbm:") }) {
                    // First scale record succeeds, second fails with rate limit
                    PlatformHealthConnectApi34.InsertBatchResult(
                        insertedCount = 1,
                        allSucceeded = false,
                        succeededIndices = setOf(0),
                        terminalError = PlatformHealthConnectApi34.InsertErrorKind.RATE_LIMITED,
                    )
                } else {
                    // t1 succeeds, tBad is dropped via INVALID_ARGUMENT bisection
                    PlatformHealthConnectApi34.InsertBatchResult(
                        insertedCount = 1,
                        allSucceeded = true,
                        succeededIndices = setOf(0),
                        invalidDroppedIndices = setOf(1),
                    )
                }
            },
            deleteSupersededSkinTemp = { ids ->
                deletedIds += ids
                true
            },
            sdkInt = 35,
            nowMsProvider = { 1_700_001_000_000L },
        )

        assertEquals(2, summary.insertedCount)
        assertEquals(1, summary.scaleInsertedCount)
        assertEquals(1, summary.skinTempInsertedCount)
        assertFalse(summary.scaleSucceeded)
        assertTrue(summary.skinTempSucceeded)
        assertEquals(listOf("ohealthconnect-skintemp-1699999000000"), deletedIds)

        val remaining = HealthConnectCompanionStore.load(ctx)
        assertEquals(listOf(s2.timestampMs), remaining.scaleSamples.map { it.timestampMs })
        assertTrue(remaining.wristTempSessions.isEmpty())
        assertTrue(remaining.supersededSkinTempClientIds.isEmpty())
    }

    @Test
    fun healthConnectHookFiltersFastSyncByOwnerSsoidAndMatchesOHealthConnectError() {
        assertTrue(HealthConnectHook.shouldFastSyncScaleRecord("ssoid-owner", "ssoid-owner"))
        assertFalse(HealthConnectHook.shouldFastSyncScaleRecord("", "ssoid-owner"))
        assertFalse(HealthConnectHook.shouldFastSyncScaleRecord("   ", "ssoid-owner"))
        assertFalse(HealthConnectHook.shouldFastSyncScaleRecord("family-member-1", "ssoid-owner"))
        assertFalse(HealthConnectHook.shouldFastSyncScaleRecord("ssoid-owner", null))

        assertTrue(MiHomeBridgeClient.isProviderUnavailableError(IllegalStateException("请安装并启用 OHealth Connect 模块")))
        assertTrue(MiHomeBridgeClient.isProviderUnavailableError(IllegalStateException("请安装并启用桥接模块")))
        assertTrue(MiHomeBridgeClient.isProviderUnavailableError(SecurityException("denied")))
    }

    @Test
    fun oppoHealthDbReaderFiltersPhoneDistanceAndAfternoonSkinTempCutoff() {
        assertFalse(OppoHealthDbReader.isWearableDistanceDeviceType(""))
        assertFalse(OppoHealthDbReader.isWearableDistanceDeviceType("Phone"))
        assertFalse(OppoHealthDbReader.isWearableDistanceDeviceType("mobile"))
        assertFalse(OppoHealthDbReader.isWearableDistanceDeviceType("MOBILE"))
        assertTrue(OppoHealthDbReader.isWearableDistanceDeviceType("Watch"))
        assertTrue(OppoHealthDbReader.isWearableDistanceDeviceType("Band"))

        val selected = OppoHealthDbReader.selectDailyDistanceCandidates(
            listOf(
                OppoHealthDbReader.DistanceCandidate(60_000L, 90, "phone-id", "Phone"),
                OppoHealthDbReader.DistanceCandidate(60_000L, 80, "band-id", "Band"),
                OppoHealthDbReader.DistanceCandidate(60_000L, 75, "watch-id", "Watch"),
                OppoHealthDbReader.DistanceCandidate(120_000L, 55, "band-id", "Band"),
            ),
        )
        assertEquals(2, selected.size)
        assertEquals("watch-id", selected[0].deviceUniqueId)
        assertEquals(120_000L, selected[1].startTs)

        val zone = ZoneId.of("Asia/Shanghai")
        val rawStartMs = LocalDate.of(2026, 4, 15).atTime(14, 0).atZone(zone).toInstant().toEpochMilli()
        val (q1063, q1064, minStatDate) = OppoHealthDbReader.computeWristTempQueryBounds(rawStartMs, zone)
        assertEquals(LocalDate.of(2026, 4, 14).atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), q1063)
        assertEquals(LocalDate.of(2026, 4, 15).atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), q1064)
        assertEquals(LocalDate.of(2026, 4, 15), minStatDate)

        // Overnight sleep ending at 07:00 on 2026-04-15 supersedes the 06:00 stat-only record and skips 2026-04-14 stat-only.
        val sleepPt1 = LocalDate.of(2026, 4, 15).atTime(6, 30).atZone(zone).toInstant().toEpochMilli()
        val sleepPt2 = LocalDate.of(2026, 4, 15).atTime(7, 0).atZone(zone).toInstant().toEpochMilli()
        val nowMs = LocalDate.of(2026, 4, 15).atTime(16, 0).atZone(zone).toInstant().toEpochMilli()
        val grouped = WristTempSessionGrouper.groupWithStatsDetailed(
            points = listOf(
                WristTempPoint(sleepPt1, 3420, 3400, "OPPO Watch", confidence = 1),
                WristTempPoint(sleepPt2, 3430, 3400, "OPPO Watch", confidence = 1),
            ),
            dailyStats = listOf(
                WristTempDailyStat(20260414, 3410, 3400, 1, "OPPO Watch"),
                WristTempDailyStat(20260415, 3425, 3400, 1, "OPPO Watch"),
            ),
            zoneId = zone,
            nowMs = nowMs,
            minStatDate = minStatDate,
        )
        assertEquals(1, grouped.sessions.size)
        assertEquals(sleepPt1, grouped.sessions.single().startTimeMs)
        val expectedSupersededId = "ohealthconnect-skintemp-${LocalDate.of(2026, 4, 15).atTime(6, 0).atZone(zone).toInstant().toEpochMilli()}"
        assertEquals(listOf(expectedSupersededId), grouped.supersededStatClientIds)
    }

    @Test
    fun miHomeProviderThrowsSecurityExceptionWhenHostMissingAndFtmsPendingQrIsBounded() {
        val thrownPolicy = runCatching {
            MiHomeCallerPolicy.resolveHostUid {
                throw PackageManager.NameNotFoundException("com.heytap.health")
            }
        }.exceptionOrNull()
        assertTrue(thrownPolicy is SecurityException)
        assertEquals(10123, MiHomeCallerPolicy.resolveHostUid { 10123 })
        assertTrue(MiHomeCallerPolicy.allowed(callingUid = 10123, hostUid = 10123, moduleUid = 10200))
        assertFalse(MiHomeCallerPolicy.allowed(callingUid = 10124, hostUid = 10123, moduleUid = 10200))

        val keys = (1..40).map { idx ->
            FtmsSessionRuntime.registerPendingQrTarget(
                FtmsQrTarget(
                    mac = "AA:BB:CC:DD:EE:%02X".format(idx),
                    vendor = FtmsVendor.GENERIC,
                    machineTypeHint = FtmsMachineType.TREADMILL,
                ),
            )
        }
        // Oldest entries beyond MAX_PENDING_QR_TARGETS (32) are deterministically evicted even within the same millisecond
        keys.take(8).forEach { key ->
            assertFalse(FtmsSessionRuntime.hasPendingQrTarget(key))
        }
        keys.drop(8).forEach { key ->
            assertTrue(FtmsSessionRuntime.hasPendingQrTarget(key))
        }
        assertNotNull(FtmsSessionRuntime.consumePendingQrTarget(keys.last()))
        assertNull(FtmsSessionRuntime.consumePendingQrTarget(keys.last()))
    }

    @Test
    fun fastSyncDeduplicatesSucceededRecordsAndTracksBackgroundIpcBlockedState() {
        HealthConnectHook.clearFastSyncDedupCache()
        val weightOnlyKey = HealthConnectHook.fastSyncKey(
            timestampMs = 1_700_000_000_000L,
            weightKg = 62.5,
            bodyFatPct = null,
            heartRateBpm = null,
            hasCompanionMetrics = false,
        )
        val enrichedKey = HealthConnectHook.fastSyncKey(
            timestampMs = 1_700_000_000_000L,
            weightKg = 62.5,
            bodyFatPct = 18.5,
            heartRateBpm = 72,
            hasCompanionMetrics = true,
        )
        assertFalse(HealthConnectHook.shouldSkipFastSync(weightOnlyKey, nowMs = 1_000L))
        HealthConnectHook.markFastSyncSucceeded(weightOnlyKey, nowMs = 1_000L)
        assertTrue(HealthConnectHook.shouldSkipFastSync(weightOnlyKey, nowMs = 10_000L))
        assertFalse(HealthConnectHook.shouldSkipFastSync(enrichedKey, nowMs = 10_000L))
        assertFalse(HealthConnectHook.shouldSkipFastSync(weightOnlyKey, nowMs = 16_000L))
        assertFalse(HealthConnectHook.shouldSkipFastSync(HealthConnectHook.fastSyncKey(1_700_000_000_000L, 63.0), nowMs = 10_000L))

        assertTrue(HealthConnectCompanionStore.isStatusPrefKey("bg_ipc_blocked_ms"))
        assertTrue(HealthConnectCompanionStore.isStatusPrefKey("last_sync_ms"))
        assertTrue(HealthConnectCompanionStore.isStatusPrefKey("pending_count_v1"))
        assertFalse(HealthConnectCompanionStore.isStatusPrefKey("exclude_from_recents"))
        assertFalse(HealthConnectCompanionStore.isStatusPrefKey("pending_payload_v1"))
        assertFalse(HealthConnectCompanionStore.isStatusPrefKey(null))

        val (ctx, _) = memoryPrefsContext()
        assertEquals(0L, HealthConnectCompanionStore.lastBackgroundIpcBlockedMs(ctx))
        HealthConnectCompanionStore.recordBackgroundIpcBlocked(ctx, 123_456L)
        assertEquals(123_456L, HealthConnectCompanionStore.lastBackgroundIpcBlockedMs(ctx))
        HealthConnectCompanionStore.clearBackgroundIpcBlocked(ctx)
        assertEquals(0L, HealthConnectCompanionStore.lastBackgroundIpcBlockedMs(ctx))

        assertFalse(HealthConnectCompanionStore.isExcludeFromRecents(ctx))
        HealthConnectCompanionStore.setExcludeFromRecents(ctx, true)
        assertTrue(HealthConnectCompanionStore.isExcludeFromRecents(ctx))
        HealthConnectCompanionStore.setExcludeFromRecents(ctx, false)
        assertFalse(HealthConnectCompanionStore.isExcludeFromRecents(ctx))

        assertFalse(HealthConnectCompanionStore.isBleHrsBroadcastEnabled(ctx))
        HealthConnectCompanionStore.setBleHrsBroadcastEnabled(ctx, true)
        assertTrue(HealthConnectCompanionStore.isBleHrsBroadcastEnabled(ctx))
        HealthConnectCompanionStore.setBleHrsBroadcastEnabled(ctx, false)
        assertFalse(HealthConnectCompanionStore.isBleHrsBroadcastEnabled(ctx))

        assertEquals(30, HealthConnectCompanionStore.lastLookbackDays(ctx))
        HealthConnectCompanionStore.setLastLookbackDays(ctx, 180)
        assertEquals(180, HealthConnectCompanionStore.lastLookbackDays(ctx))
        HealthConnectCompanionStore.setLastLookbackDays(ctx, 99999)
        assertEquals(3650, HealthConnectCompanionStore.lastLookbackDays(ctx))

        assertEquals(
            MiHomeProvider.BgIpcStateAction.CLEAR_BLOCKED,
            MiHomeProvider.resolveBgIpcStateAction(
                fromForegroundRequest = false,
                previouslyBlocked = true,
                allSucceeded = true,
            ),
        )
        assertEquals(
            MiHomeProvider.BgIpcStateAction.RECORD_BLOCKED,
            MiHomeProvider.resolveBgIpcStateAction(
                fromForegroundRequest = true,
                previouslyBlocked = true,
                allSucceeded = true,
            ),
        )
        assertEquals(
            MiHomeProvider.BgIpcStateAction.NONE,
            MiHomeProvider.resolveBgIpcStateAction(
                fromForegroundRequest = false,
                previouslyBlocked = false,
                allSucceeded = false,
            ),
        )
        assertEquals(
            MiHomeProvider.BgIpcStateAction.NONE,
            MiHomeProvider.resolveBgIpcStateAction(
                fromForegroundRequest = true,
                previouslyBlocked = false,
                allSucceeded = true,
            ),
        )

        assertFalse(HealthConnectHook.shouldUseBulkSyncForStoreBatch(0))
        assertFalse(HealthConnectHook.shouldUseBulkSyncForStoreBatch(3))
        assertTrue(HealthConnectHook.shouldUseBulkSyncForStoreBatch(4))
    }

    @Test
    fun miHomeBridgeClientSettingsIpc_enforcesTimeoutMissingKeyAndErrorHandling() {
        assertNull(MiHomeBridgeClient.resolveBleHrsBroadcastSetting(errorCode = null, hasKey = false, value = true))
        assertNull(MiHomeBridgeClient.resolveBleHrsBroadcastSetting(errorCode = "UNAUTHORIZED", hasKey = true, value = true))
        assertEquals(true, MiHomeBridgeClient.resolveBleHrsBroadcastSetting(errorCode = null, hasKey = true, value = true))
        assertEquals(false, MiHomeBridgeClient.resolveBleHrsBroadcastSetting(errorCode = null, hasKey = true, value = false))

        assertEquals(true, MiHomeBridgeClient.runBoundedSettingsCall(timeoutMs = 500L) { true })
        assertNull(MiHomeBridgeClient.runBoundedSettingsCall(timeoutMs = 500L) { error("boom") })
        assertNull(
            MiHomeBridgeClient.runBoundedSettingsCall(timeoutMs = 40L) {
                Thread.sleep(250L)
                true
            },
        )
    }

    @Test
    fun healthConnectBridgeActivity_parseCustomLookbackDays_validatesRange() {
        assertNull(HealthConnectBridgeActivity.parseCustomLookbackDays(""))
        assertNull(HealthConnectBridgeActivity.parseCustomLookbackDays("0"))
        assertNull(HealthConnectBridgeActivity.parseCustomLookbackDays("3651"))
        assertNull(HealthConnectBridgeActivity.parseCustomLookbackDays("abc"))
        assertEquals(1, HealthConnectBridgeActivity.parseCustomLookbackDays(" 1 "))
        assertEquals(3650, HealthConnectBridgeActivity.parseCustomLookbackDays("3650"))
    }

    @Test
    fun deleteIdsWithStrategy_returnsOnlySucceededIdsAndBreaksOnTerminalError() {
        val seenBatches = mutableListOf<List<String>>()
        val partialRateLimited = PlatformHealthConnectApi34.deleteIdsWithStrategy(
            clientRecordIds = listOf("a", "b", "c", "d", "e", "f"),
            batchSize = 2,
        ) { batch ->
            seenBatches += batch
            if ("c" in batch) PlatformHealthConnectApi34.InsertErrorKind.RATE_LIMITED
            else PlatformHealthConnectApi34.InsertErrorKind.NONE
        }
        assertEquals(setOf("a", "b"), partialRateLimited)
        assertEquals(2, seenBatches.size)

        val transientThenOk = PlatformHealthConnectApi34.deleteIdsWithStrategy(
            clientRecordIds = listOf("1", "2", "3", "4"),
            batchSize = 2,
        ) { batch ->
            if ("1" in batch) PlatformHealthConnectApi34.InsertErrorKind.TRANSIENT
            else PlatformHealthConnectApi34.InsertErrorKind.NONE
        }
        assertEquals(setOf("3", "4"), transientThenOk)
    }

    @Test
    fun paginateChunks_stopsBeforeLaterChunksOnTruncationAndPreservesWatermarkSafety() {
        val dayMs = HealthConnectSyncPolicy.DAY_MS
        val start = 1_700_000_000_000L
        val end = start + 6L * dayMs
        val queriedRanges = mutableListOf<Pair<Long, Long>>()

        val res = OppoHealthDbReader.paginateChunks(
            startMs = start,
            endMs = end,
            chunkMs = 2L * dayMs,
            pageSize = 2,
            maxPagesPerChunk = 2,
            tsExtractor = { it },
        ) { qStart, qEnd ->
            queriedRanges += qStart to qEnd
            when {
                qStart == start -> listOf(start + 1000L) // chunk 0 completes in 1 page (< pageSize)
                qStart == start + 2L * dayMs + 1L -> listOf(qStart + 10L, qStart + 20L) // chunk 1 page 0
                else -> listOf(qStart + 10L, qStart + 20L) // chunk 1 page 1 -> hits maxPagesPerChunk=2
            }
        }

        assertTrue(res.truncated)
        assertEquals(5, res.rows.size)
        // Chunk 2 (start + 4d + 1 .. end) must NOT be queried once chunk 1 truncates
        assertTrue(queriedRanges.none { it.first > start + 4L * dayMs })
        val expectedCompleted = (start + 2L * dayMs + 1L) + 41L
        assertEquals(expectedCompleted, res.completedUpToMs)

        val truncatedBatch = OppoHealthDbReader.CollectedBatch(
            records = emptyList(),
            maxTimestampMs = end,
            truncated = true,
            completedUpToMs = res.completedUpToMs,
        )
        assertEquals(res.completedUpToMs, HealthConnectHook.resolveStageWatermarkTarget(truncatedBatch))

        assertFalse(HealthConnectHook.shouldCollectScaleSamples(false, false, false, false))
        assertTrue(HealthConnectHook.shouldCollectScaleSamples(false, false, false, true))
        assertTrue(HealthConnectHook.shouldCollectScaleSamples(true, false, false, false))
    }

    @Test
    fun sleepSessionZoneOffsets_reflectDstTransitionsIndependently() {
        val ny = ZoneId.of("America/New_York")
        // 2026-11-01 00:30 EDT (-04:00) -> 2026-11-01 03:30 EST (-05:00)
        val startMs = java.time.ZonedDateTime.of(2026, 11, 1, 0, 30, 0, 0, ny).toInstant().toEpochMilli()
        val endMs = java.time.ZonedDateTime.of(2026, 11, 1, 3, 30, 0, 0, ny).toInstant().toEpochMilli()
        val (startOffset, endOffset) = OppoHealthDbReader.sleepSessionZoneOffsets(startMs, endMs, ny)
        assertEquals(-14400, startOffset)
        assertEquals(-18000, endOffset)
    }

    @Test
    fun companionWriterFlushesActiveCaloriesAndDeletesObsoleteIdsAndChecksCompanionPermission() {
        val (ctx, _) = memoryPrefsContext()
        val acal1 = ActiveCalorieEntry(
            startMs = 1_700_000_000_000L,
            endMs = 1_700_000_060_000L,
            zoneOffsetSeconds = 28800,
            caloriesCal = 3_500L,
            clientRecordId = "ohealthconnect-acal-1700000000000",
            version = 1_700_000_100_000L,
        )
        val acal2 = ActiveCalorieEntry(
            startMs = 1_700_000_120_000L,
            endMs = 1_700_000_180_000L,
            zoneOffsetSeconds = 28800,
            caloriesCal = 5_000L,
            clientRecordId = "ohealthconnect-acal-1700000120000",
            version = 1_700_000_200_000L,
        )
        val deletedAcalIds = mutableListOf<String>()
        val fakeBuilder = object : HealthConnectCompanionWriter.RecordBuilder<String> {
            override fun leanBodyMass(sample: ExtractedScaleSample) = "lbm:${sample.timestampMs}"
            override fun boneMass(sample: ExtractedScaleSample) = "bone:${sample.timestampMs}"
            override fun bodyWaterMass(sample: ExtractedScaleSample) = "water:${sample.timestampMs}"
            override fun bmr(sample: ExtractedScaleSample) = "bmr:${sample.timestampMs}"
            override fun skinTemperature(session: WristTempSession) = "temp:${session.startTimeMs}"
            override fun activeCalories(entry: ActiveCalorieEntry) = "acal:${entry.clientRecordId}"
        }

        val summary = HealthConnectCompanionWriter.flushWithPlatform(
            context = ctx,
            pending = CompanionSyncPayload(
                activeCalories = listOf(acal1, acal2),
                obsoleteActiveCalIds = listOf("ohealthconnect-acal-1699999000000"),
            ),
            allowLbm = false,
            allowBone = false,
            allowWater = false,
            allowBmr = false,
            allowSkinTemp = false,
            recordBuilder = fakeBuilder,
            insertRecords = { _, _ ->
                PlatformHealthConnectApi34.InsertBatchResult(
                    insertedCount = 1,
                    allSucceeded = false,
                    succeededIndices = setOf(0),
                    terminalError = PlatformHealthConnectApi34.InsertErrorKind.RATE_LIMITED,
                )
            },
            deleteSupersededSkinTemp = { true },
            sdkInt = 35,
            nowMsProvider = { 1_700_001_000_000L },
            allowActiveCal = true,
            deleteObsoleteActiveCal = { ids ->
                deletedAcalIds += ids
                ids.toSet()
            },
        )

        assertEquals(1, summary.activeCalInsertedCount)
        assertEquals(1, summary.activeCalQueuedCount)
        assertFalse(summary.activeCalSucceeded)
        assertEquals(listOf("ohealthconnect-acal-1699999000000"), deletedAcalIds)

        val remaining = HealthConnectCompanionStore.load(ctx)
        assertEquals(listOf(acal2.clientRecordId), remaining.activeCalories.map { it.clientRecordId })
        assertTrue(remaining.obsoleteActiveCalIds.isEmpty())
    }

    @Test
    fun companionStoreMerge_reconcilesObsoleteAndReaddedActiveCalIds() {
        val id1 = "ohealthconnect-acal-1700000000000"
        val id2 = "ohealthconnect-acal-w-1700000060000"
        val existing = CompanionSyncPayload(
            activeCalories = listOf(
                ActiveCalorieEntry(1_700_000_000_000L, 1_700_000_060_000L, 28800, 3_000L, id1, 100L),
            ),
            obsoleteActiveCalIds = listOf(id2),
        )
        val incoming = CompanionSyncPayload(
            activeCalories = listOf(
                ActiveCalorieEntry(1_700_000_060_000L, 1_700_000_120_000L, 28800, 9_000L, id2, 200L),
            ),
            obsoleteActiveCalIds = listOf(id1),
        )
        val merged = HealthConnectCompanionStore.merge(existing, incoming)
        assertEquals(listOf(id2), merged.activeCalories.map { it.clientRecordId })
        assertEquals(listOf(id1), merged.obsoleteActiveCalIds)
    }

    @Test
    fun companionWriter_rejectsMalformedPayloadWithActiveCalFalse_andPrunesPartialDeletes() {
        val (ctx, _) = memoryPrefsContext()
        val invalidSummary = HealthConnectCompanionWriter.ingest(ctx, "{malformed")
        assertFalse(invalidSummary.allSucceeded)
        assertFalse(invalidSummary.scaleSucceeded)
        assertFalse(invalidSummary.skinTempSucceeded)
        assertFalse(invalidSummary.activeCalSucceeded)

        val fakeBuilder = object : HealthConnectCompanionWriter.RecordBuilder<String> {
            override fun leanBodyMass(sample: ExtractedScaleSample) = "lbm"
            override fun boneMass(sample: ExtractedScaleSample) = "bone"
            override fun bodyWaterMass(sample: ExtractedScaleSample) = "water"
            override fun bmr(sample: ExtractedScaleSample) = "bmr"
            override fun skinTemperature(session: WristTempSession) = "temp"
            override fun activeCalories(entry: ActiveCalorieEntry) = "acal:${entry.clientRecordId}"
        }
        val obs1 = "ohealthconnect-acal-1700000000000"
        val obs2 = "ohealthconnect-acal-1700000060000"
        val obs3 = "ohealthconnect-acal-1700000120000"
        val partialSummary = HealthConnectCompanionWriter.flushWithPlatform(
            context = ctx,
            pending = CompanionSyncPayload(obsoleteActiveCalIds = listOf(obs1, obs2, obs3)),
            allowLbm = false,
            allowBone = false,
            allowWater = false,
            allowBmr = false,
            allowSkinTemp = false,
            recordBuilder = fakeBuilder,
            insertRecords = { _, _ -> PlatformHealthConnectApi34.InsertBatchResult(0, true) },
            deleteSupersededSkinTemp = { true },
            allowActiveCal = true,
            deleteObsoleteActiveCal = { _ -> setOf(obs1, obs2) },
        )
        assertFalse(partialSummary.allSucceeded)
        assertFalse(partialSummary.activeCalSucceeded)
        assertEquals(listOf(obs3), HealthConnectCompanionStore.load(ctx).obsoleteActiveCalIds)
    }

    @Test
    fun deleteIdsWithStrategy_bisectsInvalidArgumentBatches() {
        val seen = mutableListOf<List<String>>()
        val detailed = PlatformHealthConnectApi34.deleteIdsWithStrategyDetailed(
            clientRecordIds = listOf("a", "b", "bad-id", "c", "d", "e"),
            batchSize = 4,
        ) { batch ->
            seen += batch.toList()
            if ("bad-id" in batch) PlatformHealthConnectApi34.InsertErrorKind.INVALID_ARGUMENT
            else PlatformHealthConnectApi34.InsertErrorKind.NONE
        }
        assertEquals(setOf("a", "b", "c", "d", "e"), detailed.succeededIds)
        assertEquals(setOf("bad-id"), detailed.invalidDroppedIds)
        assertEquals(PlatformHealthConnectApi34.InsertErrorKind.NONE, detailed.terminalError)
        assertTrue(seen.size >= 4)
    }

    @Test
    fun healthConnectHook_resyncCoordinatorAndWorkoutLedgerCleanupAndThrottleReset() {
        var nowMs = 10_000L
        var runCount = 0
        val queue = ArrayDeque<() -> Unit>()
        val coordinator = HealthConnectHook.FullSyncResyncCoordinator(
            debounceMs = 30_000L,
            nowMsProvider = { nowMs },
            enqueue = { task -> queue.addLast(task) },
        )
        coordinator.markSyncExecuted(10_000L)
        nowMs = 15_000L
        assertFalse(coordinator.shouldRunNonForced())
        coordinator.schedule(force = false, runTask = { runCount++ })
        assertTrue(queue.isEmpty())
        assertEquals(0, runCount)

        // Post-workout resync bypasses 30s debounce and coalesces duplicate queued triggers
        coordinator.schedule(postWorkout = true, runTask = { runCount++ })
        coordinator.schedule(postWorkout = true, runTask = { runCount++ })
        assertEquals(1, queue.size)
        queue.removeFirst().invoke()
        assertEquals(1, runCount)

        // Multiple resync requests while in progress (including right before loop exit) coalesce into a single follow-up
        // without losing the wakeup or spinning infinitely
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val enteredLoopCheck = java.util.concurrent.CountDownLatch(1)
            val allowLoopCheck = java.util.concurrent.CountDownLatch(1)
            val loopChecks = java.util.concurrent.atomic.AtomicInteger(0)
            val nestedRuns = java.util.concurrent.atomic.AtomicInteger(0)
            val doneLatch = java.util.concurrent.CountDownLatch(1)
            lateinit var raceCoord: HealthConnectHook.FullSyncResyncCoordinator
            raceCoord = HealthConnectHook.FullSyncResyncCoordinator(
                debounceMs = 30_000L,
                nowMsProvider = { nowMs },
                enqueue = { task ->
                    exec.execute {
                        task()
                        doneLatch.countDown()
                    }
                },
                onBeforeLoopCheck = {
                    if (loopChecks.incrementAndGet() == 1) {
                        enteredLoopCheck.countDown()
                        allowLoopCheck.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    }
                },
            )
            raceCoord.schedule(
                force = true,
                runTask = { nestedRuns.incrementAndGet() },
                runFollowUpTask = { nestedRuns.incrementAndGet() },
            )
            assertTrue(enteredLoopCheck.await(2, java.util.concurrent.TimeUnit.SECONDS))
            // Schedule post-workout resync right in the window before the atomic loop exit check
            raceCoord.schedule(postWorkout = true, runTask = { nestedRuns.incrementAndGet() })
            raceCoord.schedule(postWorkout = true, runTask = { nestedRuns.incrementAndGet() })
            allowLoopCheck.countDown()
            assertTrue(doneLatch.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(2, nestedRuns.get())
        } finally {
            exec.shutdownNow()
        }

        // Workout ledger eviction gates on both host + companion active-cal cleanup
        val disappeared = setOf("1700000000000")
        assertTrue(
            HealthConnectHook.resolveCleanedWorkoutIds(
                remainingHostCleanedWorkouts = disappeared,
                anyHostWorkoutPermission = false,
                hasCompanionActiveCalPermission = false,
                companionActiveCalCleanupOk = true,
            ).isEmpty(),
        )
        assertTrue(
            HealthConnectHook.resolveCleanedWorkoutIds(
                remainingHostCleanedWorkouts = disappeared,
                anyHostWorkoutPermission = true,
                hasCompanionActiveCalPermission = true,
                companionActiveCalCleanupOk = false,
            ).isEmpty(),
        )
        assertEquals(
            disappeared,
            HealthConnectHook.resolveCleanedWorkoutIds(
                remainingHostCleanedWorkouts = disappeared,
                anyHostWorkoutPermission = true,
                hasCompanionActiveCalPermission = true,
                companionActiveCalCleanupOk = true,
            ),
        )
        assertEquals(
            disappeared,
            HealthConnectHook.resolveCleanedWorkoutIds(
                remainingHostCleanedWorkouts = disappeared,
                anyHostWorkoutPermission = false,
                hasCompanionActiveCalPermission = true,
                companionActiveCalCleanupOk = true,
            ),
        )

        // Auto-sync throttle reset on permission grant
        assertEquals(
            0L,
            HealthConnectBridgeActivity.resolveLastAutoSyncMsAfterPermissionResult(12_345L, newlyGrantedAny = true),
        )
        assertEquals(
            12_345L,
            HealthConnectBridgeActivity.resolveLastAutoSyncMsAfterPermissionResult(12_345L, newlyGrantedAny = false),
        )
    }
}
