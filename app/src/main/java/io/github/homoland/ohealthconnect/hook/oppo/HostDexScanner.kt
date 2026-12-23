package io.github.homoland.ohealthconnect.hook.oppo

import java.util.zip.ZipFile

/**
 * Pure-Kotlin DEX header & minimal Dalvik code-item fingerprint scanner.
 * Only used as a fallback on unseen host versions; commits symbols strictly on unique hits (`size == 1`).
 */
internal object HostDexScanner {
    data class DexScanResult(
        val classes: Map<String, String>,
        val methods: Map<String, String>,
    )

    private const val MAX_DEX_BYTES = 64 * 1024 * 1024
    private const val MAX_CLASS_MEMBER_COUNT = 65_536
    private const val ACC_STATIC = 0x0008
    private const val PKG_BOOHEE = "com.heytap.device.ui.weight.scale.boohee."
    private const val PKG_SCALE = "com.heytap.device.ui.weight.scale."
    private const val PKG_WEIGHT_UTILS = "com.heytap.device.ui.weight.utils."
    private const val PKG_COMPOSABLE = "com.heytap.sporthealth.blib.compose.composable."
    private const val PKG_CAST_PHONE = "com.heytap.sports.cast.phone."
    private const val PKG_DEV_UTIL = "com.heytap.health.devicemanager.util."
    private const val PKG_ACCOUNT = "com.heytap.health.account."

    private const val DESC_IACCOUNT = "Lcom/heytap/health/account/IAccount;"
    private const val STR_ADD_LOGIN_LISTENER = "addLoginListener :"
    private const val DESC_WEIGHT_BODY_FAT = "Lcom/heytap/databaseengine/model/weight/WeightBodyFat;"
    private const val SIG_COMPOSE_SECTION = "c(Ljava/lang/String;Ljava/util/List;Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;I)V"
    private const val SIG_COMPOSE_ENTRY = "<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Integer;ZZLkotlin/jvm/functions/Function0;)V"
    private const val SIG_CAST_NOTIF = "a(Landroid/content/Context;)Landroid/app/Notification;"
    private const val SIG_CAST_INTENT = "b(Landroid/content/Context;)Landroid/app/PendingIntent;"
    private const val SIG_BH_RECALC = "(DLcom/boohee/scale_sdk/data/BHScaleModel;Ljava/lang/String;)Lcom/boohee/scale_sdk/data/BHScaleModel;"
    private const val SIG_UNCLAIMED_IMPORT = "a(ZLcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V"
    private const val SIG_PERM_FACTORY = "b(Landroidx/appcompat/app/AppCompatActivity;[Ljava/lang/String;Z)L"
    private const val SIG_WEIGHT_PROFILE_PREFIX = "a(Ljava/lang/String;Lcom/heytap/databaseengine/model/weight/FamilyMemberInfo;Ljava/lang/String;)"
    private const val SIG_MEASURE_CTRL_MATCH = "b(Lcom/boohee/scale_sdk/device/BHDeviceModel;)Z"
    private const val SIG_STR_VOID = "c(Ljava/lang/String;)V"

    private val PAIR_INFO_FIELDS = setOf("a:Ljava/lang/String;", "b:Ljava/lang/String;", "c:I")
    private val PAIR_INFO_METHODS = setOf("equals(Ljava/lang/Object;)Z", "hashCode()I", "toString()Ljava/lang/String;")
    private val CAPABILITY_METHODS = setOf(
        "a(Ljava/lang/String;)V",
        "b(Ljava/lang/String;)Ljava/lang/String;",
        "c(Ljava/lang/String;)V",
        "d(JLjava/lang/String;)Ljava/lang/String;",
        "e(Ljava/lang/String;)Z",
    )
    private val UNCLAIMED_CB_FIELDS = setOf("i:I", "j:Ljava/lang/String;", "k:J", "m:Ljava/lang/String;")

    /** Dalvik instruction width table (in 16-bit code units) for opcodes 0x00..0xFF. */
    private val OP_WIDTH = intArrayOf(
        1, 1, 2, 3, 1, 2, 3, 1, 2, 3, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 2, 3, 2, 2, 3, 5, 2, 2, 3, 2, 1, 1, 2,
        2, 1, 2, 2, 3, 3, 3, 1, 1, 2, 3, 3, 3, 2, 2, 2,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1,
        1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 3,
        3, 3, 3, 1, 3, 3, 3, 3, 3, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 4, 4, 3, 3, 2, 2,
    )

    private class Accumulator {
        val classes = LinkedHashMap<String, MutableSet<String>>()
        val methods = LinkedHashMap<String, MutableSet<String>>()

        fun addClass(key: String, value: String) {
            classes.getOrPut(key) { LinkedHashSet() }.add(value)
        }

        fun addMethod(key: String, value: String) {
            methods.getOrPut(key) { LinkedHashSet() }.add(value)
        }

        fun toResult(): DexScanResult = DexScanResult(
            classes = classes.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap(),
            methods = methods.mapNotNull { (k, v) -> v.singleOrNull()?.let { k to it } }.toMap(),
        )
    }

    private data class MethodEntry(
        val owner: String,
        val name: String,
        val sig: String,
        val isStatic: Boolean,
        val codeOff: Int,
    )

    private data class CodeRefs(
        val strings: List<String>,
        val methodRefs: List<Triple<String, String, String>>,
    )

    fun scanApk(apkPath: String): DexScanResult {
        val acc = Accumulator()
        ZipFile(apkPath).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                if (!name.startsWith("classes") || !name.endsWith(".dex") || name.contains('/')) continue
                val bytes = readBoundedEntry(zip, entry) ?: continue
                scanSingleDex(bytes, acc)
            }
        }
        return acc.toResult()
    }

    private fun readBoundedEntry(zip: ZipFile, entry: java.util.zip.ZipEntry): ByteArray? {
        val declaredSize = entry.size
        if (declaredSize > MAX_DEX_BYTES) return null
        zip.getInputStream(entry).use { input ->
            val out = java.io.ByteArrayOutputStream(
                if (declaredSize in 1..MAX_DEX_BYTES) declaredSize.toInt() else 64 * 1024,
            )
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > MAX_DEX_BYTES) return null
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }
    }

    fun scanDexBytes(dexList: List<ByteArray>): DexScanResult {
        val acc = Accumulator()
        for (bytes in dexList) {
            if (bytes.size > MAX_DEX_BYTES) continue
            scanSingleDex(bytes, acc)
        }
        return acc.toResult()
    }

    private fun scanSingleDex(data: ByteArray, acc: Accumulator) {
        if (data.size < 112 || data.size > MAX_DEX_BYTES) return
        if (data[0] != 'd'.code.toByte() ||
            data[1] != 'e'.code.toByte() ||
            data[2] != 'x'.code.toByte() ||
            data[3] != '\n'.code.toByte()
        ) {
            return
        }
        val reader = DexReader(data)
        if (!reader.isValid) return
        val hasIAccount = reader.findStringIdx(DESC_IACCOUNT) >= 0
        val hasAddLoginListenerStr = reader.findStringIdx(STR_ADD_LOGIN_LISTENER) >= 0
        val hasScaleKeys = reader.findStringIdx("BODY_FAT_MODELS_BOOHEE") >= 0
        val hasPairInfoStr = reader.findStringIdx("PairDeviceInfo{deviceName='") >= 0

        for (i in 0 until reader.classDefsSize) {
            val defOffLong = reader.classDefsOff.toLong() + i.toLong() * 32L
            if (defOffLong < 0L || defOffLong + 32L > data.size.toLong()) break
            val defOff = defOffLong.toInt()
            val classTypeIdx = reader.u32(defOff)
            val classDesc = reader.typeDesc(classTypeIdx)
            if (classDesc.length < 3 || classDesc[0] != 'L' || classDesc.last() != ';') continue
            val className = classDesc.substring(1, classDesc.length - 1).replace('/', '.')

            val inBoohee = className.startsWith(PKG_BOOHEE)
            val inScaleDirect = className.startsWith(PKG_SCALE) && className.count { it == '.' } == 6
            val inWeightUtils = className.startsWith(PKG_WEIGHT_UTILS)
            val inComposable = className.startsWith(PKG_COMPOSABLE)
            val inCastPhone = className.startsWith(PKG_CAST_PHONE)
            val inDevUtil = className.startsWith(PKG_DEV_UTIL)
            val mayBeAccountGateway = hasIAccount && !className.startsWith(PKG_ACCOUNT)
            val mayBeAccountImpl = hasIAccount && hasAddLoginListenerStr &&
                reader.implementsInterface(reader.u32(defOff + 12), DESC_IACCOUNT)
            val mayBeScaleKeys = hasScaleKeys
            val mayBePairInfo = hasPairInfoStr

            if (!inBoohee && !inScaleDirect && !inWeightUtils && !inComposable &&
                !inCastPhone && !inDevUtil && !mayBeAccountGateway && !mayBeAccountImpl &&
                !mayBeScaleKeys && !mayBePairInfo
            ) {
                continue
            }

            val classDataOff = reader.u32(defOff + 24)
            if (classDataOff <= 0 || classDataOff >= data.size) continue

            val isSimpleGlobalOnly = !inBoohee && !inScaleDirect && !inWeightUtils &&
                !inComposable && !inCastPhone && !inDevUtil
            val (fieldEntries, methodEntries) = reader.readClassData(
                classDataOff,
                includeCodeOff = !isSimpleGlobalOnly || mayBePairInfo || mayBeAccountImpl,
            )

            if (mayBeAccountGateway) {
                for (m in methodEntries) {
                    if (m.isStatic && m.sig.endsWith("()$DESC_IACCOUNT")) {
                        acc.addClass("accountGateway", className)
                        acc.addMethod("accountGatewayMethod", m.name)
                    }
                }
            }

            if (mayBeAccountImpl) {
                for (m in methodEntries) {
                    if (m.isStatic || m.codeOff <= 0 || m.name == "<init>" || m.name == "<clinit>") continue
                    if (!m.sig.endsWith(")V")) continue
                    val paramPart = m.sig.substringAfter('(').substringBefore(')')
                    if (!paramPart.startsWith("L") || !paramPart.endsWith(";") || paramPart.indexOf(';') != paramPart.length - 1) {
                        continue
                    }
                    val refs = reader.scanCodeRefs(m.codeOff)
                    if (refs.strings.any { it == STR_ADD_LOGIN_LISTENER }) {
                        acc.addMethod("accountAddListenerMethod", m.name)
                    }
                }
            }

            if (mayBeScaleKeys && fieldEntries.isNotEmpty()) {
                val fSet = fieldEntries.toSet()
                if ("BODY_FAT_MODELS_BOOHEE:[Ljava/lang/String;" in fSet &&
                    "BODY_FAT_DEVICE_MAC:Ljava/lang/String;" in fSet &&
                    "BODY_FAT_SCALE_VENDOR:Ljava/lang/String;" in fSet
                ) {
                    acc.addClass("scaleModelKeys", className)
                }
            }

            if (mayBePairInfo && fieldEntries.size == 3) {
                val nonCtorMethods = methodEntries.filterNot { it.name == "<init>" }
                if (nonCtorMethods.size == 3 &&
                    fieldEntries.toSet() == PAIR_INFO_FIELDS &&
                    nonCtorMethods.map { it.sig }.toSet() == PAIR_INFO_METHODS
                ) {
                    val toStringMethod = nonCtorMethods.firstOrNull { it.sig == "toString()Ljava/lang/String;" }
                    val refs = toStringMethod?.takeIf { it.codeOff > 0 }?.let { reader.scanCodeRefs(it.codeOff) }
                    if (refs != null && refs.strings.any { it.contains("PairDeviceInfo{deviceName='") }) {
                        acc.addClass("pairDeviceInfo", className)
                    }
                }
            }

            if (inComposable) {
                if (methodEntries.any { it.sig == SIG_COMPOSE_SECTION }) {
                    acc.addClass("couiPreferenceSection", className)
                }
                if (methodEntries.any { it.sig == SIG_COMPOSE_ENTRY }) {
                    acc.addClass("couiPreferenceEntry", className)
                }
            }

            if (inCastPhone) {
                val mSigs = methodEntries.map { it.sig }.toSet()
                if (SIG_CAST_NOTIF in mSigs && SIG_CAST_INTENT in mSigs) {
                    acc.addClass("phoneSportCastNotificationHelper", className)
                }
            }

            if (inDevUtil) {
                val fieldMap = fieldEntries.associate { it.substringBefore(':') to it.substringAfter(':') }
                val cType = fieldMap["c"]
                val hasActivityField = fieldMap["a"] == "Landroidx/appcompat/app/AppCompatActivity;"
                val hasFactory = methodEntries.any { it.isStatic && it.sig.startsWith(SIG_PERM_FACTORY) }
                val hasLaunch = methodEntries.any { it.sig == "g()V" }
                if (hasActivityField && cType != null && cType.startsWith("L") && cType.endsWith(";") && hasFactory && hasLaunch) {
                    val ifaceName = cType.substring(1, cType.length - 1).replace('/', '.')
                    acc.addClass("permHelper", className)
                    acc.addClass("permCallbackInterface", ifaceName)
                    val denyMethod = methodEntries.firstOrNull { it.sig == "a()V" }
                    val refs = denyMethod?.takeIf { it.codeOff > 0 }?.let { reader.scanCodeRefs(it.codeOff) }
                    val deniedCalls = refs?.methodRefs
                        ?.filter { (owner, _, sig) -> owner == ifaceName && sig.endsWith("()V") }
                        ?.map { it.second }
                        ?.distinct()
                        .orEmpty()
                    if (deniedCalls.size == 1) {
                        acc.addMethod("permCallbackDeniedMethod", deniedCalls[0])
                    }
                }
            }

            if (inScaleDirect) {
                val mSigs = methodEntries.map { it.sig }.toSet()
                val hasInstance = fieldEntries.any { it == "INSTANCE:$classDesc" }
                if (hasInstance && "o()V" in mSigs && "q(Ljava/lang/String;)V" in mSigs) {
                    acc.addClass("keepAliveCoordinator", className)
                }
            }

            if (inWeightUtils) {
                if (methodEntries.any { it.sig.startsWith(SIG_WEIGHT_PROFILE_PREFIX) }) {
                    acc.addClass("weightSelectedProfile", className)
                }
            }

            if (inBoohee) {
                val mSigs = methodEntries.map { it.sig }.toSet()
                val fSet = fieldEntries.toSet()

                if (methodEntries.any { it.sig.contains(SIG_BH_RECALC) }) {
                    acc.addClass("bhDeviceManager", className)
                }
                if ("stopSearch()V" in mSigs && "release()V" in mSigs) {
                    acc.addClass("booheeScaleBinder", className)
                    for (m in methodEntries) {
                        if (m.isStatic || m.codeOff <= 0) continue
                        if (!m.sig.endsWith("()V") || m.name == "stopSearch" || m.name == "release" || m.name == "<init>" || m.name == "<clinit>") {
                            continue
                        }
                        val refs = reader.scanCodeRefs(m.codeOff)
                        val callsManagerG = refs.methodRefs.any { (owner, name, sig) ->
                            owner.startsWith(PKG_BOOHEE) && name == "g" && sig == "g(Z)V"
                        }
                        val callsManagerA = refs.methodRefs.any { (owner, name, sig) ->
                            owner.startsWith(PKG_BOOHEE) && name == "a" && sig == "a()V"
                        }
                        if (callsManagerG) {
                            acc.addMethod("booheeBinderCancelBindMethod", m.name)
                        } else if (callsManagerA) {
                            acc.addMethod("booheeBinderEndSearchMethod", m.name)
                        }
                    }
                }
                if (CAPABILITY_METHODS.all { it in mSigs }) {
                    acc.addClass("booheeCapability", className)
                }
                if (SIG_UNCLAIMED_IMPORT in mSigs) {
                    acc.addClass("booheeUnclaimedImporter", className)
                }
                if (methodEntries.any { it.sig.endsWith(")$DESC_WEIGHT_BODY_FAT") }) {
                    acc.addClass("booheeWeightMapper", className)
                }
                if ("accept(Ljava/lang/Object;)V" in mSigs && UNCLAIMED_CB_FIELDS.all { it in fSet }) {
                    acc.addClass("booheeUnclaimedImportCallback", className)
                }
                val applyMethod = methodEntries.firstOrNull { it.sig == "apply(Ljava/lang/Object;)Ljava/lang/Object;" }
                if (applyMethod != null && applyMethod.codeOff > 0) {
                    val refs = reader.scanCodeRefs(applyMethod.codeOff)
                    if (refs.strings.any { it.startsWith("convertBoohee") }) {
                        acc.addClass("booheeDeviceConverter", className)
                    }
                }
                if (SIG_MEASURE_CTRL_MATCH in mSigs && SIG_STR_VOID in mSigs) {
                    val listenerType = fieldEntries
                        .firstOrNull { it.startsWith("e:L") }
                        ?.substringAfter(":L")
                        ?.removeSuffix(";")
                        ?.replace('/', '.')
                    val errMethod = methodEntries.firstOrNull { it.sig == SIG_STR_VOID }
                    if (listenerType != null && errMethod != null && errMethod.codeOff > 0) {
                        val refs = reader.scanCodeRefs(errMethod.codeOff)
                        val listenerCalls = refs.methodRefs
                            .filter { (owner, _, sig) -> owner == listenerType && sig.endsWith("(Ljava/lang/String;)V") }
                            .map { it.second }
                            .distinct()
                        if (listenerCalls.size == 1) {
                            acc.addMethod("booheeMeasureErrorMethod", listenerCalls[0])
                        }
                    }
                }
            }
        }
    }

    private class DexReader(private val data: ByteArray) {
        val stringIdsSize = u32(56)
        val stringIdsOff = u32(60)
        val typeIdsSize = u32(64)
        val typeIdsOff = u32(68)
        val protoIdsSize = u32(72)
        val protoIdsOff = u32(76)
        val fieldIdsSize = u32(80)
        val fieldIdsOff = u32(84)
        val methodIdsSize = u32(88)
        val methodIdsOff = u32(92)
        val classDefsSize = u32(96)
        val classDefsOff = u32(100)

        val isValid: Boolean =
            validTable(stringIdsSize, stringIdsOff, 4L) &&
                validTable(typeIdsSize, typeIdsOff, 4L) &&
                validTable(protoIdsSize, protoIdsOff, 12L) &&
                validTable(fieldIdsSize, fieldIdsOff, 8L) &&
                validTable(methodIdsSize, methodIdsOff, 8L) &&
                validTable(classDefsSize, classDefsOff, 32L)

        private val stringCache = arrayOfNulls<String>(if (isValid) stringIdsSize else 0)
        private val typeCache = arrayOfNulls<String>(if (isValid) typeIdsSize else 0)

        private fun validTable(count: Int, off: Int, entrySize: Long): Boolean {
            if (count < 0 || off < 0) return false
            if (count == 0) return true
            val end = off.toLong() + count.toLong() * entrySize
            return end in 0L..data.size.toLong()
        }

        fun u32(offset: Int): Int {
            if (offset < 0 || offset.toLong() + 4L > data.size.toLong()) return 0
            return (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8) or
                ((data[offset + 2].toInt() and 0xFF) shl 16) or
                ((data[offset + 3].toInt() and 0xFF) shl 24)
        }

        fun u16(offset: Int): Int {
            if (offset < 0 || offset.toLong() + 2L > data.size.toLong()) return 0
            return (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8)
        }

        private fun readUleb(state: IntArray): Int {
            var pos = state[0]
            if (pos < 0) {
                state[0] = data.size
                return 0
            }
            var result = 0
            var shift = 0
            while (pos < data.size && shift < 35) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F) shl shift)
                if (b < 128) break
                shift += 7
            }
            state[0] = pos
            return result
        }

        fun str(idx: Int): String {
            if (idx < 0 || idx >= stringCache.size) return ""
            stringCache[idx]?.let { return it }
            val offLong = stringIdsOff.toLong() + idx.toLong() * 4L
            if (offLong < 0L || offLong + 4L > data.size.toLong()) return ""
            val strDataOff = u32(offLong.toInt())
            if (strDataOff <= 0 || strDataOff >= data.size) return ""
            val state = intArrayOf(strDataOff)
            readUleb(state) // utf16_size
            val start = state[0]
            if (start < 0 || start > data.size) return ""
            var end = start
            while (end < data.size && data[end] != 0.toByte()) end++
            val decoded = decodeMutf8(data, start, end)
            stringCache[idx] = decoded
            return decoded
        }

        fun findStringIdx(target: String): Int {
            var lo = 0
            var hi = stringCache.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = str(mid).compareTo(target)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }

        fun typeDesc(idx: Int): String {
            if (idx < 0 || idx >= typeCache.size) return ""
            typeCache[idx]?.let { return it }
            val offLong = typeIdsOff.toLong() + idx.toLong() * 4L
            if (offLong < 0L || offLong + 4L > data.size.toLong()) return ""
            val desc = str(u32(offLong.toInt()))
            typeCache[idx] = desc
            return desc
        }

        fun implementsInterface(interfacesOff: Int, targetDesc: String): Boolean {
            if (interfacesOff <= 0 || interfacesOff.toLong() + 4L > data.size.toLong()) return false
            val count = u32(interfacesOff).toLong() and 0xFFFF_FFFFL
            if (count <= 0L || interfacesOff.toLong() + 4L + count * 2L > data.size.toLong()) return false
            for (j in 0 until count.toInt()) {
                val tIdx = u16(interfacesOff + 4 + j * 2)
                if (typeDesc(tIdx) == targetDesc) return true
            }
            return false
        }

        private fun fieldDecl(fieldIdx: Int): String {
            if (fieldIdx < 0 || fieldIdx >= fieldIdsSize) return ""
            val offLong = fieldIdsOff.toLong() + fieldIdx.toLong() * 8L
            if (offLong < 0L || offLong + 8L > data.size.toLong()) return ""
            val off = offLong.toInt()
            val typeIdx = u16(off + 2)
            val nameIdx = u32(off + 4)
            return "${str(nameIdx)}:${typeDesc(typeIdx)}"
        }

        private fun methodRef(methodIdx: Int): Triple<String, String, String> {
            if (methodIdx < 0 || methodIdx >= methodIdsSize) return Triple("", "", "")
            val offLong = methodIdsOff.toLong() + methodIdx.toLong() * 8L
            if (offLong < 0L || offLong + 8L > data.size.toLong()) return Triple("", "", "")
            val off = offLong.toInt()
            val classIdx = u16(off)
            val protoIdx = u16(off + 2)
            val nameIdx = u32(off + 4)
            val ownerDesc = typeDesc(classIdx)
            val owner = if (ownerDesc.length >= 2 && ownerDesc[0] == 'L' && ownerDesc.last() == ';') {
                ownerDesc.substring(1, ownerDesc.length - 1).replace('/', '.')
            } else {
                ownerDesc
            }
            val name = str(nameIdx)
            if (protoIdx < 0 || protoIdx >= protoIdsSize) return Triple(owner, name, "$name()")
            val pOffLong = protoIdsOff.toLong() + protoIdx.toLong() * 12L
            if (pOffLong < 0L || pOffLong + 12L > data.size.toLong()) return Triple(owner, name, "$name()")
            val pOff = pOffLong.toInt()
            val retDesc = typeDesc(u32(pOff + 4))
            val paramsOff = u32(pOff + 8)
            val params = if (paramsOff <= 0 || paramsOff.toLong() + 4L > data.size.toLong()) {
                ""
            } else {
                val pCount = u32(paramsOff).toLong() and 0xFFFF_FFFFL
                if (pCount <= 0L || paramsOff.toLong() + 4L + pCount * 2L > data.size.toLong()) {
                    ""
                } else {
                    buildString {
                        for (j in 0 until pCount.toInt()) {
                            append(typeDesc(u16(paramsOff + 4 + j * 2)))
                        }
                    }
                }
            }
            return Triple(owner, name, "$name($params)$retDesc")
        }

        fun readClassData(classDataOff: Int, includeCodeOff: Boolean): Pair<List<String>, List<MethodEntry>> {
            val state = intArrayOf(classDataOff)
            val staticFieldsSize = readUleb(state)
            val instanceFieldsSize = readUleb(state)
            val directMethodsSize = readUleb(state)
            val virtualMethodsSize = readUleb(state)
            val remaining = (data.size - state[0]).coerceAtLeast(0)
            val totalFields = staticFieldsSize.toLong() + instanceFieldsSize.toLong()
            val totalMethods = directMethodsSize.toLong() + virtualMethodsSize.toLong()
            if (staticFieldsSize < 0 || instanceFieldsSize < 0 || directMethodsSize < 0 || virtualMethodsSize < 0 ||
                totalFields > MAX_CLASS_MEMBER_COUNT || totalMethods > MAX_CLASS_MEMBER_COUNT ||
                totalFields * 2L + totalMethods * 3L > remaining.toLong()
            ) {
                return emptyList<String>() to emptyList()
            }

            val fields = ArrayList<String>(totalFields.toInt())
            var fid = 0
            for (k in 0 until staticFieldsSize) {
                fid += readUleb(state)
                readUleb(state) // access_flags
                fields.add(fieldDecl(fid))
            }
            fid = 0
            for (k in 0 until instanceFieldsSize) {
                fid += readUleb(state)
                readUleb(state) // access_flags
                fields.add(fieldDecl(fid))
            }

            val methods = ArrayList<MethodEntry>(totalMethods.toInt())
            fun readMethodList(count: Int) {
                var mid = 0
                for (k in 0 until count) {
                    mid += readUleb(state)
                    val access = readUleb(state)
                    val codeOff = readUleb(state)
                    val (owner, name, sig) = methodRef(mid)
                    methods.add(
                        MethodEntry(
                            owner = owner,
                            name = name,
                            sig = sig,
                            isStatic = (access and ACC_STATIC) != 0,
                            codeOff = if (includeCodeOff) codeOff else 0,
                        ),
                    )
                }
            }
            readMethodList(directMethodsSize)
            readMethodList(virtualMethodsSize)
            return fields to methods
        }

        fun scanCodeRefs(codeOff: Int): CodeRefs {
            if (codeOff <= 0 || codeOff.toLong() + 16L > data.size.toLong()) return CodeRefs(emptyList(), emptyList())
            val insnsSize = u32(codeOff + 12).toLong() and 0xFFFF_FFFFL
            val base = codeOff.toLong() + 16L
            if (insnsSize <= 0L || insnsSize > data.size.toLong() / 2L || base + insnsSize * 2L > data.size.toLong()) {
                return CodeRefs(emptyList(), emptyList())
            }
            val sRefs = ArrayList<String>()
            val mRefs = ArrayList<Triple<String, String, String>>()
            var pc = 0L
            while (pc < insnsSize) {
                val w0 = u16((base + pc * 2L).toInt())
                val op = w0 and 0xFF
                if (op == 0 && w0 != 0) {
                    when (w0) {
                        0x0100 -> { // packed-switch-payload
                            if (pc + 1L >= insnsSize) break
                            val sz = u16((base + (pc + 1L) * 2L).toInt()).toLong()
                            val step = sz * 2L + 4L
                            if (step <= 0L || pc + step > insnsSize) break
                            pc += step
                            continue
                        }
                        0x0200 -> { // sparse-switch-payload
                            if (pc + 1L >= insnsSize) break
                            val sz = u16((base + (pc + 1L) * 2L).toInt()).toLong()
                            val step = sz * 4L + 2L
                            if (step <= 0L || pc + step > insnsSize) break
                            pc += step
                            continue
                        }
                        0x0300 -> { // fill-array-data-payload
                            if (pc + 3L >= insnsSize) break
                            val elemWidth = u16((base + (pc + 1L) * 2L).toInt()).toLong()
                            val sz = u32((base + (pc + 2L) * 2L).toInt()).toLong() and 0xFFFF_FFFFL
                            val maxBytes = insnsSize * 2L
                            if (elemWidth > 0L && sz > maxBytes / elemWidth) break
                            val payloadUnits = (sz * elemWidth + 1L) / 2L
                            val step = payloadUnits + 4L
                            if (payloadUnits < 0L || step <= 0L || pc + step > insnsSize) break
                            pc += step
                            continue
                        }
                    }
                }
                when (op) {
                    0x1A -> if (pc + 1L < insnsSize) sRefs.add(str(u16((base + (pc + 1L) * 2L).toInt())))
                    0x1B -> if (pc + 2L < insnsSize) sRefs.add(str(u32((base + (pc + 1L) * 2L).toInt())))
                    0x6E, 0x6F, 0x70, 0x71, 0x72, 0x74, 0x75, 0x76, 0x77, 0x78 -> {
                        if (pc + 1L < insnsSize) mRefs.add(methodRef(u16((base + (pc + 1L) * 2L).toInt())))
                    }
                }
                val step = OP_WIDTH[op]
                if (step <= 0) break
                pc += step.toLong()
            }
            return CodeRefs(sRefs, mRefs)
        }

        private fun decodeMutf8(bytes: ByteArray, start: Int, end: Int): String {
            var i = start
            var asciiOnly = true
            while (i < end) {
                if ((bytes[i].toInt() and 0x80) != 0) {
                    asciiOnly = false
                    break
                }
                i++
            }
            if (asciiOnly) {
                return String(bytes, start, end - start, Charsets.US_ASCII)
            }
            val sb = StringBuilder(end - start)
            i = start
            while (i < end) {
                val a = bytes[i++].toInt() and 0xFF
                when {
                    a < 0x80 -> sb.append(a.toChar())
                    (a and 0xE0) == 0xC0 && i < end -> {
                        val b = bytes[i++].toInt() and 0xFF
                        sb.append((((a and 0x1F) shl 6) or (b and 0x3F)).toChar())
                    }
                    (a and 0xF0) == 0xE0 && i + 1 < end -> {
                        val b = bytes[i++].toInt() and 0xFF
                        val c = bytes[i++].toInt() and 0xFF
                        sb.append((((a and 0x0F) shl 12) or ((b and 0x3F) shl 6) or (c and 0x3F)).toChar())
                    }
                    else -> sb.append('\uFFFD')
                }
            }
            return sb.toString()
        }
    }
}
