package com.harvey.pcruntimeparaandroid.data.graphics

/**
 * Parser for the flat `key=value` capability document produced by
 * `androidpc_agb_probe.c`. Kept pure (no Android/JNI) so unit tests can run on
 * the JVM and so a corrupted profile is rejected instead of half-applied.
 */
object GpuCapabilityParser {

    private val hex = Regex("""^0x[0-9A-Fa-f]+$""")

    fun parse(
        raw: String,
        fingerprint: GraphicsFingerprint,
        capturedAtEpochMs: Long = 0L,
    ): GpuCapabilityProfile {
        val fields = LinkedHashMap<String, String>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val i = line.indexOf('=')
            if (i <= 0) continue
            val key = line.take(i).trim()
            val value = line.substring(i + 1).trim()
            if (key.isNotEmpty()) fields[key] = value
        }
        val status = fields["status"] ?: "UNPARSED"
        val limits = linkedMapOf<String, Long>()
        val features = linkedMapOf<String, Boolean>()
        val formats = linkedMapOf<String, Boolean>()
        val pseudo = linkedMapOf<String, Boolean>()
        val extensions = linkedSetOf<String>()
        val diagnostics = mutableListOf<String>()
        val queueFields = linkedMapOf<Int, MutableMap<String, String>>()
        val heaps = linkedMapOf<Int, Pair<Long, Int>>()
        val types = linkedMapOf<Int, Pair<Int, Int>>()

        for ((key, value) in fields) {
            when {
                key.startsWith("ext.") -> if (value == "1") extensions += key.removePrefix("ext.")
                key.startsWith("cap.") -> pseudo[key.removePrefix("cap.")] = value == "1"
                key.startsWith("feature.") -> features[key.removePrefix("feature.")] = value == "1"
                key.startsWith("format.") -> formats[key.removePrefix("format.")] = value == "1"
                key.startsWith("limit.") -> value.toLongOrNull()?.let { limits[key.removePrefix("limit.")] = it }
                key.startsWith("queue.") -> {
                    val parts = key.removePrefix("queue.").split('.')
                    if (parts.size == 2) {
                        val index = parts[0].toIntOrNull() ?: continue
                        queueFields.getOrPut(index) { linkedMapOf() }[parts[1]] = value
                    }
                }
                key.startsWith("memory.heap.") -> {
                    val parts = key.removePrefix("memory.heap.").split('.')
                    val index = parts.getOrNull(0)?.toIntOrNull() ?: continue
                    val current = heaps[index] ?: (0L to 0)
                    heaps[index] = when (parts.getOrNull(1)) {
                        "size" -> value.toLongOrNull().orZero(current.first) to current.second
                        "flags" -> current.first to (parseNumber(value)?.toInt() ?: current.second)
                        else -> current
                    }
                }
                key.startsWith("memory.type.") -> {
                    val parts = key.removePrefix("memory.type.").split('.')
                    val index = parts.getOrNull(0)?.toIntOrNull() ?: continue
                    val current = types[index] ?: (0 to 0)
                    types[index] = when (parts.getOrNull(1)) {
                        "heap" -> value.toIntOrNull().orZero(current.first) to current.second
                        "flags" -> current.first to (parseNumber(value)?.toInt() ?: current.second)
                        else -> current
                    }
                }
                key == "error" || key == "truncated" -> diagnostics += "$key=$value"
            }
        }

        val queues = queueFields.entries.sortedBy { it.key }.map { (index, q) ->
            GpuQueueFamily(
                index = index,
                flags = (parseNumber(q["flags"])?.toInt() ?: 0),
                count = q["count"]?.toIntOrNull().orZero(0),
                timestampBits = q["timestampBits"]?.toIntOrNull().orZero(0),
                graphics = q["graphics"] == "1",
                compute = q["compute"] == "1",
                transfer = q["transfer"] == "1",
            )
        }

        val apiVersion = fields["device.api"] ?: "0.0.0"
        val vendorId = parseNumber(fields["device.vendor"]) ?: 0L
        val deviceId = parseNumber(fields["device.id"]) ?: 0L
        val driverVersion = fields["device.driverVersion"] ?: "0x00000000"
        val name = fields["device.name"] ?: "GPU desconocida"
        val deviceType = fields["device.type"]?.toIntOrNull() ?: -1

        val effectiveFingerprint = fingerprint.copy(
            driverVersion = driverVersion,
            apiVersion = apiVersion,
            vendorId = vendorId,
            deviceId = deviceId,
        )

        val subgroupSize = fields["subgroup.size"]?.toIntOrNull()
        val subgroup = subgroupSize?.let {
            GpuSubgroupInfo(
                size = it,
                stages = parseNumber(fields["subgroup.stages"]) ?: 0L,
                operations = parseNumber(fields["subgroup.operations"]) ?: 0L,
                quadOperations = fields["subgroup.quadOperations"] == "1",
            )
        }

        // ahb.buffer.* is the verified buffer query; ahb.* is kept as a
        // fallback for profiles captured before the buffer/image split.
        val ahbFeatures = fields["ahb.buffer.features"] ?: fields["ahb.features"]
        val ahb = if (ahbFeatures != null || pseudo["ahardwarebuffer"] == true) {
            AhbCapability(
                importable = (fields["ahb.buffer.importable"] ?: fields["ahb.importable"]) == "1",
                exportable = (fields["ahb.buffer.exportable"] ?: fields["ahb.exportable"]) == "1",
                dedicatedOnly = (fields["ahb.buffer.dedicatedOnly"] ?: fields["ahb.dedicatedOnly"]) == "1",
                compatibleHandles = parseNumber(fields["ahb.buffer.compatibleHandles"] ?: fields["ahb.compatibleHandles"]) ?: 0L,
                features = parseNumber(ahbFeatures) ?: 0L,
                imageImportable = fields["ahb.image.importable"] == "1",
                imageExportable = fields["ahb.image.exportable"] == "1",
                imageCompatibleHandles = parseNumber(fields["ahb.image.compatibleHandles"]) ?: 0L,
                imageFeatures = parseNumber(fields["ahb.image.features"]) ?: 0L,
            )
        } else null

        val driver = fields["driver.name"]?.let {
            GpuDriverInfo(
                id = fields["driver.id"]?.toIntOrNull() ?: 0,
                name = it,
                info = fields["driver.info"].orEmpty(),
                conformance = fields["driver.conformance"].orEmpty(),
            )
        }

        return GpuCapabilityProfile(
            status = status,
            capturedAtEpochMs = capturedAtEpochMs,
            fingerprint = effectiveFingerprint,
            device = GpuDeviceInfo(
                name = name,
                deviceType = deviceType,
                vendorId = vendorId,
                deviceId = deviceId,
                apiVersion = apiVersion,
                driverVersion = driverVersion,
            ),
            driver = driver,
            ids = GpuIds(
                deviceUuid = fields["uuid.device"]?.takeIf { it != "-" },
                driverUuid = fields["uuid.driver"]?.takeIf { it != "-" },
                pipelineCacheUuid = fields["uuid.pipelineCache"]?.takeIf { it != "-" },
            ),
            limits = limits,
            features = features,
            extensions = extensions,
            formats = formats,
            queues = queues,
            memory = GpuMemoryInfo(
                heaps = heaps.entries.sortedBy { it.key }.map { GpuMemoryHeap(it.value.first, it.value.second) },
                types = types.entries.sortedBy { it.key }.map { GpuMemoryType(it.value.first, it.value.second) },
            ),
            subgroup = subgroup,
            ahb = ahb,
            pseudoCapabilities = pseudo,
            diagnostics = diagnostics,
            rawBytes = raw.length,
        )
    }

    private fun parseNumber(value: String?): Long? {
        if (value == null) return null
        if (value == "-") return null
        return if (hex.matches(value)) value.removePrefix("0x").toLongOrNull(16)
        else value.toLongOrNull()
    }

    private fun Int?.orZero(fallback: Int): Int = this ?: fallback
    private fun Long?.orZero(fallback: Long): Long = this ?: fallback
}
