package tv.prism

import tv.prism.playback.ActiveQueue
import tv.prism.playback.PlaybackMode
import tv.prism.playback.PlaybackPhase
import tv.prism.playback.PlaybackResume

/** A track change can happen after onStop. Save the exact queue entry before the next periodic tick. */
internal fun MainActivity.saveReadyResume() {
    val entry = ActiveQueue.entryIdAt(queueIndex) ?: return
    if (entry != lastSavedEntryId) saveResumeIfActive()
}

internal fun MainActivity.saveResumeIfActive() {
    if (isResumeStoreInitialized && resumeRestoreDone && !exitingAfterResumeSave && ActiveQueue.isActiveHost(hostId)) {
        saveResume()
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
    if (ActiveQueue.collectionId.isNotBlank() && index in songs.indices) {
        collectionProgress.record(ActiveQueue.collectionId, songs[index].key, index, position)
    }
    lastSavedEntryId = ActiveQueue.entryIdAt(index)
    resumeStore.enqueueWrite(PlaybackResume(songs, index, position, radio, recent, order,
        finished = playbackPhase == PlaybackPhase.Finished, personalRadar = radar))
}
