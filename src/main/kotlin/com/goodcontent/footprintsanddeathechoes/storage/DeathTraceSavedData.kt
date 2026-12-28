package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.BloodPoolRecord
import com.goodcontent.footprintsanddeathechoes.domain.DeathEchoRecord
import com.goodcontent.footprintsanddeathechoes.echo.EchoClipCodec
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.saveddata.SavedData
import org.slf4j.LoggerFactory
import kotlin.math.floor
import java.util.TreeMap
import java.util.UUID

class DeathTraceSavedData : SavedData() {
    private val pools = mutableListOf<BloodPoolRecord>()
    private val echoes = mutableListOf<DeathEchoRecord>()
    private val poolsByCreatedAt = TreeMap<Long, MutableList<BloodPoolRecord>>()
    private val echoesByCreatedAt = TreeMap<Long, MutableList<DeathEchoRecord>>()
    private val poolsByChunk = mutableMapOf<Long, MutableMap<UUID, BloodPoolRecord>>()
    private val echoesByChunk = mutableMapOf<Long, MutableMap<UUID, DeathEchoRecord>>()
    private val echoesById = mutableMapOf<String, DeathEchoRecord>()
    private val inactiveEchoRows = linkedMapOf<UUID, CompoundTag>()
    private val inactiveEchoPools = hashSetOf<UUID>()

    internal fun requireEchoAdmission(record: DeathEchoRecord) {
        require(record.id !in inactiveEchoRows && record.bloodPoolId !in inactiveEchoPools) {
            "Stored inactive death echo owns this identity"
        }
    }

    internal fun echoById(id: String, createdAt: Long): DeathEchoRecord? = echoesById[id]?.takeIf { it.createdAt == createdAt }

    fun addPool(record: BloodPoolRecord, maxTotal: Int) {
        pools.filter { it.id == record.id }.forEach(::removePool)
        pools += record
        indexPool(record)
        indexPoolChunk(record)
        trimOldest(pools, maxTotal, ::removePool)
        setDirty()
    }

    fun addEcho(record: DeathEchoRecord, maxTotal: Int, maxPerPlayer: Int) {
        requireEchoAdmission(record)
        echoes.filter { it.id == record.id || it.bloodPoolId == record.bloodPoolId }.forEach(::removeEcho)
        echoes += record
        indexEcho(record)
        indexEchoChunk(record)
        val owned = echoes.filter { it.ownerId == record.ownerId }
            .sortedWith(compareByDescending<DeathEchoRecord> { it.createdAt }.thenByDescending { it.id })
        if (owned.size > maxPerPlayer) {
            val removeIds = owned.drop(maxPerPlayer).mapTo(HashSet()) { it.id }
            echoes.filter { it.id in removeIds }.forEach(::removeEcho)
        }
        while (echoes.size > maxTotal) {
            val oldest = echoesByCreatedAt.firstEntry()?.value?.minByOrNull { it.id } ?: break
            removeEcho(oldest)
        }
        setDirty()
    }

    fun poolsWithin(minX: Double, maxX: Double, minZ: Double, maxZ: Double): List<BloodPoolRecord> =
        within(pools, poolsByChunk, minX, maxX, minZ, maxZ, BloodPoolRecord::x, BloodPoolRecord::z)

    fun echoesWithin(minX: Double, maxX: Double, minZ: Double, maxZ: Double): List<DeathEchoRecord> =
        within(echoes, echoesByChunk, minX, maxX, minZ, maxZ, DeathEchoRecord::x, DeathEchoRecord::z)

    /** Strict temporal candidates for bounded return summaries; callers apply spatial/owner filters. */
    fun poolsAfter(createdAfter: Long): List<BloodPoolRecord> = after(poolsByCreatedAt, createdAfter)

    /** Strict temporal candidates for bounded return summaries; callers apply spatial/owner filters. */
    fun echoesAfter(createdAfter: Long): List<DeathEchoRecord> = after(echoesByCreatedAt, createdAfter)

    fun poolCount(): Int = pools.size
    fun echoCount(): Int = echoes.size

    private fun <T> after(index: TreeMap<Long, MutableList<T>>, createdAfter: Long): List<T> = buildList {
        index.tailMap(createdAfter, false).values.forEach(::addAll)
    }

    private fun indexPool(record: BloodPoolRecord) {
        poolsByCreatedAt.getOrPut(record.createdAt) { mutableListOf() }.add(record)
    }

    private fun indexEcho(record: DeathEchoRecord) {
        echoesById[record.id.toString()] = record
        echoesByCreatedAt.getOrPut(record.createdAt) { mutableListOf() }.add(record)
    }

    private fun removePool(record: BloodPoolRecord) {
        pools.remove(record)
        removeChunk(poolsByChunk, record.x, record.z, record.id)
        poolsByCreatedAt[record.createdAt]?.let { bucket ->
            bucket.remove(record)
            if (bucket.isEmpty()) poolsByCreatedAt.remove(record.createdAt)
        }
    }

    private fun removeEcho(record: DeathEchoRecord) {
        echoes.remove(record)
        echoesById.remove(record.id.toString(), record)
        removeChunk(echoesByChunk, record.x, record.z, record.id)
        echoesByCreatedAt[record.createdAt]?.let { bucket ->
            bucket.remove(record)
            if (bucket.isEmpty()) echoesByCreatedAt.remove(record.createdAt)
        }
    }

    private fun <T> trimOldest(records: MutableList<T>, maximum: Int, remove: (T) -> Unit) {
        while (records.size > maximum) remove(records.first())
    }

    private fun indexPoolChunk(record: BloodPoolRecord) = addChunk(poolsByChunk, record.x, record.z, record.id, record)
    private fun indexEchoChunk(record: DeathEchoRecord) = addChunk(echoesByChunk, record.x, record.z, record.id, record)

    private fun <T> addChunk(index: MutableMap<Long, MutableMap<UUID, T>>, x: Double, z: Double, id: UUID, record: T) {
        index.getOrPut(chunkKey(chunk(x), chunk(z))) { linkedMapOf() }[id] = record
    }

    private fun <T> removeChunk(index: MutableMap<Long, MutableMap<UUID, T>>, x: Double, z: Double, id: UUID) {
        val key = chunkKey(chunk(x), chunk(z))
        index[key]?.let { bucket ->
            bucket.remove(id)
            if (bucket.isEmpty()) index.remove(key)
        }
    }

    /** Uses chunk buckets for local queries and a linear fallback for world-sized ranges. */
    private fun <T> within(
        records: List<T>,
        index: Map<Long, Map<UUID, T>>,
        minX: Double,
        maxX: Double,
        minZ: Double,
        maxZ: Double,
        x: (T) -> Double,
        z: (T) -> Double,
    ): List<T> {
        if (records.isEmpty() || minX.isNaN() || maxX.isNaN() || minZ.isNaN() || maxZ.isNaN() ||
            minX > maxX || minZ > maxZ
        ) return emptyList()

        val minChunkX = chunk(minX)
        val maxChunkX = chunk(maxX)
        val minChunkZ = chunk(minZ)
        val maxChunkZ = chunk(maxZ)
        val spanX = maxChunkX.toLong() - minChunkX.toLong() + 1
        val spanZ = maxChunkZ.toLong() - minChunkZ.toLong() + 1
        val scanLimit = records.size.toLong().coerceAtLeast(1L) * MAX_CHUNKS_PER_RECORD
        fun matches(record: T): Boolean {
            val px = x(record)
            val pz = z(record)
            return px >= minX && px <= maxX && pz >= minZ && pz <= maxZ
        }
        // Admission and restore establish unique IDs; every record belongs to one chunk.
        return buildList {
            if (spanX > scanLimit || spanZ > scanLimit || spanX > scanLimit / spanZ) {
                for (record in records) if (matches(record)) add(record)
            } else {
                for (chunkX in minChunkX..maxChunkX) for (chunkZ in minChunkZ..maxChunkZ) {
                    val rows = index[chunkKey(chunkX, chunkZ)]?.values ?: continue
                    for (record in rows) if (matches(record)) add(record)
                }
            }
        }
    }

    private fun chunk(coordinate: Double): Int = floor(coordinate / CHUNK_SIZE).toInt()

    private fun chunkKey(x: Int, z: Int): Long = (x.toLong() shl 32) xor (z.toLong() and 0xffffffffL)

    override fun save(tag: CompoundTag): CompoundTag {
        tag.putInt("schema", SCHEMA)
        tag.put("pools", ListTag().also { list -> pools.forEach { list.add(savePool(it)) } })
        tag.put("echoes", ListTag().also { list ->
            echoes.forEach { list.add(saveEcho(it)) }
            inactiveEchoRows.values.forEach { list.add(it.copy()) }
        })
        return tag
    }

    companion object {
        private const val KEY = "footprints_and_death_echoes_death_traces"
        private const val SCHEMA = 1
        private const val CHUNK_SIZE = 16.0
        private const val MAX_CHUNKS_PER_RECORD = 4L
        private val log = LoggerFactory.getLogger(DeathTraceSavedData::class.java)

        fun get(level: ServerLevel): DeathTraceSavedData =
            TraceSavedDataAuthority.get(level, KEY, ::load, ::DeathTraceSavedData)

        fun load(tag: CompoundTag): DeathTraceSavedData = DeathTraceSavedData().also { data ->
            require(tag.contains("schema", Tag.TAG_INT.toInt()) && tag.getInt("schema") == SCHEMA) {
                "Unsupported Traces death-store schema ${tag.getInt("schema")}; expected $SCHEMA"
            }
            // Reject an ambiguous or malformed save without registering a writable
            // partial snapshot. Otherwise the next death could erase the rejected rows.
            require(tag.allKeys == setOf("schema", "pools", "echoes")) { "Unknown death-store fields; saved bytes left intact" }
            val poolRows = HashMap<UUID, CompoundTag>()
            val echoRows = HashMap<UUID, CompoundTag>()
            val echoedPools = HashSet<UUID>()
            forEachSavedRecord(tag, "pools") { raw ->
                val record = loadPool(raw)
                val prior = poolRows.putIfAbsent(record.id, raw)
                if (prior != null) {
                    require(prior == raw) { "Conflicting blood pool ID" }
                    return@forEachSavedRecord // identical row, first canonical occurrence wins
                }
                data.pools += record
                data.indexPool(record)
                data.indexPoolChunk(record)
            }
            forEachSavedRecord(tag, "echoes") { raw ->
                val record = loadEcho(raw)
                val prior = echoRows.putIfAbsent(record.id, raw)
                if (prior != null) {
                    require(prior == raw) { "Conflicting death echo ID" }
                    return@forEachSavedRecord
                }
                require(echoedPools.add(record.bloodPoolId)) { "Multiple death echoes for one blood pool" }
                try { EchoClipCodec.decodeQuantized(record.encodedClip) }
                catch (_: IllegalArgumentException) {
                    // Structurally valid row and unique ownership, but an unusable clip. Preserve
                    // the original NBT without letting it take query, stream or retention slots.
                    data.inactiveEchoRows[record.id] = raw.copy()
                    data.inactiveEchoPools.add(record.bloodPoolId)
                    return@forEachSavedRecord
                }
                data.echoes += record
                data.indexEcho(record)
                data.indexEchoChunk(record)
            }
            if (data.inactiveEchoRows.isNotEmpty()) {
                require(data.echoes.isNotEmpty()) { "No valid death echoes recovered; saved bytes left intact" }
                log.warn("Retained {} inactive stored death echo row(s) with malformed clips", data.inactiveEchoRows.size)
            }
        }

        private inline fun forEachSavedRecord(tag: CompoundTag, name: String, use: (CompoundTag) -> Unit) {
            val records = tag.get(name) as? ListTag ?: throw IllegalArgumentException("Missing death-store $name")
            val baseFields = setOf("id", "owner", "name", "x", "y", "z", "created")
            val fields = if (name == "pools") baseFields + "cause" else baseFields + setOf("pool", "clip")
            records.forEachIndexed { index, raw ->
                try {
                    val row = raw as CompoundTag
                    require(row.allKeys == fields && row.hasUUID("id") && row.hasUUID("owner") &&
                        row.contains("name", Tag.TAG_STRING.toInt()) && row.contains("x", Tag.TAG_DOUBLE.toInt()) &&
                        row.contains("y", Tag.TAG_DOUBLE.toInt()) && row.contains("z", Tag.TAG_DOUBLE.toInt()) &&
                        row.contains("created", Tag.TAG_LONG.toInt()) &&
                        (if (name == "pools") row.contains("cause", Tag.TAG_STRING.toInt())
                        else row.hasUUID("pool") && row.contains("clip", Tag.TAG_BYTE_ARRAY.toInt()))) {
                        "Missing, unknown or invalid death-store fields"
                    }
                    use(row)
                } catch (error: Exception) {
                    throw IllegalArgumentException("Invalid death-store $name record $index; saved bytes left intact", error)
                }
            }
        }

        private fun savePool(record: BloodPoolRecord): CompoundTag = CompoundTag().also {
            it.putUUID("id", record.id); it.putUUID("owner", record.ownerId); it.putString("name", record.ownerName)
            it.putDouble("x", record.x); it.putDouble("y", record.y); it.putDouble("z", record.z)
            it.putLong("created", record.createdAt); it.putString("cause", record.cause)
        }

        private fun loadPool(tag: CompoundTag): BloodPoolRecord = BloodPoolRecord(
            tag.getUUID("id"), tag.getUUID("owner"), tag.getString("name"),
            tag.getDouble("x"), tag.getDouble("y"), tag.getDouble("z"), tag.getLong("created"), tag.getString("cause"),
        )

        private fun saveEcho(record: DeathEchoRecord): CompoundTag = CompoundTag().also {
            it.putUUID("id", record.id); it.putUUID("pool", record.bloodPoolId); it.putUUID("owner", record.ownerId)
            it.putString("name", record.ownerName); it.putDouble("x", record.x); it.putDouble("y", record.y); it.putDouble("z", record.z)
            it.putLong("created", record.createdAt); it.putByteArray("clip", record.encodedClip)
        }

        private fun loadEcho(tag: CompoundTag): DeathEchoRecord = DeathEchoRecord(
            tag.getUUID("id"), tag.getUUID("pool"), tag.getUUID("owner"), tag.getString("name"),
            tag.getDouble("x"), tag.getDouble("y"), tag.getDouble("z"), tag.getLong("created"), tag.getByteArray("clip"),
        )

    }
}
