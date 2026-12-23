package io.github.homoland.ohealthconnect.hook.ftms

import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.ftms.FtmsSportPayloadBuilder
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect

/** Enriches persisted `OneTimeSport` and `SportDataDetail` records with FTMS HR, slope, climb, and sportMode. */
object FtmsPersistenceHook {
    fun install(cl: ClassLoader) {
        val managerClass = XposedApi.findClass(cl, OppoHostContract.RUN_DATA_MANAGER)

        XposedApi.hookAfter(managerClass, OppoHostContract.RUN_DATA_ONE_TIME_SPORT_METHOD) { chain, res ->
            val sport = res ?: return@hookAfter res
            val runSession = chain.args.firstOrNull() ?: return@hookAfter res
            runCatching {
                val deviceUniqueId = OppoReflect.readFieldString(runSession, "c")
                val summary = FtmsSessionRuntime.findSnapshot(deviceUniqueId) ?: return@runCatching

                if (summary.effectiveSportMode != FtmsUuids.OPPO_INDOOR_RUN_SPORT_MODE) {
                    OppoReflect.call(sport, "setSportMode", summary.effectiveSportMode)
                }

                val oldData = OppoReflect.read(sport, "getData", "data") as? String
                val newData = FtmsSportPayloadBuilder.enrichOneTimeSportDataJson(oldData, summary)
                if (newData != null && newData != oldData) {
                    OppoReflect.call(sport, "setData", newData)
                }

                val oldMeta = OppoReflect.read(sport, "getMetaData", "metaData") as? String
                val newMeta = FtmsSportPayloadBuilder.enrichTrackMetaDataJson(oldMeta, summary)
                if (newMeta != null && newMeta != oldMeta) {
                    OppoReflect.call(sport, "setMetaData", newMeta)
                }

                BridgeLog.i(
                    "ftms persisted OneTimeSport mode=${summary.effectiveSportMode} " +
                        "hrPts=${summary.heartRateSeries.size} slopePts=${summary.slopePct10Series.size} " +
                        "climbM=${summary.totalClimbMeters}",
                )
            }.onFailure { err ->
                BridgeLog.e("ftms persistence enrich failed", err)
            }
            sport
        }

        XposedApi.hookAfter(managerClass, OppoHostContract.RUN_DATA_DETAIL_METHOD) { chain, res ->
            val detail = res ?: return@hookAfter res
            val runSession = chain.args.getOrNull(0) ?: return@hookAfter res
            runCatching {
                val deviceUniqueId = OppoReflect.readFieldString(runSession, "c")
                val summary = FtmsSessionRuntime.findSnapshot(deviceUniqueId) ?: return@runCatching

                if (summary.effectiveSportMode != FtmsUuids.OPPO_INDOOR_RUN_SPORT_MODE) {
                    OppoReflect.call(detail, "setSportMode", summary.effectiveSportMode)
                }
                val startTs = (OppoReflect.read(detail, "getStartTimestamp", "startTimestamp") as? Number)?.toLong()
                val endTs = (OppoReflect.read(detail, "getEndTimestamp", "endTimestamp") as? Number)?.toLong()
                    ?.takeIf { startTs != null && it > startTs }
                if (startTs != null) {
                    val climb = summary.climbMetersInWindow(startTs, endTs ?: (startTs + 60_000L))
                    if (climb > 0) {
                        OppoReflect.call(detail, "setAltitudeOffset", climb)
                    }
                }
            }.onFailure { err ->
                BridgeLog.e("ftms persistence detail enrich failed", err)
            }
            detail
        }

        BridgeLog.i("ftms persistence hook installed")
    }
}
