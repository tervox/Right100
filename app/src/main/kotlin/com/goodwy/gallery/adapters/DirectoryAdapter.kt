package com.goodwy.gallery.adapters

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Animatable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Icon
import android.text.TextUtils
import android.util.TypedValue
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RelativeLayout
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.bumptech.glide.Glide
import com.bumptech.glide.signature.ObjectKey
import com.google.gson.Gson
import com.qtalk.recyclerviewfastscroller.RecyclerViewFastScroller
import com.goodwy.commons.activities.BaseSimpleActivity
import com.goodwy.commons.adapters.MyRecyclerViewAdapter
import com.goodwy.commons.dialogs.*
import com.goodwy.commons.extensions.*
import com.goodwy.commons.helpers.*
import com.goodwy.commons.interfaces.ItemMoveCallback
import com.goodwy.commons.interfaces.ItemTouchHelperContract
import com.goodwy.commons.interfaces.StartReorderDragListener
import com.goodwy.commons.models.FileDirItem
import com.goodwy.commons.views.MyRecyclerView
import com.goodwy.gallery.R
import com.goodwy.gallery.activities.MediaActivity
import com.goodwy.gallery.databinding.DirectoryItemGridRoundedCornersBinding
import com.goodwy.gallery.databinding.DirectoryItemGridSquareBinding
import com.goodwy.gallery.databinding.DirectoryItemListBinding
import com.goodwy.gallery.dialogs.ConfirmDeleteFolderDialog
import com.goodwy.gallery.dialogs.ExcludeFolderDialog
import com.goodwy.gallery.dialogs.PickMediumDialog
import com.goodwy.gallery.extensions.*
import com.goodwy.gallery.extensions.config
import com.goodwy.gallery.helpers.*
import com.goodwy.gallery.interfaces.DirectoryOperationsListener
import com.goodwy.gallery.models.AlbumCover
import com.goodwy.gallery.models.Directory
import java.io.File
import java.util.Collections

class DirectoryAdapter(
    activity: BaseSimpleActivity,
    var dirs: ArrayList<Directory>,
    val listener: DirectoryOperationsListener?,
    recyclerView: MyRecyclerView,
    val isPickIntent: Boolean,
    val swipeRefreshLayout: SwipeRefreshLayout? = null,
    itemClick: (Any) -> Unit
) :
    MyRecyclerViewAdapter(activity, recyclerView, itemClick), ItemTouchHelperContract,
    RecyclerViewFastScroller.OnPopupTextUpdate {
    private val config = activity.config
    private val attachedRecyclerView = recyclerView
    private val isListViewType = config.viewTypeFolders == VIEW_TYPE_LIST
    private var pinnedFolders = config.pinnedFolders
    private var scrollHorizontally = config.scrollHorizontally
    private var animateGifs = config.animateGifs
    private var cropThumbnails = config.cropThumbnails
    private var groupDirectSubfolders = config.groupDirectSubfolders
    private var currentDirectoriesHash = dirs.hashCode()
    private var lockedFolderPaths = ArrayList<String>()

    // Resultado da conferencia "(oculto)" por caminho, calculada fora da thread principal.
    private val ocultosCalculados = HashMap<String, Boolean>()
    // Ultima combinacao de pastas, incluidas e .nomedia ja calculada: repeticoes nao refazem a conta.
    @Volatile private var ultimaChaveOcultos = ""

    // Lista de pastas com .nomedia vinda do proprio app (getNoMediaFoldersSync, MediaStore).
    // E a mesma fonte que o MediaFetcher usa em getFoldersToScan() para decidir visibilidade,
    // por isso vale mais que uma checagem de arquivo solta.
    @Volatile private var noMediaDoApp: List<String> = emptyList()

    private var isDragAndDropping = false
    private var startReorderDragListener: StartReorderDragListener? = null

    private var showMediaCount = config.showFolderMediaCount
    private var showFolderSize = config.showFolderSize
    private var folderStyle = config.folderStyle
    private var limitFolderTitle = config.limitFolderTitle
    var directorySorting = config.directorySorting
    var dateFormat = config.dateFormat
    var timeFormat = activity.getTimeFormat()
    private val fontSizeDir = config.fontSizeDir

    private val keyToPositionCache = mutableMapOf<Int, Int>()

    private var capasRawCache: String? = null
    private var capasCache: ArrayList<AlbumCover> = ArrayList()
    private fun capasAtuais(): ArrayList<AlbumCover> {
        val raw = config.albumCovers
        if (raw != capasRawCache) {
            capasRawCache = raw
            capasCache = config.parseAlbumCovers()
        }
        return capasCache
    }


    init {
        // Mantém snapshots independentes para o DiffUtil comparar
        // os valores anteriores e novos de cada Directory.
        dirs = ArrayList(dirs.map { it.copy() })
        currentDirectoriesHash = dirs.hashCode()

        setupDragListener(true)
        fillLockedFolders()
        recalcularOcultos()
        setHasStableIds(true)
        attachedRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                setVisibleAnimatablesRunning(true)
            }
        })
    }

    // Chamada quando o app volta para frente: o Android para os desenhos animados ao ir para o segundo plano.
    fun retomarAnimacoes() {
        setVisibleAnimatablesRunning(true)
    }

    private fun setVisibleAnimatablesRunning(running: Boolean) {
        for (i in 0 until attachedRecyclerView.childCount) {
            val child = attachedRecyclerView.getChildAt(i) ?: continue
            val drawable = child.findViewById<ImageView>(R.id.dir_thumbnail)?.drawable as? Animatable ?: continue

            try {
                if (running) {
                    if (!drawable.isRunning) drawable.start()
                } else if (drawable.isRunning) {
                    drawable.stop()
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun getActionMenuId() = R.menu.cab_directories

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {

        val binding = when {
            isListViewType -> DirectoryItemListBinding.inflate(layoutInflater, parent, false)
            folderStyle == FOLDER_STYLE_SQUARE -> DirectoryItemGridSquareBinding.inflate(layoutInflater, parent, false)
            else -> DirectoryItemGridRoundedCornersBinding.inflate(layoutInflater, parent, false)
        }

        return createViewHolder(binding.root)
    }

    // Soma o contador das pastas filhas na hora de desenhar. O campo
    // subfoldersMediaCount era preenchido em getDirsToShow() (Context.kt:221/244)
    // sobre objetos que passaram por clone()/distinctBy/getSortedDirectories
    // (MainActivity.kt:1784-1786). Quando outra varredura reconcilia
    // android11Files, ela atualiza um objeto diferente do exibido e a linha fica
    // com o numero antigo — era o 264 vs 258, que "acertava depois de um tempo".
    // Recalculando aqui, a partir da lista que o adapter esta mostrando, nao ha
    // valor intermediario para divergir.
    private fun resolveCount(dir: Directory): Int {
        val idx = dirs.indexOfFirst { it.path.equals(dir.path, ignoreCase = true) }
        if (idx < 0) return dir.subfoldersMediaCount
        val it = dirs[idx]

        if (config.groupDirectSubfolders) {
            val prefix = it.path.trimEnd('/') + "/"
            val children = dirs.filter { d ->
                d.path.length > prefix.length &&
                    d.path.startsWith(prefix) &&
                    d.path.count { c -> c == '/' } == prefix.count { c -> c == '/' }
            }
            if (children.isNotEmpty()) {
                return children.sumOf { d -> d.mediaCnt } + it.mediaCnt
            }
            return it.mediaCnt
        }
        return it.mediaCnt
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val dir = dirs.getOrNull(position) ?: return
        if (groupDirectSubfolders) {
            dir.subfoldersMediaCount = resolveCount(dir)
        } else {
            dir.subfoldersMediaCount = dir.mediaCnt
        }
        holder.bindView(dir, true, !isPickIntent) { itemView, adapterPosition ->
            setupView(itemView, dir, holder)
        }
        bindViewHolder(holder)
    }

    override fun getItemCount() = dirs.size

    override fun prepareActionMode(menu: Menu) {
        val selectedPaths = getSelectedPaths()
        if (selectedPaths.isEmpty()) {
            return
        }

        val isOneItemSelected = isOneItemSelected()
        menu.apply {
            findItem(R.id.cab_move_to_top).isVisible = isDragAndDropping
            findItem(R.id.cab_move_to_bottom).isVisible = isDragAndDropping

            findItem(R.id.cab_rename).isVisible = !selectedPaths.contains(FAVORITES) && !selectedPaths.contains(RECYCLE_BIN)
            findItem(R.id.cab_change_cover_image).isVisible = isOneItemSelected

            findItem(R.id.cab_lock).isVisible = selectedPaths.any { !config.isFolderProtected(it) }
            findItem(R.id.cab_unlock).isVisible = selectedPaths.any { config.isFolderProtected(it) }

            findItem(R.id.cab_empty_recycle_bin).isVisible = isOneItemSelected && selectedPaths.first() == RECYCLE_BIN
            findItem(R.id.cab_empty_disable_recycle_bin).isVisible = isOneItemSelected && selectedPaths.first() == RECYCLE_BIN

            findItem(R.id.cab_create_shortcut).isVisible = isOneItemSelected

            checkHideBtnVisibility(this, selectedPaths)
            checkPinBtnVisibility(this, selectedPaths)
        }
    }

    override fun actionItemPressed(id: Int) {
        if (selectedKeys.isEmpty()) {
            return
        }

        when (id) {
            R.id.cab_move_to_top -> moveSelectedItemsToTop()
            R.id.cab_move_to_bottom -> moveSelectedItemsToBottom()
            R.id.cab_properties -> showProperties()
            R.id.cab_rename -> renameDir()
            R.id.cab_pin -> pinFolders(true)
            R.id.cab_unpin -> pinFolders(false)
            R.id.cab_change_order -> changeOrder()
            R.id.cab_empty_recycle_bin -> tryEmptyRecycleBin(true)
            R.id.cab_empty_disable_recycle_bin -> emptyAndDisableRecycleBin()
            R.id.cab_hide -> toggleFoldersVisibility(true)
            R.id.cab_unhide -> toggleFoldersVisibility(false)
            R.id.cab_exclude -> tryExcludeFolder()
            R.id.cab_lock -> tryLockFolder()
            R.id.cab_unlock -> unlockFolder()
            R.id.cab_copy_to -> copyFilesTo()
            R.id.cab_move_to -> moveFilesTo()
            R.id.cab_select_all -> selectAll()
            R.id.cab_create_shortcut -> tryCreateShortcut()
            R.id.cab_delete -> askConfirmDelete()
            R.id.cab_select_photo -> tryChangeAlbumCover(false)
            R.id.cab_use_default -> tryChangeAlbumCover(true)
        }
    }

    override fun getSelectableItemCount() = dirs.size

    override fun getIsItemSelectable(position: Int) = true

    override fun getItemSelectionKey(position: Int) = dirs.getOrNull(position)?.path?.hashCode()

    // setHasStableIds(true) (no init acima) exige que getItemId() devolva um ID único por item —
    // sem essa função, o RecyclerView usa o padrão da classe base, que devolve -1 (NO_ID) pra
    // TODOS os itens. Com duas ou mais pastas "com o mesmo ID -1" ao mesmo tempo, qualquer
    // atualização da lista de pastas (abrir o app, o ContentObserver recarregando, etc.) faz o
    // RecyclerView tentar casar ViewHolders antigos com novos usando esse ID e travar com
    // "Two different ViewHolders have the same stable ID" — exatamente o crash reportado.
    // Usa o mesmo padrão de chave (hash do caminho da pasta) já usado em getItemSelectionKey
    // acima, então cada pasta sempre tem o mesmo ID enquanto seu caminho não mudar.
    override fun getItemId(position: Int): Long {
        return dirs.getOrNull(position)?.path?.hashCode()?.toLong() ?: RecyclerView.NO_ID
    }

//    override fun getItemKeyPosition(key: Int) = dirs.indexOfFirst { it.path.hashCode() == key }
    override fun getItemKeyPosition(key: Int): Int {
        return keyToPositionCache[key] ?: dirs.indexOfFirst { (it as? Directory)?.path?.hashCode() == key }
    }

    override fun onActionModeCreated() {
        swipeRefreshLayout?.isRefreshing = false
        swipeRefreshLayout?.isEnabled = false
    }

    override fun onActionModeDestroyed() {
        if (isDragAndDropping) {
            notifyDataSetChanged()

            val reorderedFoldersList = dirs.map { it.path }
            config.customFoldersOrder = TextUtils.join("|||", reorderedFoldersList)
            config.directorySorting = SORT_BY_CUSTOM
        }

        isDragAndDropping = false
        swipeRefreshLayout?.isEnabled = activity.config.enablePullToRefresh
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        setVisibleAnimatablesRunning(true)
    }

    override fun onViewDetachedFromWindow(holder: ViewHolder) {
        (holder.itemView.findViewById<ImageView>(R.id.dir_thumbnail)?.drawable as? Animatable)?.let {
            try { if (it.isRunning) it.stop() } catch (_: Exception) {}
        }
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        if (!activity.isDestroyed) {
            val thumbnail = holder.itemView.findViewById<ImageView>(R.id.dir_thumbnail)
            if (thumbnail != null) {
                (thumbnail.drawable as? Animatable)?.let {
                    try { if (it.isRunning) it.stop() } catch (_: Exception) {}
                }
                thumbnail.tag = null
                Glide.with(thumbnail).clear(thumbnail)
                thumbnail.setImageDrawable(null)
            }
        }
    }

    private fun checkHideBtnVisibility(menu: Menu, selectedPaths: ArrayList<String>) {
        menu.findItem(R.id.cab_hide).isVisible =
            (!isRPlus() || isExternalStorageManager()) && selectedPaths.any { !it.doesThisOrParentHaveNoMedia(HashMap(), null) }

        menu.findItem(R.id.cab_unhide).isVisible =
            (!isRPlus() || isExternalStorageManager()) && selectedPaths.any { it.doesThisOrParentHaveNoMedia(HashMap(), null) }
    }

    private fun checkPinBtnVisibility(menu: Menu, selectedPaths: ArrayList<String>) {
        val pinnedFolders = config.pinnedFolders
        menu.findItem(R.id.cab_pin).isVisible = selectedPaths.any { !pinnedFolders.contains(it) }
        menu.findItem(R.id.cab_unpin).isVisible = selectedPaths.any { pinnedFolders.contains(it) }
    }

    private fun moveSelectedItemsToTop() {
        selectedKeys.toMutableList().reversed().forEach { key ->
            val position = dirs.indexOfFirst { it.path.hashCode() == key }
            val tempItem = dirs[position]
            dirs.removeAt(position)
            dirs.add(0, tempItem)
        }

        rebuildPositionCache()
        notifyDataSetChanged()
    }

    private fun moveSelectedItemsToBottom() {
        selectedKeys.forEach { key ->
            val position = dirs.indexOfFirst { it.path.hashCode() == key }
            val tempItem = dirs[position]
            dirs.removeAt(position)
            dirs.add(dirs.size, tempItem)
        }

        rebuildPositionCache()
        notifyDataSetChanged()
    }

    private fun showProperties() {
        activity.safeRun("Propriedades") {
            if (selectedKeys.size <= 1) {
                val path = getFirstSelectedItemPath() ?: return@safeRun
                if (path != FAVORITES && path != RECYCLE_BIN) {
                    activity.handleLockedFolderOpening(path) { success ->
                        if (success) {
                            activity.safeRun("Propriedades") {
                                PropertiesDialog(activity, path, config.shouldShowHidden)
                            }
                        }
                    }
                }
            } else {
                PropertiesDialog(activity, getSelectedPaths().filter {
                    it != FAVORITES && it != RECYCLE_BIN && !config.isFolderProtected(it)
                }.toMutableList(), config.shouldShowHidden)
            }
        }
    }

    private fun renameDir() {
        if (selectedKeys.size == 1) {
            val firstDir = getFirstSelectedItem() ?: return
            val sourcePath = firstDir.path
            val dir = File(sourcePath)
            if (activity.isAStorageRootFolder(dir.absolutePath)) {
                activity.toast(com.goodwy.commons.R.string.rename_folder_root)
                return
            }

            activity.handleLockedFolderOpening(sourcePath) { success ->
                if (success) {
                    RenameItemDialog(activity, dir.absolutePath) {
                        activity.runOnUiThread {
                            firstDir.apply {
                                path = it
                                name = it.getFilenameFromPath()
                                tmb = File(it, tmb.getFilenameFromPath()).absolutePath
                            }
                            updateDirs(dirs)
                            ensureBackgroundThread {
                                try {
                                    activity.directoryDB.updateDirectoryAfterRename(firstDir.tmb, firstDir.name, firstDir.path, sourcePath)
                                    listener?.refreshItems()
                                } catch (e: Exception) {
                                    activity.showErrorToast(e)
                                }
                            }
                        }
                    }
                }
            }
        } else {
            val paths = getSelectedPaths().filter { !activity.isAStorageRootFolder(it) && !config.isFolderProtected(it) } as ArrayList<String>
            RenameItemsDialog(activity, paths) {
                listener?.refreshItems()
            }
        }
    }

    private fun toggleFoldersVisibility(hide: Boolean) {
        val selectedPaths = getSelectedPaths()
        if (hide && selectedPaths.contains(RECYCLE_BIN)) {
            config.showRecycleBinAtFolders = false
            if (selectedPaths.size == 1) {
                listener?.refreshItems()
                finishActMode()
            }
        }

        if (hide) {
            if (config.wasHideFolderTooltipShown) {
                hideFolders(selectedPaths)
            } else {
                config.wasHideFolderTooltipShown = true
                ConfirmationDialog(activity, activity.getString(R.string.hide_folder_description)) {
                    hideFolders(selectedPaths)
                }
            }
        } else {
            if (selectedPaths.any { it.isThisOrParentFolderHidden() }) {
                ConfirmationDialog(activity, "", R.string.cant_unhide_folder, com.goodwy.commons.R.string.ok, 0) {}
                return
            }

            selectedPaths.filter { it != FAVORITES && it != RECYCLE_BIN && (selectedPaths.size == 1 || !config.isFolderProtected(it)) }.forEach {
                val path = it
                activity.handleLockedFolderOpening(path) { success ->
                    if (success) {
                        if (path.containsNoMedia()) {
                            activity.removeNoMedia(path) {
                                if (config.shouldShowHidden) {
                                    updateFolderNames()
                                } else {
                                    activity.runOnUiThread {
                                        listener?.refreshItems()
                                        finishActMode()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun hideFolders(paths: ArrayList<String>) {
        for (path in paths) {
            activity.handleLockedFolderOpening(path) { success ->
                if (success) {
                    hideFolder(path)
                }
            }
        }
    }

    private fun tryEmptyRecycleBin(askConfirmation: Boolean) {
        if (askConfirmation) {
            activity.showRecycleBinEmptyingDialog {
                emptyRecycleBin()
            }
        } else {
            emptyRecycleBin()
        }
    }

    private fun emptyRecycleBin() {
        activity.handleLockedFolderOpening(RECYCLE_BIN) { success ->
            if (success) {
                activity.emptyTheRecycleBin {
                    listener?.refreshItems()
                }
            }
        }
    }

    private fun emptyAndDisableRecycleBin() {
        activity.handleLockedFolderOpening(RECYCLE_BIN) { success ->
            if (success) {
                activity.showRecycleBinEmptyingDialog {
                    activity.emptyAndDisableTheRecycleBin {
                        listener?.refreshItems()
                    }
                }
            }
        }
    }

    private fun updateFolderNames() {
        val includedFolders = config.includedFolders
        val hidden = activity.getString(R.string.hidden)
        dirs.forEach {
            it.name = activity.checkAppendingHidden(it.path, hidden, includedFolders, ArrayList())
        }
        recalcularOcultos()
        listener?.updateDirectories(dirs.toMutableList() as ArrayList)
        activity.runOnUiThread {
            updateDirs(dirs)
        }
    }

    private fun hideFolder(path: String) {
        activity.addNoMedia(path) {
            if (config.shouldShowHidden) {
                updateFolderNames()
            } else {
                val affectedPositions = ArrayList<Int>()
                val includedFolders = config.includedFolders
                val newDirs = dirs.filterIndexed { index, directory ->
                    val removeDir = directory.path.doesThisOrParentHaveNoMedia(HashMap(), null) && !includedFolders.contains(directory.path)
                    if (removeDir) {
                        affectedPositions.add(index)
                    }
                    !removeDir
                } as ArrayList<Directory>

                activity.runOnUiThread {
                    affectedPositions.sortedDescending().forEach {
                        notifyItemRemoved(it)
                    }

                    currentDirectoriesHash = newDirs.hashCode()
                    dirs = newDirs

                    finishActMode()
                    listener?.updateDirectories(newDirs)
                }
            }
        }
    }

    private fun tryExcludeFolder() {
        val selectedPaths = getSelectedPaths()
        val paths = selectedPaths.filter { it != PATH && it != RECYCLE_BIN && it != FAVORITES }.toSet()
        if (selectedPaths.contains(RECYCLE_BIN)) {
            config.showRecycleBinAtFolders = false
            if (selectedPaths.size == 1) {
                listener?.refreshItems()
                finishActMode()
            }
        }

        if (paths.size == 1) {
            ExcludeFolderDialog(activity, paths.toMutableList()) {
                listener?.refreshItems()
                finishActMode()
            }
        } else if (paths.size > 1) {
            config.addExcludedFolders(paths)
            listener?.refreshItems()
            finishActMode()
        }
    }

    private fun tryLockFolder() {
        if (config.wasFolderLockingNoticeShown) {
            lockFolder()
        } else {
            FolderLockingNoticeDialog(activity) {
                lockFolder()
            }
        }
    }

    private fun lockFolder() {
        SecurityDialog(activity, "", SHOW_ALL_TABS) { hash, type, success ->
            if (success) {
                getSelectedPaths().filter { !config.isFolderProtected(it) }.forEach {
                    config.addFolderProtection(it, hash, type)
                    lockedFolderPaths.add(it)
                }

                listener?.refreshItems()
                finishActMode()
            }
        }
    }

    private fun unlockFolder() {
        val paths = getSelectedPaths()
        val firstPath = paths.first()
        val tabToShow = config.getFolderProtectionType(firstPath)
        val hashToCheck = config.getFolderProtectionHash(firstPath)
        SecurityDialog(activity, hashToCheck, tabToShow) { hash, type, success ->
            if (success) {
                paths.filter { config.isFolderProtected(it) && config.getFolderProtectionType(it) == tabToShow && config.getFolderProtectionHash(it) == hashToCheck }
                    .forEach {
                        config.removeFolderProtection(it)
                        lockedFolderPaths.remove(it)
                    }

                listener?.refreshItems()
                finishActMode()
            }
        }
    }

    private fun pinFolders(pin: Boolean) {
        if (pin) {
            config.addPinnedFolders(getSelectedPaths().toHashSet())
        } else {
            config.removePinnedFolders(getSelectedPaths().toHashSet())
        }

        currentDirectoriesHash = 0
        pinnedFolders = config.pinnedFolders
        listener?.recheckPinnedFolders()
    }

    private fun changeOrder() {
        isDragAndDropping = true
        notifyDataSetChanged()
        actMode?.invalidate()

        if (startReorderDragListener == null) {
            val touchHelper = ItemTouchHelper(ItemMoveCallback(this, true))
            touchHelper.attachToRecyclerView(recyclerView)

            startReorderDragListener = object : StartReorderDragListener {
                override fun requestDrag(viewHolder: RecyclerView.ViewHolder) {
                    touchHelper.startDrag(viewHolder)
                }
            }
        }
    }

    private fun copyFilesTo() {
        handleLockedFolderOpeningForFolders(getSelectedPaths()) {
            copyMoveTo(it, true)
        }
    }

    private fun moveFilesTo() {
        activity.handleDeletePasswordProtection {
            handleLockedFolderOpeningForFolders(getSelectedPaths()) {
                copyMoveTo(it, false)
            }
        }
    }

    private fun copyMoveTo(selectedPaths: Collection<String>, isCopyOperation: Boolean) {
        val paths = ArrayList<String>()
        val showHidden = config.shouldShowHidden
        selectedPaths.forEach {
            val filter = config.filterMedia
            File(it).listFiles()?.filter {
                !File(it.absolutePath).isDirectory &&
                    it.absolutePath.isMediaFile() && (showHidden || !it.name.startsWith('.')) &&
                    ((it.isImageFast() && filter and TYPE_IMAGES != 0) ||
                        (it.isVideoFast() && filter and TYPE_VIDEOS != 0) ||
                        (it.isGif() && filter and TYPE_GIFS != 0) ||
                        (it.isRawFast() && filter and TYPE_RAWS != 0) ||
                        (it.isSvg() && filter and TYPE_SVGS != 0))
            }?.mapTo(paths) { it.absolutePath }
        }

        val fileDirItems = paths.map { FileDirItem(it, it.getFilenameFromPath()) } as ArrayList<FileDirItem>
        activity.tryCopyMoveFilesTo(fileDirItems, isCopyOperation) {
            val destinationPath = it
            val newPaths = fileDirItems.map { "$destinationPath/${it.name}" }.toMutableList() as ArrayList<String>
            activity.rescanPaths(newPaths) {
                activity.fixDateTaken(newPaths, false)
            }

            config.tempFolderPath = ""
            listener?.refreshItems()
            finishActMode()
        }
    }

    private fun tryCreateShortcut() {
        activity.handleLockedFolderOpening(getFirstSelectedItemPath() ?: "") { success ->
            if (success) {
                createShortcut()
            }
        }
    }

    private fun createShortcut() {
        val manager = activity.getSystemService(ShortcutManager::class.java)
        if (manager.isRequestPinShortcutSupported) {
            val dir = getFirstSelectedItem() ?: return
            val path = dir.path
            val drawable = resources.getDrawable(R.drawable.shortcut_image).mutate()
            val coverThumbnail = config.parseAlbumCovers().firstOrNull { it.path == dir.path }?.tmb ?: dir.tmb
            activity.getShortcutImage(coverThumbnail, drawable) {
                val intent = Intent(activity, MediaActivity::class.java)
                intent.action = Intent.ACTION_VIEW
                intent.flags = intent.flags or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                intent.putExtra(DIRECTORY, path)

                val shortcut = ShortcutInfo.Builder(activity, path)
                    .setShortLabel(dir.name)
                    .setIcon(Icon.createWithBitmap(drawable.convertToBitmap()))
                    .setIntent(intent)
                    .build()

                manager.requestPinShortcut(shortcut, null)
            }
        }
    }

    private fun askConfirmDelete() {
        when {
            config.isDeletePasswordProtectionOn -> activity.handleDeletePasswordProtection {
                deleteFolders()
            }

            config.skipDeleteConfirmation -> deleteFolders()
            else -> {
                val itemsCnt = selectedKeys.size
                if (itemsCnt == 1 && getSelectedItems().first().isRecycleBin()) {
                    ConfirmationDialog(
                        activity,
                        "",
                        com.goodwy.commons.R.string.empty_recycle_bin_confirmation,
                        com.goodwy.commons.R.string.yes,
                        com.goodwy.commons.R.string.no
                    ) {
                        deleteFolders()
                    }
                    return
                }

                val items = if (itemsCnt == 1) {
                    val folder = getSelectedPaths().first().getFilenameFromPath()
                    "\"$folder\""
                } else {
                    resources.getQuantityString(com.goodwy.commons.R.plurals.delete_items, itemsCnt, itemsCnt)
                }

                val fileDirItem = getFirstSelectedItem() ?: return
                val baseString = if (!config.useRecycleBin || config.tempSkipRecycleBin || (isOneItemSelected() && fileDirItem.areFavorites())) {
                    com.goodwy.commons.R.string.deletion_confirmation
                } else {
                    com.goodwy.commons.R.string.move_to_recycle_bin_confirmation
                }

                val question = String.format(resources.getString(baseString), items)
                val warning = resources.getQuantityString(com.goodwy.commons.R.plurals.delete_warning, itemsCnt, itemsCnt)
                ConfirmDeleteFolderDialog(activity, question, warning) {
                    deleteFolders()
                }
            }
        }
    }

    private fun deleteFolders() {
        if (selectedKeys.isEmpty()) {
            return
        }

        val SAFPath = getFirstSelectedItemPath() ?: return
        val selectedDirs = getSelectedItems()
        activity.handleSAFDialog(SAFPath) {
            if (!it) {
                return@handleSAFDialog
            }

            activity.handleSAFDialogSdk30(SAFPath) {
                if (!it) {
                    return@handleSAFDialogSdk30
                }

                var foldersToDelete = ArrayList<File>(selectedKeys.size)
                selectedDirs.forEach {
                    if (it.areFavorites() || it.isRecycleBin()) {
                        if (it.isRecycleBin()) {
                            tryEmptyRecycleBin(false)
                        } else {
                            ensureBackgroundThread {
                                activity.mediaDB.clearFavorites()
                                activity.favoritesDB.clearFavorites()
                                listener?.refreshItems()
                            }
                        }

                        if (selectedKeys.size == 1) {
                            finishActMode()
                        }
                    } else {
                        foldersToDelete.add(File(it.path))
                    }
                }

                handleLockedFolderOpeningForFolders(foldersToDelete.map { it.absolutePath }) {
                    listener?.deleteFolders(it.map { File(it) }.toMutableList() as ArrayList<File>)
                }
            }
        }
    }

    private fun handleLockedFolderOpeningForFolders(folders: Collection<String>, callback: (Collection<String>) -> Unit) {
        if (folders.size == 1) {
            activity.handleLockedFolderOpening(folders.first()) { success ->
                if (success) {
                    callback(folders)
                }
            }
        } else {
            val filtered = folders.filter { !config.isFolderProtected(it) }
            callback(filtered)
        }
    }

    private fun tryChangeAlbumCover(useDefault: Boolean) {
        activity.handleLockedFolderOpening(getFirstSelectedItemPath() ?: "") { success ->
            if (success) {
                changeAlbumCover(useDefault)
            }
        }
    }

    private fun changeAlbumCover(useDefault: Boolean) {
        if (selectedKeys.size != 1)
            return

        val path = getFirstSelectedItemPath() ?: return
        // Guarda a pasta alvo, para o storeCovers saber qual item invalidar em
        // vez de varrer o dispositivo inteiro.
        pendingCoverFolder = path

        if (useDefault) {
            val albumCovers = getAlbumCoversWithout(path)
            storeCovers(albumCovers)
        } else {
            pickMediumFrom(path, path)
        }
    }

    private fun pickMediumFrom(targetFolder: String, path: String) {
        PickMediumDialog(activity, path) {
            if (File(it).isDirectory) {
                pickMediumFrom(targetFolder, it)
            } else {
                // Usava getAlbumCoversWithout(path), sendo path a SUBCAPA escolhida.
                // Escolhendo a capa dentro de uma subpasta, a capa antiga da
                // pasta-pai nao era removida e ficavam duas capas na mesma pasta.
                val albumCovers = getAlbumCoversWithout(targetFolder)
                val cover = AlbumCover(targetFolder, it)
                albumCovers.add(cover)
                storeCovers(albumCovers)
            }
        }
    }

    private fun getAlbumCoversWithout(path: String) = config.parseAlbumCovers().filterNot { it.path == path } as ArrayList

    private fun storeCovers(albumCovers: ArrayList<AlbumCover>) {
        config.albumCovers = Gson().toJson(albumCovers)
        val folder = pendingCoverFolder
        pendingCoverFolder = null
        finishActMode()
        // refreshItems() roda getDirectories() INTEIRO: revarre todas as pastas do
        // dispositivo so para atualizar contadores - numa galeria grande leva
        // segundos. Trocar a capa de UMA pasta nao precisa disso.
        // getItemKeyPositionByPath() usa indexOfFirst na lista: se a pasta nao
        // estiver na lista exibida (filtro de busca, subpastas agrupadas), cai
        // no refresh completo e a troca volta a demorar segundos.
        var pos = getItemKeyPositionByPath(folder)
        if (pos < 0 && folder != null) {
            pos = getItemKeyPosition(folder.hashCode())
        }
        if (pos in 0 until dirs.size) {
            // A thumbnail exibida vem de `dir.tmb`, que foi calculada na ultima
            // VARREDURA COMPLETA. Trocar a capa so grava em config.albumCovers, entao o
            // notifyItemChanged redesenhava o item lendo o tmb ANTIGO do banco — a capa
            // nova so aparecia na proxima varredura (o mesmo delay do contador). Aqui
            // escreve a capa direto no item da lista e no banco: aparece na hora.
            val novoTmb = albumCovers.firstOrNull { it.path == folder }?.tmb
            if (folder != null && novoTmb != null) {
                (dirs.getOrNull(pos) as? Directory)?.let { dir ->
                    dir.tmb = novoTmb
                    activity.updateDBDirectory(dir)
                }
            }
            notifyItemChanged(pos)
        } else {
            listener?.refreshItems()
        }
    }

    private var pendingCoverFolder: String? = null

    private fun getItemKeyPositionByPath(path: String?): Int {
        if (path == null) return -1
        return dirs.indexOfFirst { (it as? Directory)?.path == path }
    }

    private fun getSelectedItems() = selectedKeys.mapNotNull { getItemWithKey(it) } as ArrayList<Directory>

    private fun getSelectedPaths() = getSelectedItems().map { it.path } as ArrayList<String>

    private fun getFirstSelectedItem() = getItemWithKey(selectedKeys.first())

    private fun getFirstSelectedItemPath() = getFirstSelectedItem()?.path

    private fun getItemWithKey(key: Int): Directory? = dirs.firstOrNull { it.path?.hashCode() == key }

    private fun fillLockedFolders() {
        lockedFolderPaths.clear()
        dirs.map { it.path }.filter { config.isFolderProtected(it) }.forEach {
            lockedFolderPaths.add(it)
        }
    }

    fun updateDirs(newDirs: ArrayList<Directory>) {
        // clone() copiava apenas a lista; os objetos Directory
        // continuavam compartilhados com a lista recebida.
        // Pasta que nao existe mais no disco nao deve aparecer na lista. Quando as fotos sao
        // movidas por fora do app (Termux, PC, outro gerenciador), a linha continua no banco e a
        // pasta segue listada, com capa e contagem velhas. Favoritos e Lixeira sao virtuais.
        val existentes = ArrayList<Directory>(newDirs.size)
        for (d in newDirs) {
            val existe = d.path == FAVORITES || d.path == RECYCLE_BIN || try {
                File(d.path).exists()
            } catch (_: Exception) {
                true
            }
            if (existe) {
                existentes.add(d)
            }
        }
        if (existentes.size != newDirs.size) {
            com.goodwy.gallery.extensions.Right100Diag.add(
                "pastas: " + (newDirs.size - existentes.size) + " pasta(s) sem nada no disco, ocultadas da lista"
            )
        }
        val directories = ArrayList(existentes.map { it.copy() })
        if (directories.hashCode() != currentDirectoriesHash) {
            val oldDirs = dirs
            currentDirectoriesHash = directories.hashCode()
            dirs = directories
            fillLockedFolders()
            DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = oldDirs.size
                override fun getNewListSize() = directories.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                    oldDirs[oldItemPosition].path == directories[newItemPosition].path
                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int) =
                    oldDirs[oldItemPosition] == directories[newItemPosition]
            }).dispatchUpdatesTo(this)
            finishActMode()
        }
        rebuildPositionCache()
        recalcularOcultos()
    }

    private fun rebuildPositionCache() {
        keyToPositionCache.clear()
        dirs.forEachIndexed { index, item ->
            keyToPositionCache[item.path.hashCode()] = index
        }
    }

    private fun rebindVisibleFolders() {
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    fun updateAnimateGifs(animateGifs: Boolean) {
        if (this.animateGifs == animateGifs) return
        this.animateGifs = animateGifs
        rebindVisibleFolders()
    }

    fun updateCropThumbnails(cropThumbnails: Boolean) {
        if (this.cropThumbnails == cropThumbnails) return
        this.cropThumbnails = cropThumbnails
        rebindVisibleFolders()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupView(view: View, directory: Directory, holder: ViewHolder) {
        val isSelected = selectedKeys.contains(directory.path.hashCode())
        bindItem(view).apply {
            dirPath?.text = "${directory.path.substringBeforeLast("/")}/"
            val thumbnailPath =
                capasAtuais().firstOrNull { it.path == directory.path }?.tmb ?: directory.tmb
            val thumbnailType = when {
                thumbnailPath.isVideoFast() -> TYPE_VIDEOS
                thumbnailPath.isGif() -> TYPE_GIFS
                thumbnailPath.isRawFast() -> TYPE_RAWS
                thumbnailPath.isSvg() -> TYPE_SVGS
                else -> TYPE_IMAGES
            }

            dirCheck.beVisibleIf(isSelected)
            if (isSelected) {
                dirCheck.background?.applyColorFilter(properPrimaryColor)
                dirCheck.applyColorFilter(contrastColor)
            }


            if (isListViewType) {
                dirHolder.isSelected = isSelected
            }

            if (scrollHorizontally && !isListViewType && folderStyle == FOLDER_STYLE_ROUNDED_CORNERS) {
                (dirThumbnail.layoutParams as RelativeLayout.LayoutParams).addRule(RelativeLayout.ABOVE, dirName.id)

                val photoCntParams = (photoCnt.layoutParams as RelativeLayout.LayoutParams)
                val nameParams = (dirName.layoutParams as RelativeLayout.LayoutParams)
                nameParams.removeRule(RelativeLayout.BELOW)

                if (config.showFolderMediaCount == FOLDER_MEDIA_CNT_LINE) {
                    nameParams.addRule(RelativeLayout.ABOVE, photoCnt.id)
                    nameParams.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM)

                    photoCntParams.removeRule(RelativeLayout.BELOW)
                    photoCntParams.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                } else {
                    nameParams.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                }
            }

            if (lockedFolderPaths.contains(directory.path)) {
                dirLock.beVisible()
                dirLock.background = ColorDrawable(root.context.getProperBackgroundColor())
                dirLock.applyColorFilter(root.context.getProperBackgroundColor().getContrastColor())
            } else {
                dirLock.beGone()
                val roundedCorners = when {
                    isListViewType -> ROUNDED_CORNERS_SMALL
                    folderStyle == FOLDER_STYLE_SQUARE -> ROUNDED_CORNERS_NONE
                    else -> ROUNDED_CORNERS_SMALL //ROUNDED_CORNERS_BIG
                }

                dirThumbnail.setBackgroundResource(
                    when (roundedCorners) {
                        ROUNDED_CORNERS_SMALL -> R.drawable.placeholder_rounded_small
                        ROUNDED_CORNERS_BIG -> R.drawable.placeholder_rounded_big
                        else -> R.drawable.placeholder_square
                    }
                )
                val thumbnailKey = "${directory.path}|$thumbnailPath"
                dirThumbnail.tag = thumbnailKey

                activity.loadImage(
                    type = thumbnailType,
                    path = thumbnailPath,
                    target = dirThumbnail,
                    horizontalScroll = scrollHorizontally,
                    animateGifs = animateGifs,
                    cropThumbnails = cropThumbnails,
                    roundCorners = roundedCorners,
                    // Evita reutilizar capas antigas decodificadas com resolução baixa.
                    // getKey() e' "$path-$modified", e trocar a capa NAO muda o modified:
                    // o Glide via a mesma chave e devolvia do cache a imagem antiga, por
                    // isso a capa nova so aparecia na proxima varredura. Incluindo a capa na
                    // assinatura, mudar a capa passa a ser chave nova e o Glide rele do disco.
                    signature = ObjectKey(
                        "directory-thumbnail-v11-${directory.getKey()}-"
                            + thumbnailPath
                    ),
                    columnCount = config.dirColumnCnt,
                    onError = {
                        if (dirThumbnail.tag == thumbnailKey) {
                            dirThumbnail.scaleType = ImageView.ScaleType.CENTER
                            val icone = if (directory.path == RECYCLE_BIN) R.drawable.ic_folder_open_vector else R.drawable.ic_vector_warning_colored
                            dirThumbnail.setImageDrawable(AppCompatResources.getDrawable(activity, icone))
                        }
                    },
                    onReady = {
                        if (dirThumbnail.tag == thumbnailKey) {
                            (dirThumbnail.drawable as? android.graphics.drawable.Animatable)?.let {
                                if (!it.isRunning) it.start()
                            }
                        }
                    }
                )
            }

            dirPin.beVisibleIf(pinnedFolders.contains(directory.path))
            dirLocation.beVisibleIf(directory.location != LOCATION_INTERNAL)
            if (dirLocation.isVisible()) {
                dirLocation.setImageResource(if (directory.location == LOCATION_SD) R.drawable.ic_sd_card_vector else R.drawable.ic_usb_vector)
            }

            val itemCount = directory.subfoldersMediaCount
            photoCnt.text = activity.resources.getQuantityString(com.goodwy.commons.R.plurals.items, itemCount, itemCount)
            photoCnt.beVisibleIf(showMediaCount == FOLDER_MEDIA_CNT_LINE)

            // Show folder size badge
            dirSize?.apply {
                if (showFolderSize && directory.size > 0) {
                    text = android.text.format.Formatter.formatFileSize(activity, directory.size)
                    beVisible()
                    if (isListViewType || folderStyle == FOLDER_STYLE_ROUNDED_CORNERS) {
                        setTextColor(textColor)
                    }
                } else {
                    beGone()
                }
            }

            if (limitFolderTitle) {
                dirName.setSingleLine()
                dirName.ellipsize = TextUtils.TruncateAt.MIDDLE
            }

            // O rotulo "(oculto)" era escrito so por updateFolderNames(), que roda apenas quando
            // o usuario oculta/mostra uma pasta pela barra de acoes: pasta que ja estava oculta
            // nunca era marcada, e a marca sumia na varredura seguinte (que reconstroi os
            // Directory com o nome limpo). Agora monta no desenho: tira o rotulo que estiver
            // gravado no nome e recoloca so se a pasta estiver oculta AGORA.
            var nameCount = if (config.shouldShowHidden) {
                val rotuloOculto = activity.getString(R.string.hidden)
                val base = if (directory.name.endsWith(" $rotuloOculto")) {
                    directory.name.removeSuffix(" $rotuloOculto")
                } else {
                    directory.name
                }
                // Se a passada de fundo ainda nao terminou (ou nunca rodou para esta pasta),
                // calcula na hora com a lista ja carregada - assim o rotulo nao depende de
                // um rebind posterior para aparecer.
                val oculta = ocultosCalculados.getOrPut(directory.path) {
                    directory.path.estaOculta(HashSet(config.includedFolders), noMediaDoApp)
                }
                if (oculta) "$base $rotuloOculto" else base
            } else {
                directory.name
            }

            if (showMediaCount == FOLDER_MEDIA_CNT_BRACKETS) {
                nameCount += " (${directory.subfoldersMediaCount})"
            }

            if (groupDirectSubfolders) {
                if (directory.subfoldersCount > 1) {
                    nameCount += " [${directory.subfoldersCount}]"
                }
            }

            dirName.text = nameCount

            if (isListViewType || folderStyle == FOLDER_STYLE_ROUNDED_CORNERS) {
                photoCnt.setTextColor(textColor)
                dirName.setTextColor(textColor)
                dirLocation.applyColorFilter(textColor)
            }

            if (isListViewType) {
                dirPath?.setTextColor(textColor)
                dirPin.applyColorFilter(textColor)
                dirLocation.applyColorFilter(textColor)
                dirDragHandle.beVisibleIf(isDragAndDropping)

                val fontSize: Float = activity.getTextSizeDirBig(fontSizeDir)
                val fontSizeSmall: Float = activity.getTextSizeDirSmall(fontSizeDir)
                dirName.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontSize)
                dirPath?.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontSizeSmall)
                photoCnt.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontSizeSmall)
            } else {
                dirDragHandleWrapper?.beVisibleIf(isDragAndDropping)

                val fontSize: Float = activity.getTextSizeDir(fontSizeDir)
                dirName.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontSize)
                photoCnt.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontSize)
            }

            if (isDragAndDropping) {
                if (isListViewType) dirDragHandle.applyColorFilter(textColor)
                dirDragHandle.setOnTouchListener { v, event ->
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        startReorderDragListener?.requestDrag(holder)
                    }
                    false
                }
            }
        }
    }

    override fun onRowMoved(fromPosition: Int, toPosition: Int) {
        if (fromPosition < toPosition) {
            for (i in fromPosition until toPosition) {
                Collections.swap(dirs, i, i + 1)
            }
        } else {
            for (i in fromPosition downTo toPosition + 1) {
                Collections.swap(dirs, i, i - 1)
            }
        }

        rebuildPositionCache()
        notifyItemMoved(fromPosition, toPosition)
    }

    override fun onRowSelected(myViewHolder: ViewHolder?) {
        swipeRefreshLayout?.isEnabled = false
    }

    override fun onRowClear(myViewHolder: ViewHolder?) {
        swipeRefreshLayout?.isEnabled = activity.config.enablePullToRefresh
    }

    override fun onChange(position: Int) = dirs.getOrNull(position)?.getBubbleText(directorySorting, activity, dateFormat, timeFormat) ?: ""


    /**
     * Confere TODA pasta da lista e guarda o resultado em ocultosCalculados, fora da thread
     * principal: File.exists() em varias pastas por item nao pode rodar no desenho.
     */
    private fun recalcularOcultos() {
        val caminhos = dirs.map { it.path }
        val incluidos = HashSet(config.includedFolders)

        ensureBackgroundThread {
            // getNoMediaFoldersSync() pode consultar o MediaStore na primeira vez: nunca na UI.
            val lista = try {
                activity.getNoMediaFoldersSync()
            } catch (_: Exception) {
                ArrayList<String>()
            }

            val chave = caminhos.joinToString("\n") + "\u0001" + incluidos.sorted().joinToString("\n") +
                "\u0001" + lista.sorted().joinToString("\n")
            if (chave == ultimaChaveOcultos) return@ensureBackgroundThread
            ultimaChaveOcultos = chave

            val mapa = HashMap<String, Boolean>(caminhos.size * 2)
            val detalhes = StringBuilder()
            caminhos.forEach { caminho ->
                val resultado = caminho.estaOculta(incluidos, lista, detalhes)
                mapa[caminho] = resultado
            }

            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) {
                    return@runOnUiThread
                }
                noMediaDoApp = lista
                ocultosCalculados.clear()
                ocultosCalculados.putAll(mapa)
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "oculto: marcadas=" + mapa.count { it.value } + " de " + mapa.size +
                        " nomediaLista=" + lista.size + " | " + detalhes.toString().trim()
                )
                rebindVisibleFolders()
            }
        }
    }

    /**
     * Oculta = caminho com pasta de nome iniciado por ponto, ou .nomedia na propria pasta ou em
     * qualquer pasta pai. Caminho incluido manualmente nas configuracoes nunca e marcado,
     * igual ao checkAppendingHidden().
     */
    /**
     * Oculta = ponto no caminho, OU .nomedia na pasta/em pasta pai segundo a lista do proprio
     * app (getNoMediaFoldersSync), OU o arquivo .nomedia existindo no disco. As tres coisas sao
     * conferidas porque em versoes anteriores so a terceira existia e ela nao concordou com a
     * lista do app neste aparelho. O `detalhes` vai para o diagnostico: mostra, pasta por pasta,
     * o que cada checagem respondeu - sem isso, um erro aqui vira adivinhacao.
     */
    private fun String.estaOculta(
        incluidos: MutableSet<String>,
        noMedia: List<String>,
        detalhes: StringBuilder? = null
    ): Boolean {
        val alvo = trimEnd('/')
        val incluida = alvo.isThisOrParentIncluded(incluidos)
        val ponto = alvo.contains("/.")

        var naLista = false
        if (!ponto) {
            naLista = noMedia.any { n ->
                val p = n.trimEnd('/')
                alvo.equals(p, true) || alvo.startsWith("$p/", true)
            }
        }

        var noArquivo = false
        if (!ponto && !naLista) {
            var atual: File? = File(alvo)
            while (atual != null) {
                try {
                    if (File(atual, NOMEDIA).exists()) {
                        noArquivo = true
                        break
                    }
                } catch (_: Exception) {
                }
                if (atual.absolutePath == "/") break
                atual = atual.parentFile
            }
        }

        // incluida nao entra na conta: pasta incluida nas configuracoes continua sendo oculta
        val resultado = ponto || naLista || noArquivo
        if (detalhes != null && detalhes.length < 3000) {
            detalhes.append(alvo.substringAfterLast('/'))
                .append("[inc=").append(if (incluida) 1 else 0)
                .append(",pt=").append(if (ponto) 1 else 0)
                .append(",lst=").append(if (naLista) 1 else 0)
                .append(",arq=").append(if (noArquivo) 1 else 0)
                .append(",fin=").append(if (resultado) 1 else 0)
                .append("] ")
        }
        return resultado
    }

    private fun bindItem(view: View): DirectoryItemBinding {
        return when {
            isListViewType -> DirectoryItemListBinding.bind(view).toItemBinding()
            folderStyle == FOLDER_STYLE_SQUARE -> DirectoryItemGridSquareBinding.bind(view).toItemBinding()
            else -> DirectoryItemGridRoundedCornersBinding.bind(view).toItemBinding()
        }
    }
}
