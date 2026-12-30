package com.localaudio.player.data.library

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.localaudio.player.data.model.AudioItem
import com.localaudio.player.data.model.FolderItem
import com.localaudio.player.data.model.FolderLocation
import com.localaudio.player.data.model.RecycleFolder
import com.localaudio.player.data.model.ScanState
import com.localaudio.player.data.scan.AudioRefreshResult
import com.localaudio.player.data.scan.MediaScanner
import com.localaudio.player.data.settings.SettingsRepository
import com.localaudio.player.data.skip.AutoSkipRepository
import com.localaudio.player.data.skip.DirectorySkipRepository
import com.localaudio.player.data.util.isInPath
import com.localaudio.player.data.util.replacePath
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

class LibraryRepository(
    private val context: Context,
    private val scanner: MediaScanner,
    private val store: LibraryStore,
    private val settingsRepository: SettingsRepository,
    private val playbackMemoryRepository: PlaybackMemoryRepository,
    private val autoSkipRepository: AutoSkipRepository,
    private val directorySkipRepository: DirectorySkipRepository,
    private val recycleBinRepository: RecycleBinRepository,
) {
    private val documents = LibraryDocuments(context.contentResolver)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val persistenceExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val fileOperationExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jobs = HashMap<String, Future<*>>()
    private val scanTokens = HashMap<String, Long>()
    private var nextScanToken = 0L
    private val _state = MutableStateFlow(LibraryState())
    private var persistenceSequence = 0L
    private var pendingFullPersistence: PersistenceEntry<LibrarySnapshot>? = null
    private val pendingFolderItems = LinkedHashMap<String, PersistenceEntry<List<AudioItem>>>()
    private var persistenceScheduled = false

    val state: StateFlow<LibraryState> = _state.asStateFlow()

    init {
        executor.execute {
            recycleBinRepository.awaitLoaded()
            val settings = settingsRepository.state.value
            if (settings.memoryPlaybackEnabled) {
                playbackMemoryRepository.clearExpired(
                    nowMs = System.currentTimeMillis(),
                    expirationDays = settings.memoryExpirationDays,
                )
            }
            val savedFolders = store.readFolders()
            val cachedItems = recycleBinRepository.filterScannedItems(store.readItems())
            post {
                val current = _state.value
                val currentFolderUris = current.folders.mapTo(HashSet()) { it.uri }
                val loadedFolders = savedFolders.filterNot { it.uri in currentFolderUris }
                val folders = (current.folders + loadedFolders).distinctBy { it.uri }
                val folderUris = folders.mapTo(HashSet()) { it.uri }
                _state.value = current.copy(
                    folders = folders,
                    items = (current.items + cachedItems)
                        .filter { it.folderUri in folderUris }
                        .distinctBy { it.key },
                )
                loadedFolders.forEach { startScan(it) }
            }
        }
    }

    fun addFolder(uri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }.onFailure { return }
        if (_state.value.folders.any { it.uri == uri.toString() }) return
        val provisionalFolder = FolderItem(uri.toString(), fallbackFolderName(uri))
        _state.update { it.copy(folders = it.folders + provisionalFolder) }
        persistLibrary()
        persistenceExecutor.execute {
            val displayName = documents.rootName(uri) ?: provisionalFolder.displayName
            post {
                val folder = _state.value.folders.firstOrNull { it.uri == provisionalFolder.uri }
                    ?: return@post
                val updated = folder.copy(displayName = displayName)
                if (updated != folder) {
                    _state.update { state ->
                        state.copy(folders = state.folders.map { current ->
                            if (current.uri == updated.uri) updated else current
                        })
                    }
                    persistLibrary()
                }
                startScan(updated)
            }
        }
    }

    /** Removes a library root without touching its source files. */
    fun removeFolder(uriString: String) {
        clearFolderResources(uriString)
        directorySkipRepository.removeForFolder(uriString)
        _state.update {
            it.copy(
                folders = it.folders.filterNot { folder -> folder.uri == uriString },
                items = it.items.filterNot { item -> item.folderUri == uriString },
                scanStates = it.scanStates - uriString,
            )
        }
        reconcileAutoSkip()
        persistLibrary()
    }

    fun rescan(uriString: String) {
        _state.value.folders.firstOrNull { it.uri == uriString }?.let { startScan(it) }
    }

    fun rescanAll() = _state.value.folders.forEach(::startScan)

    fun refreshAudioForPlayback(item: AudioItem, onResult: (AudioItem, Boolean) -> Unit) {
        persistenceExecutor.execute {
            val refresh = try {
                scanner.refreshIfChanged(item)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                AudioRefreshResult(item = item, fileChanged = false)
            } catch (_: RuntimeException) {
                AudioRefreshResult(item = item, fileChanged = false)
            }
            val refreshed = refresh.item
            if (refresh.fileChanged) playbackMemoryRepository.clear(item.uri.toString())
            if (refreshed != item) {
                store.updateItem(item.uri, refreshed)
            }
            post {
                if (refreshed != item) {
                    val currentItems = _state.value.items
                    val updatedItems = currentItems.map { current ->
                        if (current.key == item.key) refreshed else current
                    }
                    if (updatedItems != currentItems) {
                        _state.update { it.copy(items = updatedItems) }
                        if (refresh.fileChanged) reconcileAutoSkip()
                    }
                }
                onResult(refreshed, refresh.fileChanged)
            }
        }
    }

    fun deleteAudio(
        item: AudioItem,
        deleteSource: Boolean,
        onResult: (Result<Set<String>>) -> Unit,
    ) {
        val current = _state.value.items.firstOrNull { it.key == item.key } ?: run {
            post { onResult(Result.failure(IllegalStateException("音频已不存在"))) }
            return
        }
        if (!deleteSource) {
            fileOperationExecutor.execute {
                recycleBinRepository.softDeleteItems(listOf(current))
                post {
                    removeVisibleItems(listOf(current))
                    persistLibrary()
                    onResult(Result.success(setOf(current.key)))
                }
            }
            return
        }

        cancelScan(current.folderUri)
        fileOperationExecutor.execute {
            val deleted = documents.delete(current.uri)
            post {
                if (!deleted) {
                    onResult(Result.failure(IllegalStateException("无法删除源文件")))
                } else {
                    removeVisibleItems(listOf(current))
                    persistLibrary()
                    onResult(Result.success(setOf(current.key)))
                }
            }
        }
    }

    fun deleteDirectory(
        location: FolderLocation,
        deleteSource: Boolean,
        onResult: (Result<Set<String>>) -> Unit,
    ) {
        val currentItems = itemsIn(location)
        cancelScan(location.folderUri)
        fileOperationExecutor.execute {
            val directoryUri = documents.resolveDirectoryUri(location)
            if (directoryUri == null) {
                post { onResult(Result.failure(IllegalStateException("无法定位文件夹"))) }
                return@execute
            }
            if (deleteSource) {
                val deleted = documents.delete(directoryUri)
                post {
                    if (!deleted) {
                        onResult(Result.failure(IllegalStateException("无法删除源文件夹")))
                    } else {
                        if (location.relativePath.isEmpty()) {
                            directorySkipRepository.removeForFolder(location.folderUri)
                        } else {
                            directorySkipRepository.removePath(
                                location.folderUri,
                                location.relativePath,
                            )
                        }
                        removeLibraryDirectory(location, currentItems)
                        persistLibrary()
                        onResult(Result.success(currentItems.mapTo(HashSet()) { it.key }))
                    }
                }
            } else {
                val recycleFolder = RecycleFolder(
                    uri = directoryUri.toString(),
                    rootFolderUri = location.folderUri,
                    relativePath = location.relativePath,
                    title = location.name,
                    deletedAtMs = System.currentTimeMillis(),
                )
                recycleBinRepository.softDeleteDirectory(currentItems, recycleFolder)
                post {
                    removeLibraryDirectory(location, currentItems)
                    persistLibrary()
                    onResult(Result.success(currentItems.mapTo(HashSet()) { it.key }))
                }
            }
        }
    }

    fun renameAudio(
        item: AudioItem,
        requestedName: String,
        onResult: (Result<AudioItem>) -> Unit,
    ) {
        val name = requestedName.trim()
        if (name.isBlank() || name.contains('/') || name.contains('\\')) {
            post { onResult(Result.failure(IllegalArgumentException("名称不能为空或包含路径分隔符"))) }
            return
        }
        executor.execute {
            val updated = documents.renameAudio(item, name)
            post {
                if (updated == null) {
                    onResult(Result.failure(IllegalStateException("重命名失败")))
                } else {
                    _state.update { state ->
                        state.copy(items = state.items.map { current ->
                            if (current.key == item.key) updated else current
                        })
                    }
                    autoSkipRepository.updateAudioSnapshot(item.uri.toString(), updated)
                    persistenceExecutor.execute { store.updateItem(item.uri, updated) }
                    onResult(Result.success(updated))
                }
            }
        }
    }

    fun renameSubdirectory(
        location: FolderLocation,
        requestedName: String,
        onResult: (Result<String>) -> Unit,
    ) {
        // Renaming the tree root can revoke the persisted SAF permission for the entire library.
        require(location.relativePath.isNotEmpty())
        val name = requestedName.trim()
        if (name.isBlank() || name.contains('/') || name.contains('\\')) {
            post { onResult(Result.failure(IllegalArgumentException("名称不能为空或包含路径分隔符"))) }
            return
        }
        executor.execute {
            val directoryUri = documents.resolveDirectoryUri(location)
            val renamed = directoryUri?.let {
                documents.rename(it, name)
            }
            post {
                if (renamed == null) {
                    onResult(Result.failure(IllegalStateException("重命名文件夹失败")))
                } else {
                    val parentPath = location.relativePath.substringBeforeLast('/', "")
                    val newPath = if (parentPath.isEmpty()) name else "$parentPath/$name"
                    val oldPath = location.relativePath
                    _state.update { state ->
                        state.copy(
                            items = state.items.map { item ->
                                if (item.folderUri == location.folderUri && isInPath(item.relativePath, oldPath)) {
                                    item.copy(relativePath = replacePath(item.relativePath, oldPath, newPath))
                                } else item
                            },
                        )
                    }
                    recycleBinRepository.updateFolderPath(
                        rootFolderUri = location.folderUri,
                        oldPath = oldPath,
                        newPath = newPath,
                        newTitle = name,
                        oldFolderUri = directoryUri.toString(),
                        newFolderUri = renamed.toString(),
                    )
                    autoSkipRepository.updatePathSnapshot(location.folderUri, oldPath, newPath)
                    directorySkipRepository.updatePath(location.folderUri, oldPath, newPath)
                    persistLibrary()
                    _state.value.folders.firstOrNull { it.uri == location.folderUri }?.let {
                        startScan(it, rebindRenamedPaths = true)
                    }
                    onResult(Result.success(newPath))
                }
            }
        }
    }

    fun restoreRecycle(keys: Set<String>, onResult: (Result<Unit>) -> Unit) {
        val (items, folders) = recycleBinRepository.restore(keys)
        if (items.isEmpty() && folders.isEmpty()) {
            post { onResult(Result.failure(IllegalArgumentException("没有可还原的项目"))) }
            return
        }
        val rootsToScan = (items.map { it.folderUri } + folders.map { it.rootFolderUri }).toSet()
        val currentFolders = _state.value.folders.toMutableList()
        folders.filter { it.relativePath.isEmpty() }.forEach { folder ->
            if (currentFolders.none { it.uri == folder.rootFolderUri }) {
                currentFolders += FolderItem(folder.rootFolderUri, folder.title)
            }
        }
        items.forEach { item ->
            if (currentFolders.none { it.uri == item.folderUri }) {
                currentFolders += FolderItem(item.folderUri, item.folderName)
            }
        }
        if (currentFolders != _state.value.folders) {
            _state.update { it.copy(folders = currentFolders) }
        }
        persistLibrary()
        rootsToScan.forEach { root ->
            _state.value.folders.firstOrNull { it.uri == root }?.let(::startScan)
        }
        post { onResult(Result.success(Unit)) }
    }

    fun cleanRecycle(keys: Set<String>, onResult: (Result<Unit>) -> Unit) {
        val (items, folders) = recycleBinRepository.entriesFor(keys)
        if (items.isEmpty() && folders.isEmpty()) {
            post { onResult(Result.failure(IllegalArgumentException("没有可清理的项目"))) }
            return
        }
        (items.map { it.folderUri } + folders.map { it.rootFolderUri })
            .distinct()
            .forEach(::cancelScan)
        fileOperationExecutor.execute {
            val deletedFolders = mutableListOf<RecycleFolder>()
            fun deletedWithParent(root: String, path: String) = deletedFolders.any {
                it.rootFolderUri == root && isInPath(path, it.relativePath)
            }
            folders.sortedBy { it.relativePath.length }.forEach { folder ->
                if (deletedWithParent(folder.rootFolderUri, folder.relativePath) ||
                    documents.delete(Uri.parse(folder.uri))
                ) {
                    deletedFolders += folder
                }
            }
            val selectedFolders = folders.mapTo(HashSet()) { it.uri }
            val deletedItems = items.filter { item ->
                deletedWithParent(item.folderUri, item.relativePath) ||
                    (item.deletedByFolderUri !in selectedFolders && documents.delete(Uri.parse(item.uri)))
            }
            post {
                recycleBinRepository.remove(deletedItems, deletedFolders)
                if (deletedItems.size == items.size && deletedFolders.size == folders.size) {
                    onResult(Result.success(Unit))
                } else {
                    onResult(Result.failure(IllegalStateException("部分源文件无法清理")))
                }
            }
        }
    }

    private fun startScan(folder: FolderItem, rebindRenamedPaths: Boolean = false) {
        jobs[folder.uri]?.cancel(true)
        val scanToken = ++nextScanToken
        scanTokens[folder.uri] = scanToken
        val publishedKeys = HashSet<String>(_state.value.items.size + 32).apply {
            _state.value.items.forEach { add(it.key) }
        }
        val knownItems = _state.value.items
            .asSequence()
            .filter { it.folderUri == folder.uri }
            .associateBy { it.key }
        _state.update { it.copy(scanStates = it.scanStates + (folder.uri to ScanState.Scanning(0, 0))) }
        jobs[folder.uri] = executor.submit {
            try {
                val result = scanner.scanFolder(
                    Uri.parse(folder.uri),
                    folder.displayName,
                    onProgress = { scanned, found ->
                        postCurrent(folder.uri, scanToken) {
                            _state.update {
                                it.copy(scanStates = it.scanStates + (folder.uri to ScanState.Scanning(scanned, found)))
                            }
                        }
                    },
                    onItems = { batch ->
                        if (!rebindRenamedPaths) {
                            val fresh = batch.filterNot { recycleBinRepository.isUriBlocked(it.uri.toString()) }
                                .filter { publishedKeys.add(it.key) }
                            if (fresh.isNotEmpty()) {
                                postCurrent(folder.uri, scanToken) {
                                    _state.update { it.copy(items = it.items + fresh) }
                                }
                            }
                        }
                    },
                    knownItems = knownItems,
                    onDirectories = { directories ->
                        recycleBinRepository.updateScannedDirectories(directories)
                    },
                    isDirectoryBlocked = recycleBinRepository::isDirectoryBlocked,
                )
                autoSkipRepository.updateSnapshots(result)
                val visibleResult = recycleBinRepository.filterScannedItems(
                    result,
                    rebindRenamedPaths = rebindRenamedPaths,
                )
                postCurrent(folder.uri, scanToken) {
                    _state.update {
                        it.copy(
                            items = it.items.filterNot { item -> item.folderUri == folder.uri } + visibleResult,
                            scanStates = it.scanStates + (folder.uri to ScanState.Done(visibleResult.size)),
                        )
                    }
                    reconcileAutoSkip()
                    jobs.remove(folder.uri)
                    persistItemsForFolder(folder.uri, visibleResult)
                }
            } catch (error: Exception) {
                postCurrent(folder.uri, scanToken) {
                    jobs.remove(folder.uri)
                    _state.update {
                        it.copy(
                            scanStates = it.scanStates +
                                (folder.uri to ScanState.Failed(error.message ?: "扫描失败")),
                        )
                    }
                }
            }
        }
    }

    private fun itemsIn(location: FolderLocation): List<AudioItem> = _state.value.items.filter {
        it.folderUri == location.folderUri && isInPath(it.relativePath, location.relativePath)
    }

    private fun removeVisibleItems(items: List<AudioItem>) {
        if (items.isEmpty()) return
        val keys = items.mapTo(HashSet()) { it.key }
        _state.update { state -> state.copy(items = state.items.filterNot { it.key in keys }) }
        reconcileAutoSkip()
    }

    private fun removeLibraryDirectory(location: FolderLocation, items: List<AudioItem>) {
        val keys = items.mapTo(HashSet()) { it.key }
        if (location.relativePath.isEmpty()) {
            jobs.remove(location.folderUri)?.cancel(true)
            scanTokens.remove(location.folderUri)
        }
        _state.update { state ->
            state.copy(
                folders = if (location.relativePath.isEmpty()) {
                    state.folders.filterNot { it.uri == location.folderUri }
                } else state.folders,
                items = state.items.filterNot { it.key in keys },
                scanStates = if (location.relativePath.isEmpty()) {
                    state.scanStates - location.folderUri
                } else state.scanStates,
            )
        }
        reconcileAutoSkip()
    }

    private fun reconcileAutoSkip() {
        val items = _state.value.items
        autoSkipRepository.reconcile(
            validContentHashes = items.mapNotNull { it.contentHash }.toSet(),
            unresolvedAudioUris = items.filter { it.contentHash == null }
                .mapTo(HashSet()) { it.uri.toString() },
        )
    }

    private fun persistLibrary() {
        val snapshot = _state.value
        synchronized(this) {
            pendingFullPersistence = PersistenceEntry(
                sequence = nextPersistenceSequence(),
                value = LibrarySnapshot(snapshot.folders, snapshot.items),
            )
            schedulePersistenceLocked()
        }
    }

    private fun persistItemsForFolder(folderUri: String, items: List<AudioItem>) {
        synchronized(this) {
            pendingFolderItems[folderUri] = PersistenceEntry(
                sequence = nextPersistenceSequence(),
                value = items,
            )
            schedulePersistenceLocked()
        }
    }

    private fun schedulePersistenceLocked() {
        if (persistenceScheduled) return
        persistenceScheduled = true
        persistenceExecutor.execute(::drainPersistence)
    }

    private fun drainPersistence() {
        while (true) {
            val request = synchronized(this) {
                if (pendingFullPersistence == null && pendingFolderItems.isEmpty()) {
                    persistenceScheduled = false
                    return
                }
                val full = pendingFullPersistence
                pendingFullPersistence = null
                val folders = pendingFolderItems.toMap()
                pendingFolderItems.clear()
                full to folders
            }
            request.first?.let { entry ->
                runCatching {
                    store.writeFolders(entry.value.folders)
                    store.writeItems(entry.value.items)
                }
            }
            val fullSequence = request.first?.sequence
            request.second.entries
                .asSequence()
                .filter { (_, entry) -> fullSequence == null || entry.sequence > fullSequence }
                .sortedBy { (_, entry) -> entry.sequence }
                .forEach { (folderUri, entry) ->
                    runCatching { store.replaceItemsForFolder(folderUri, entry.value) }
                }
        }
    }

    private fun nextPersistenceSequence(): Long {
        val sequence = persistenceSequence
        persistenceSequence = if (sequence == Long.MAX_VALUE) 0L else sequence + 1L
        return sequence
    }

    private fun clearFolderResources(uriString: String) {
        runCatching {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(uriString),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        cancelScan(uriString)
    }

    private fun cancelScan(uriString: String) {
        jobs.remove(uriString)?.cancel(true)
        scanTokens.remove(uriString)
        _state.update { state ->
            if (state.scanStates[uriString] == null) state else state.copy(
                scanStates = state.scanStates + (uriString to ScanState.Idle),
            )
        }
    }

    private fun post(block: () -> Unit) = mainHandler.post(block)

    private fun postCurrent(folderUri: String, scanToken: Long, block: () -> Unit) {
        mainHandler.post {
            if (scanTokens[folderUri] == scanToken) block()
        }
    }

    private data class LibrarySnapshot(
        val folders: List<FolderItem>,
        val items: List<AudioItem>,
    )

    private data class PersistenceEntry<T>(
        val sequence: Long,
        val value: T,
    )

}
