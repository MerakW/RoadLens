package dev.roadlens.dashcam.storage

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Durable sidecar metadata kept next to each private MP4. */
class RecordingMetadataStore {
    enum class ProtectionSource(val id: String) {
        MANUAL("manual"),
        INCIDENT("incident");

        companion object {
            fun fromId(id: String): ProtectionSource? = entries.firstOrNull { it.id == id }
        }
    }

    data class GeoPoint(
        val latitude: Double,
        val longitude: Double,
    )

    data class Metadata(
        val startedAtMs: Long,
        val durationMs: Long,
        val cameraModeId: String?,
        val startLocation: GeoPoint?,
        val endLocation: GeoPoint?,
        val placeName: String?,
        val protectionSources: Set<ProtectionSource>,
        val incidentEventIds: Set<String>,
        val eventId: String?,
        val eventTriggeredAtMs: Long?,
        val eventLocation: GeoPoint?,
    )

    fun read(videoFile: File): Metadata? {
        val sidecar = sidecarFor(videoFile)
        if (!sidecar.isFile) return null
        return runCatching { decode(JSONObject(sidecar.readText())) }.getOrNull()
    }

    fun writeFinalized(
        videoFile: File,
        startedAtMs: Long,
        durationMs: Long,
        cameraModeId: String?,
        startLocation: GeoPoint?,
        endLocation: GeoPoint?,
    ) {
        val existing = read(videoFile)
        write(
            videoFile,
            Metadata(
                startedAtMs = startedAtMs,
                durationMs = durationMs,
                cameraModeId = cameraModeId ?: existing?.cameraModeId,
                startLocation = startLocation ?: existing?.startLocation,
                endLocation = endLocation ?: existing?.endLocation,
                placeName = existing?.placeName,
                protectionSources = existing?.protectionSources.orEmpty(),
                incidentEventIds = existing?.incidentEventIds.orEmpty(),
                eventId = existing?.eventId,
                eventTriggeredAtMs = existing?.eventTriggeredAtMs,
                eventLocation = existing?.eventLocation,
            ),
        )
    }

    fun addProtection(
        videoFile: File,
        source: ProtectionSource,
        incidentEventId: String?,
        fallbackStartedAtMs: Long,
        fallbackDurationMs: Long,
    ) {
        val existing = read(videoFile) ?: Metadata(
            startedAtMs = fallbackStartedAtMs,
            durationMs = fallbackDurationMs,
            cameraModeId = null,
            startLocation = null,
            endLocation = null,
            placeName = null,
            protectionSources = emptySet(),
            incidentEventIds = emptySet(),
            eventId = null,
            eventTriggeredAtMs = null,
            eventLocation = null,
        )
        write(
            videoFile,
            existing.copy(
                protectionSources = existing.protectionSources + source,
                incidentEventIds = if (incidentEventId.isNullOrBlank()) {
                    existing.incidentEventIds
                } else {
                    existing.incidentEventIds + incidentEventId
                },
            ),
        )
    }

    fun setPlaceName(videoFile: File, placeName: String) {
        val existing = read(videoFile) ?: return
        write(videoFile, existing.copy(placeName = placeName.trim().takeIf(String::isNotEmpty)))
    }

    fun writeEvent(
        videoFile: File,
        startedAtMs: Long,
        durationMs: Long,
        cameraModeId: String?,
        startLocation: GeoPoint?,
        endLocation: GeoPoint?,
        source: ProtectionSource,
        eventId: String,
        eventTriggeredAtMs: Long,
        eventLocation: GeoPoint?,
    ) {
        write(
            videoFile,
            Metadata(
                startedAtMs = startedAtMs,
                durationMs = durationMs,
                cameraModeId = cameraModeId,
                startLocation = startLocation,
                endLocation = endLocation,
                placeName = null,
                protectionSources = setOf(source),
                incidentEventIds = if (source == ProtectionSource.INCIDENT) {
                    setOf(eventId)
                } else {
                    emptySet()
                },
                eventId = eventId,
                eventTriggeredAtMs = eventTriggeredAtMs,
                eventLocation = eventLocation,
            ),
        )
    }

    fun move(sourceVideo: File, destinationVideo: File) {
        val sourceSidecar = sidecarFor(sourceVideo)
        if (!sourceSidecar.exists()) return
        val destinationSidecar = sidecarFor(destinationVideo)
        if (!sourceSidecar.renameTo(destinationSidecar)) {
            runCatching {
                sourceSidecar.copyTo(destinationSidecar, overwrite = true)
                sourceSidecar.delete()
            }
        }
    }

    fun delete(videoFile: File) {
        sidecarFor(videoFile).delete()
    }

    private fun write(videoFile: File, metadata: Metadata) {
        val destination = sidecarFor(videoFile)
        val temporary = File(destination.parentFile, "${destination.name}.tmp")
        runCatching {
            temporary.writeText(encode(metadata).toString())
            if (!temporary.renameTo(destination)) {
                temporary.copyTo(destination, overwrite = true)
                temporary.delete()
            }
        }.onFailure { temporary.delete() }
    }

    private fun sidecarFor(videoFile: File): File =
        File(videoFile.parentFile, ".${videoFile.name}.metadata.json")

    private fun encode(metadata: Metadata): JSONObject = JSONObject().apply {
        put("version", VERSION)
        put("startedAtMs", metadata.startedAtMs)
        put("durationMs", metadata.durationMs)
        put("cameraMode", metadata.cameraModeId ?: JSONObject.NULL)
        put("startLocation", metadata.startLocation?.toJson() ?: JSONObject.NULL)
        put("endLocation", metadata.endLocation?.toJson() ?: JSONObject.NULL)
        put("placeName", metadata.placeName ?: JSONObject.NULL)
        put("protectionSources", JSONArray(metadata.protectionSources.map { it.id }))
        put("incidentEventIds", JSONArray(metadata.incidentEventIds.toList()))
        put("eventId", metadata.eventId ?: JSONObject.NULL)
        put("eventTriggeredAtMs", metadata.eventTriggeredAtMs ?: JSONObject.NULL)
        put("eventLocation", metadata.eventLocation?.toJson() ?: JSONObject.NULL)
    }

    private fun decode(json: JSONObject): Metadata = Metadata(
        startedAtMs = json.optLong("startedAtMs", 0L),
        durationMs = json.optLong("durationMs", 0L),
        cameraModeId = json.optNullableString("cameraMode"),
        startLocation = json.optJSONObject("startLocation")?.toGeoPoint(),
        endLocation = json.optJSONObject("endLocation")?.toGeoPoint(),
        placeName = json.optNullableString("placeName"),
        protectionSources = json.optJSONArray("protectionSources").toStringSet()
            .mapNotNullTo(linkedSetOf(), ProtectionSource::fromId),
        incidentEventIds = json.optJSONArray("incidentEventIds").toStringSet(),
        eventId = json.optNullableString("eventId"),
        eventTriggeredAtMs = if (json.isNull("eventTriggeredAtMs")) {
            null
        } else {
            json.optLong("eventTriggeredAtMs").takeIf { it > 0L }
        },
        eventLocation = json.optJSONObject("eventLocation")?.toGeoPoint(),
    )

    private fun GeoPoint.toJson(): JSONObject = JSONObject().apply {
        put("latitude", latitude)
        put("longitude", longitude)
    }

    private fun JSONObject.toGeoPoint(): GeoPoint? {
        if (!has("latitude") || !has("longitude")) return null
        return GeoPoint(optDouble("latitude"), optDouble("longitude"))
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (isNull(key)) return null
        return optString(key)
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun JSONArray?.toStringSet(): Set<String> = buildSet {
        if (this@toStringSet == null) return@buildSet
        for (index in 0 until length()) {
            optString(index).takeIf { it.isNotBlank() }?.let(::add)
        }
    }

    companion object {
        private const val VERSION = 3
    }
}
