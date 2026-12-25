package tv.prism

import tv.prism.playback.ActiveQueue
import tv.prism.playback.PlaybackMode
import tv.prism.playback.PlaybackPhase
import tv.prism.playback.PlaybackResume

/** A track change can happen after onStop. Save the exact queue entry before the next periodic tick. */
internal fun MainActivity.saveReadyResume() {
    val entry = ActiveQueue.entryIdAt(queueIndex) ?: return
    if (entry != lastSavedEntryId || lastSavedFinished) saveResumeIfActive()
}

internal fun MainActivity.saveResumeIfActive() {
    if (isResumeStoreInitialized && resumeRestoreDone && !exitingAfterResumeSave && ActiveQueue.isActiveHost(hostId)) {
        saveResume()
    }
}

internal fun MainActivity.saveCollectionProgress(position: Long? = null) {
    val id = ActiveQueue.collectionId.takeIf { it.isNotBlank() } ?: return
    val song = queue.getOrNull(queueIndex) ?: return
    val slot = ActiveQueue.collectionIndex(queueIndex) ?: return
    if (playbackPhase == PlaybackPhase.Finished) {
        if (ActiveQueue.intactCollection) collectionProgress.remove(id)
    } else {
        collectionProgress.record(id, song.key, slot, position ?: trustedPosition())
    }
}

internal fun MainActivity.saveResumeImpl() {
    val position = trustedPosition()
    // Snapshot on the main thread, serialise and write off it (one writer keeps saves ordered).
    val songs = queue
    val index = queueIndex
    val radio = ActiveQueue.radio
    val recent = ActiveQueue.radioRecent
    val radar = if (radio) null else ActiveQueue.personalRadar
    val order = if (playMode == PlaybackMode.SHUFFLE && !radio) ActiveQueue.order.indices else emptyList()
    saveCollectionProgress(position)
    lastSavedEntryId = ActiveQueue.entryIdAt(index)
    lastSavedFinished = playbackPhase == PlaybackPhase.Finished
    val wasPlaying = when {
        activeMv != null || playbackPhase == PlaybackPhase.Failed || lastSavedFinished -> false
        resumePending >= 0 -> resumePendingWasPlaying
        else -> effectivePlayIntent()
    }
    resumeStore.enqueueWrite(PlaybackResume(songs, index, position, radio, recent, order,
        finished = lastSavedFinished, wasPlaying = wasPlaying, personalRadar = radar,
        collectionId = ActiveQueue.collectionId.takeIf { ActiveQueue.intactCollection }.orEmpty()))
}
