package dev.roadlens.dashcam.adas

import kotlin.math.max
import kotlin.math.min

internal class VehicleTracker {
    private data class Track(
        val id: Int,
        var detection: VehicleDetection,
        var consecutiveHits: Int = 1,
        var misses: Int = 0,
        var confirmed: Boolean = false,
    )

    private data class Match(val trackIndex: Int, val detectionIndex: Int, val overlap: Float)

    private val tracks = mutableListOf<Track>()
    private var nextId = 1

    fun update(detections: List<VehicleDetection>): List<TrackedVehicle> {
        val matches = buildList {
            tracks.forEachIndexed { trackIndex, track ->
                detections.forEachIndexed { detectionIndex, detection ->
                    if (track.detection.label == detection.label) {
                        val overlap = intersectionOverUnion(track.detection, detection)
                        if (overlap >= MIN_OVERLAP) add(Match(trackIndex, detectionIndex, overlap))
                    }
                }
            }
        }.sortedByDescending { it.overlap }
        val matchedTracks = BooleanArray(tracks.size)
        val matchedDetections = BooleanArray(detections.size)
        for (match in matches) {
            if (matchedTracks[match.trackIndex] || matchedDetections[match.detectionIndex]) continue
            val track = tracks[match.trackIndex]
            track.detection = detections[match.detectionIndex]
            track.consecutiveHits++
            track.misses = 0
            track.confirmed = track.confirmed || track.consecutiveHits >= CONFIRMATION_HITS
            matchedTracks[match.trackIndex] = true
            matchedDetections[match.detectionIndex] = true
        }
        tracks.forEachIndexed { index, track ->
            if (!matchedTracks[index]) {
                track.misses++
                track.consecutiveHits = 0
            }
        }
        tracks.removeAll { it.misses > MAX_MISSES }
        detections.forEachIndexed { index, detection ->
            if (!matchedDetections[index]) tracks.add(Track(nextId++, detection))
        }
        return tracks.filter { it.confirmed && it.misses == 0 }.map { track ->
            with(track.detection) {
                TrackedVehicle(track.id, label, score, left, top, right, bottom)
            }
        }
    }

    private fun intersectionOverUnion(a: VehicleDetection, b: VehicleDetection): Float {
        val intersection = max(0f, min(a.right, b.right) - max(a.left, b.left)) *
            max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val union = (a.right - a.left) * (a.bottom - a.top) +
            (b.right - b.left) * (b.bottom - b.top) - intersection
        return if (union > 0f) intersection / union else 0f
    }

    private companion object {
        const val MIN_OVERLAP = 0.25f
        const val CONFIRMATION_HITS = 2
        const val MAX_MISSES = 2
    }
}
