package com.goodwy.gallery.activities

import android.app.WallpaperManager
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.os.Bundle
import android.os.Handler
import android.speech.RecognizerIntent
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RelativeLayout
import androidx.core.net.toUri
import androidx.core.view.children
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.request.RequestOptions
import com.bumptech.glide.request.target.SimpleTarget
import com.bumptech.glide.request.transition.Transition
import com.goodwy.gallery.App
import com.goodwy.commons.dialogs.CreateNewFolderDialog
import com.goodwy.commons.dialogs.RadioGroupDialog
import com.goodwy.commons.extensions.*
import com.goodwy.commons.helpers.*
import com.goodwy.commons.models.FileDirItem
import com.goodwy.commons.models.RadioItem
import com.goodwy.commons.views.MyGridLayoutManager
import com.goodwy.commons.views.MyRecyclerView
import com.goodwy.gallery.R
import com.goodwy.gallery.adapters.MediaAdapter
import com.goodwy.gallery.asynctasks.GetMediaAsynctask
import com.goodwy.gallery.databases.GalleryDatabase
import com.goodwy.gallery.databinding.ActivityMediaBinding
import com.goodwy.gallery.dialogs.*
import com.goodwy.gallery.extensions.*
import com.goodwy.gallery.helpers.*
import com.goodwy.gallery.interfaces.MediaOperationsListener
import com.goodwy.gallery.models.Medium
import com.goodwy.gallery.models.ThumbnailItem
import com.goodwy.gallery.models.ThumbnailSection
import com.google.android.material.appbar.AppBarLayout
import java.io.File
import java.io.IOException
import java.util.Objects
import kotlin.math.abs

class MediaActivity : SimpleActivity(), MediaOperationsListener {
    override var isSearchBarEnabled = true

    private val LAST_MEDIA_CHECK_PERIOD = 3000L

    private var mPath = ""
    private var mIsGetImageIntent = false
    private var mIsGetVideoIntent = false
    private var mIsGetAnyIntent = false
    private var mIsGettingMedia = false
    @Volatile private var mMediaInvalidated = true
    @Volatile private var mLastSuccessfulMediaLoadAt = 0L
    private var mAllowPickingMultiple = false
    private var mShowAll = false
    private var mLoadedInitialPhotos = false
    // mMedia e' ESTATICO (companion object): sobrevive a fechar e abrir outra MediaActivity.
    // Ja a grade (adapter) e' de CADA Activity. Sem esta flag, a tela nova achava que a lista
    // era "a mesma de antes" e pulava setupAdapter() - a lista tinha 4 itens na memoria e a
    // grade ficava vazia. So aparecia de novo depois de visitar outra pasta, porque ai mMedia
    // mudava e o fluxo completo rodava.
    @Volatile private var mGradeMontada = false
    private var mShowLoadingIndicator = true
    private var mWasFullscreenViewOpen = false
    private var mTabsHideListenerAdded = false
    private var mLastSearchedText = ""
    @Volatile private var mSearchGeneration = 0L
    private var mLatestMediaId = 0L
    private var mLatestMediaDateId = 0L
    private var mLastMediaHandler = Handler()
    private val mSearchHandler = Handler()
    private var mTempShowHiddenHandler = Handler()
    private var mCurrAsyncTask: GetMediaAsynctask? = null
    @Volatile private var mMediaScanGeneration = 0
    private var mZoomListener: MyRecyclerView.MyZoomListener? = null

    // Evita iniciar dois preenchimentos concorrentes para a mesma pasta quando a lista
    // vem primeiro do Room e depois do MediaStore.
    private val durationFillLock = Any()
    private var durationFillPath = ""

    private var mStoredAnimateGifs = true
    private var mStoredCropThumbnails = true
    private var mStoredScrollHorizontally = true
    private var mStoredShowFileTypes = true
    private var mStoredRoundedCorners = false
    private var mStoredMarkFavoriteItems = true
    private var mStoredTextColor = 0
    private var mStoredPrimaryColor = 0
    private var mStoredThumbnailSpacing = 0
    private var mStoredHideTopBarWhenScroll = false
    private var isSpeechToTextAvailable = false
    private var wasKeyboardVisible = false

    private val binding by viewBinding(ActivityMediaBinding::inflate)

    companion object {
        // @Volatile: mMedia/mMediaPath são escritos e lidos por várias threads em paralelo
        // (UI thread, callback do AsyncTask, thread de getCachedMedia, thread de
        // fillMissingVideoDurations). Sem @Volatile, uma thread pode não enxergar a
        // reatribuição feita por outra (visibilidade de memória), o que já foi observado
        // causando comportamento inconsistente / crash ao abrir pastas rapidamente.
        @Volatile
        var mMedia = ArrayList<ThumbnailItem>()
        @Volatile
        var mMediaPath = ""

        // Paths removidos recentemente pelo usuário (delete/move). Mantidos por 10s
        // para impedir que uma varredura do MediaStore anterior à atualização do sistema
        // reintroduza o item apagado/movido, causando a "tela de erro" persistente.
        private val recentlyRemovedPaths = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private const val RECENTLY_REMOVED_TTL_MS = 180_000L  // 3 minutos (era 30s)

        // Restaurar/livre: o path sai da lista de removidos. Sem isso o filtro continuava
        // escondendo a midia pelos 3 minutos do TTL - sintoma: fica saindo e aparecendo,
        // ou nao aparece.
        fun unmarkRecentlyRemoved(paths: List<String>) {
            if (paths.isEmpty()) return
            var freed = 0
            paths.forEach { path ->
                if (recentlyRemovedPaths.remove(path) != null) freed++
            }
            if (freed > 0) {
                App.logGesture("unmarkRecentlyRemoved liberou $freed path(s)")
            }
        }

        fun markRecentlyRemoved(paths: List<String>) {
            val now = System.currentTimeMillis()
            paths.forEach { recentlyRemovedPaths[it] = now }
            // Limpa entradas expiradas
            recentlyRemovedPaths.entries.removeAll { now - it.value > RECENTLY_REMOVED_TTL_MS }
        }

        fun filterRecentlyRemoved(media: ArrayList<ThumbnailItem>): ArrayList<ThumbnailItem> {
            if (recentlyRemovedPaths.isEmpty()) return media
            val now = System.currentTimeMillis()
            recentlyRemovedPaths.entries.removeAll { now - it.value > RECENTLY_REMOVED_TTL_MS }
            if (recentlyRemovedPaths.isEmpty()) return media

            // Filtra TODOS os itens cujo path foi removido recentemente
            val result = ArrayList(media.filter { item ->
                when (item) {
                    is Medium -> !recentlyRemovedPaths.containsKey(item.path)
                    else -> true  // Mantém ThumbnailSection e outros tipos
                }
            })
            val removedCount = media.size - result.size
            if (removedCount > 0) {
                App.logGesture("filterRecentlyRemoved stripped $removedCount stale item(s) (recentlyRemovedPaths=${recentlyRemovedPaths.keys})")
            }
            return result
        }

        // mMedia/mMediaPath só guardam a ÚLTIMA pasta visitada (1 slot). Navegando por
        // várias pastas (A -> B -> A), a segunda visita a A já não batia nesse cache (porque
        // mMediaPath virou B ao visitar B), caindo sempre na consulta ao banco de novo. Este
        // mapa guarda as últimas quatro pastas visitadas (LRU) para reaproveitar navegação
        // recente sem manter uma cópia grande da biblioteca inteira em memória.
        // Sem teto. Era 60: ao abrir a 61a pasta a mais antiga saia da memoria e era
        // relida do zero na volta. Com o cache servindo de fonte principal, teto so cria
        // releitura. Quem ainda limpa e' o proprio Android sob pressao de memoria.
        private const val FOLDER_CACHE_MAX_SIZE = Int.MAX_VALUE
        // A lista em memória permanece válida por alguns minutos; alterações reais são
        // detectadas pelo checkLastMediaChanged e ações explícitas usam forceRefresh.
        // Sem prazo de validade. Ja foram 5 minutos: passado o prazo a lista em memoria
        // era descartada e o banco consultado de novo sem nenhum arquivo ter mudado.
        // Quem decide se a lista serve e' folderChangedOnDisk() (data da pasta + arquivo
        // mais novo), nao o relogio.
        private const val MEDIA_CACHE_TTL_MS = Long.MAX_VALUE
        val mFolderMediaCacheUpdatedAt = HashMap<String, Long>()
        // Data de modificacao da pasta no momento em que a lista foi guardada. Se mudou, entrou ou saiu
        // arquivo (mover, restaurar da lixeira, outro app) e a lista guardada esta velha.
        val mFolderMtime = HashMap<String, Long>()
        // Data do arquivo mais novo da pasta quando a lista foi guardada. A data da PASTA nao
        // muda quando um arquivo e sobrescrito com o mesmo nome; a do arquivo muda.
        val mFolderNewestFile = HashMap<String, Long>()

        fun folderMtimeNow(path: String): Long = try {
            if (path.startsWith("/")) java.io.File(path).lastModified() else 0L
        } catch (_: Exception) {
            0L
        }

        // Data do arquivo mais novo da pasta, em segundos. Uma leitura de diretorio, sem abrir
        // arquivo nenhum: basta para perceber midia nova, apagada, renomeada - ou sobrescrita
        // com o mesmo nome, que a data da pasta nao acusa.
        fun newestFileInFolder(path: String): Long = try {
            if (!path.startsWith("/")) 0L else {
                java.io.File(path).listFiles()
                    ?.asSequence()
                    ?.filter { !it.isDirectory }
                    ?.maxOfOrNull { it.lastModified() / 1000L } ?: 0L
            }
        } catch (_: Exception) {
            0L
        }

        fun folderChangedOnDisk(path: String, cheapOnly: Boolean = false): Boolean {
            // Pastas virtuais (favoritos e lixeira) nao existem no disco: folderMtimeNow()
            // devolvia 0 sempre, entao esta funcao respondia "nao mudou" para sempre e a
            // lixeira ficava ate 5 min (MEDIA_CACHE_TTL_MS) mostrando a lista de antes.
            if (!path.startsWith("/")) return true
            val state = synchronized(mFolderMediaCache) { mFolderMtime[path] to mFolderNewestFile[path] }
            val saved = state.first
            val savedNewest = state.second
            if (saved == null || saved != folderMtimeNow(path)) return true
            if (cheapOnly) return false
            if (savedNewest == null) return false
            val diskNewest = newestFileInFolder(path)
            return diskNewest != savedNewest
        }
        val mFolderMediaCache = object : LinkedHashMap<String, ArrayList<ThumbnailItem>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayList<ThumbnailItem>>?): Boolean {
                val shouldRemove = size > FOLDER_CACHE_MAX_SIZE
                if (shouldRemove) {
                    eldest?.key?.let { mFolderMediaCacheUpdatedAt.remove(it) }
                }
                return shouldRemove
            }
        }

        // Lock dedicado para mutações in-place em mMedia (indexOf/removeAll concorrentes com
        // reatribuições) — usado onde a mesma ArrayList pode ser lida por uma thread enquanto
        // outra a modifica, o que gera ConcurrentModificationException.
        private val mediaLock = Any()

        // Chamado pela Application (App.kt) quando o Android sinaliza pressão de memória
        // (onTrimMemory/onLowMemory). Antes disso não existia NENHUM tratamento desses sinais
        // em todo o app — os caches estáticos acima (mFolderMediaCache podendo guardar até 4
        // pastas inteiras, mMedia guardando a última pasta) nunca eram liberados, nem quando o
        // app ia pra segundo plano com pouca memória disponível. Isso deixa o sistema sem opção
        // além de matar o processo inteiro sem aviso — o que explica fechamentos "aleatórios",
        // sem relação com nenhuma tela específica.
        fun clearMemoryCaches(aggressive: Boolean) {
            if (aggressive) {
                synchronized(mediaLock) {
                    mMedia = ArrayList()
                    mMediaPath = ""
                }
                // O cache de pastas era SEM TETO e nao era liberado aqui: sob pressao de memoria
                // o Android matava o processo (app "fechando sozinho"). Libera tambem ele.
                synchronized(mFolderMediaCache) {
                    mFolderMediaCache.clear()
                    mFolderMediaCacheUpdatedAt.clear()
                    mFolderMtime.clear()
                    mFolderNewestFile.clear()
                }
            }
        }
    }

    // Checagem completa (lista de arquivos e data de cada um) fora da interface. Roda depois que a
    // pasta ja apareceu com o cache; se algo mudou, a grade e' atualizada em seguida.
    private fun verificarPastaEmSegundoPlano() {
        val caminho = mPath
        if (!caminho.startsWith("/")) return
        ensureBackgroundThread {
            val mudou = try { folderChangedOnDisk(caminho) } catch (_: Exception) { false }
            if (mudou && !isDestroyed && !isFinishing && caminho == mPath) {
                mMediaInvalidated = true
                startAsyncTask()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        intent.apply {
            mIsGetImageIntent = getBooleanExtra(GET_IMAGE_INTENT, false)
            mIsGetVideoIntent = getBooleanExtra(GET_VIDEO_INTENT, false)
            mIsGetAnyIntent = getBooleanExtra(GET_ANY_INTENT, false)
            mAllowPickingMultiple = getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
        }

        binding.mediaRefreshLayout.setOnRefreshListener { getMedia(forceRefresh = true) }
        setupSelectAllFab()
        try {
            mPath = savedInstanceState?.getString(DIRECTORY)?.takeIf { it.isNotEmpty() }
                ?: intent.getStringExtra(DIRECTORY) ?: ""
        } catch (e: Exception) {
            showErrorToast(e)
            finish()
            return
        }

        val sharedCacheUpdatedAt = synchronized(mFolderMediaCache) {
            mFolderMediaCacheUpdatedAt[mPath] ?: 0L
        }
        mLastSuccessfulMediaLoadAt = sharedCacheUpdatedAt
        // Mostra o cache na hora mesmo se a pasta mudou (midia nova); o verificarPastaEmSegundoPlano
        // abaixo detecta a mudanca e atualiza atras. Entrar na pasta nao espera a varredura.
        mMediaInvalidated = sharedCacheUpdatedAt == 0L
            || System.currentTimeMillis() - sharedCacheUpdatedAt >= MEDIA_CACHE_TTL_MS

        verificarPastaEmSegundoPlano()
        storeStateVariables()
        setupOptionsMenu()
        refreshMenuItems()
        val scrollHorizontally = config.scrollHorizontally
        val view = if (scrollHorizontally) binding.mediaFastscroller else binding.mediaGrid
        setupEdgeToEdge(
            padTopSystem = listOf(binding.mediaMenu),
            padBottomImeAndSystem = listOf(view),
            moveBottomSystem = listOf(binding.mainTopTabsContainer),
        )

        if (config.changeColourTopBar) {
            val useSurfaceColor = isDynamicTheme() && !isSystemInDarkMode()
            setupSearchMenuScrollListener(
                scrollingView = binding.mediaGrid,
                searchMenu = binding.mediaMenu,
                surfaceColor = useSurfaceColor
            )
        }


        if (mShowAll) {
            registerFileUpdateListener()
        }

        binding.mediaEmptyTextPlaceholder2.setOnClickListener {
            showFilterMediaDialog()
        }

        updateWidgets()
        setupTabs()

        if (!scrollHorizontally) {
            val bottomBarSize = resources.getDimension(R.dimen.bottom_actions_height).toInt()
            val mediumMargin = resources.getDimension(com.goodwy.commons.R.dimen.medium_margin).toInt()
            binding.mediaFastscroller.trackMarginEnd = bottomBarSize
            binding.mediaGrid.setPadding(0, 0, 0, bottomBarSize + mediumMargin) // needed clipToPadding="false"
        }

        if (scrollHorizontally) setupKeyboardListener()
    }

    override fun onStart() {
        super.onStart()
        mTempShowHiddenHandler.removeCallbacksAndMessages(null)
    }

    override fun onResume() {
        super.onResume()
        startLiveWatchers()
        updateMenuColors()
        setupTabsColor()

        if (config.needRestart || mStoredHideTopBarWhenScroll != config.hideTopBarWhenScroll) {
            finish()
            startActivity(intent)
            return
        }

        if (mStoredAnimateGifs != config.animateGifs) {
            getMediaAdapter()?.updateAnimateGifs(config.animateGifs)
        }

        if (mStoredCropThumbnails != config.cropThumbnails) {
            getMediaAdapter()?.updateCropThumbnails(config.cropThumbnails)
        }

        if (mStoredScrollHorizontally != config.scrollHorizontally) {
//            mLoadedInitialPhotos = false
//            binding.mediaGrid.adapter = null
//            getMedia()
            finish()
            startActivity(intent)
            return
        }

        if (mStoredShowFileTypes != config.showThumbnailFileTypes) {
            getMediaAdapter()?.updateShowFileTypes(config.showThumbnailFileTypes)
        }

        if (mStoredTextColor != getProperTextColor()) {
            getMediaAdapter()?.updateTextColor(getProperTextColor())
        }

        val primaryColor = getProperPrimaryColor()
        if (mStoredPrimaryColor != primaryColor) {
            getMediaAdapter()?.updatePrimaryColor()
        }

        if (
            mStoredThumbnailSpacing != config.thumbnailSpacing
            || mStoredRoundedCorners != config.fileRoundedCorners
            || mStoredMarkFavoriteItems != config.markFavoriteItems
        ) {
            binding.mediaGrid.adapter = null
            setupAdapter()
        }

        if (isDynamicTheme() && !isSystemInDarkMode()) {
            binding.mediaGrid.setBackgroundColor(getSurfaceColor())
        }

        refreshMenuItems()

        val accentColor = getProperAccentColor()
        binding.mediaFastscroller.updateColors(accentColor)
        binding.mediaRefreshLayout.isEnabled = config.enablePullToRefresh
        getMediaAdapter()?.apply {
            dateFormat = config.dateFormat
            timeFormat = getTimeFormat()
        }

        binding.loadingIndicator.setIndicatorColor(getProperPrimaryColor())
        binding.mediaEmptyTextPlaceholder.setTextColor(getProperTextColor())
        binding.mediaEmptyTextPlaceholder2.setTextColor(getProperPrimaryColor())
        binding.mediaEmptyTextPlaceholder2.bringToFront()

//        val naviBarHeight =
//            if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) navigationBarHeight
//            else if (navigationBarOnBottom) navigationBarWidth
//            else navigationBarHeight
//        (binding.mainTopTabsContainer.layoutParams as? CoordinatorLayout.LayoutParams)?.bottomMargin =
//            naviBarHeight + resources.getDimension(com.goodwy.commons.R.dimen.small_margin).toInt()

        // do not refresh Random sorted files after opening a fullscreen image and going Back
        val isRandomSorting = config.getFolderSorting(mPath) and SORT_BY_RANDOM != 0
        val wasFullscreen = mWasFullscreenViewOpen
        mWasFullscreenViewOpen = false
        // Pular reload se voltamos de fullscreen com mídia já carregada e ordenação não-aleatória
        // Evita scan completo do MediaStore toda vez que o usuário abre/fecha uma foto
        val skipReload = mMedia.isNotEmpty() && wasFullscreen && !isRandomSorting

        // Itens excluídos de dentro do visualizador fullscreen (ViewPagerActivity) só
        // atualizavam a lista própria dele - esta Activity (a grade da pasta) nunca ficava
        // sabendo, e como skipReload evita um reload completo por design, o item excluído
        // continuava aparecendo aqui como se fosse uma "duplicata" do que já foi pra lixeira.
        if (ViewPagerActivity.pendingRemovedPaths.isNotEmpty()) {
            val removedPaths = ArrayList(ViewPagerActivity.pendingRemovedPaths)
            ViewPagerActivity.pendingRemovedPaths.clear()
            removeMediaImmediately(removedPaths)
        }

        if (ViewPagerActivity.pendingRenamedPaths.isNotEmpty()) {
            val renamedPaths = HashMap(ViewPagerActivity.pendingRenamedPaths)
            ViewPagerActivity.pendingRenamedPaths.clear()
            bulkRenameLocally(renamedPaths)
        }

        if (!skipReload) {
            if (shouldSkipAuthentication()) {
                tryLoadGallery()
            } else {
                handleLockedFolderOpening(mPath) { success ->
                    if (success) {
                        tryLoadGallery()
                    } else {
                        finish()
                    }
                }
            }
        } else {
            // O polling era cancelado no onPause e não era reiniciado ao voltar do
            // visualizador. Reative-o sem refazer a carga da grade.
            checkLastMediaChanged()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && mLivePending) {
            mLiveHandler.removeCallbacks(mLiveRefreshRunnable)
            mLiveHandler.postDelayed(mLiveRefreshRunnable, 120L)
        }
    }

    // ---- Atualizacao instantanea da pasta aberta ----
    // Outro app que mova, apague, edite ou crie midia dispara o MediaStore (ContentObserver) e o
    // sistema de arquivos (FileObserver na pasta). Antes so havia checagem a cada 3 s e que so
    // percebia arquivo NOVO (nao apagar/mover/editar).
    private val mLiveHandler = Handler(android.os.Looper.getMainLooper())
    private var mLiveObserver: android.database.ContentObserver? = null
    private var mFolderWatcher: android.os.FileObserver? = null
    private var mLivePending = false
    private val mLiveRefreshRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            // sem foco: retomado em onWindowFocusChanged
            if (!hasWindowFocus()) return
            if (mIsGettingMedia) {
                // ja carregando: tenta de novo em vez de cancelar e recomecar a cada aviso
                mLiveHandler.postDelayed(this, 400L)
                return
            }
            mLivePending = false
            com.goodwy.gallery.extensions.Right100Diag.add("pasta " + mPath + ": recarregando midias")
            getMedia(forceRefresh = true)
        }
    }

    private fun scheduleLiveRefresh() {
        com.goodwy.gallery.extensions.Right100Diag.add("pasta " + mPath + ": pedido de atualizacao (ja agendado=" + mLivePending + ")")
        // Debounce de verdade: cada aviso reinicia o prazo. O prazo anterior começava
        // a varredura 120 ms após o primeiro aviso da rajada, no meio de renames em lote.
        mLivePending = true
        mLiveHandler.removeCallbacks(mLiveRefreshRunnable)
        mLiveHandler.postDelayed(mLiveRefreshRunnable, 1200L)
    }

    private fun onMediaStoreChanged(uri: android.net.Uri?) {
        if (isFinishing || isDestroyed) return
        // Favoritos e lixeira vem do banco do app, nao do sistema de arquivos.
        if (mPath == FAVORITES || mPath == RECYCLE_BIN) return
        val id = uri?.lastPathSegment?.toLongOrNull()
        if (uri == null || id == null || mShowAll) {
            scheduleLiveRefresh()
            return
        }
        ensureBackgroundThread {
            val folder = try {
                applicationContext.contentResolver.query(
                    uri, arrayOf(android.provider.MediaStore.MediaColumns.DATA), null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { java.io.File(it).parent } else null
                }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                // So esta pasta importa (ou item ja apagado, sem pasta conhecida).
                if (folder == null || folder.trimEnd('/') == mPath.trimEnd('/')) scheduleLiveRefresh()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun startLiveWatchers() {
        stopLiveWatchers()
        val observer = object : android.database.ContentObserver(mLiveHandler) {
            override fun onChange(selfChange: Boolean) {
                onMediaStoreChanged(null)
            }

            override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                onMediaStoreChanged(uri)
            }
        }
        try {
            contentResolver.registerContentObserver(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
            contentResolver.registerContentObserver(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
            mLiveObserver = observer
        } catch (_: Exception) {
        }

        if (mPath.startsWith("/") && mPath != FAVORITES && mPath != RECYCLE_BIN && java.io.File(mPath).isDirectory) {
            try {
                val mask = android.os.FileObserver.CREATE or android.os.FileObserver.DELETE or
                    android.os.FileObserver.MOVED_FROM or android.os.FileObserver.MOVED_TO or
                    android.os.FileObserver.CLOSE_WRITE or android.os.FileObserver.DELETE_SELF or
                    android.os.FileObserver.MOVE_SELF
                val watcher = object : android.os.FileObserver(mPath, mask) {
                    override fun onEvent(event: Int, name: String?) {
                        // ignora "vigia removida"/"fila cheia": so mudancas de verdade
                        if ((event and mask) == 0) return
                        mLiveHandler.post { scheduleLiveRefresh() }
                    }
                }
                watcher.startWatching()
                mFolderWatcher = watcher
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopLiveWatchers() {
        mLiveObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        mLiveObserver = null
        try {
            mFolderWatcher?.stopWatching()
        } catch (_: Throwable) {
        }
        mFolderWatcher = null
        mLiveHandler.removeCallbacks(mLiveRefreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        stopLiveWatchers()
        mIsGettingMedia = false
        binding.mediaRefreshLayout.isRefreshing = false
        storeStateVariables()
        mLastMediaHandler.removeCallbacksAndMessages(null)

        if (!mMedia.isEmpty()) {
            mCurrAsyncTask?.stopFetching()
        }
    }

    override fun onStop() {
        super.onStop()

        if (config.temporarilyShowHidden || config.tempSkipDeleteConfirmation) {
            mTempShowHiddenHandler.postDelayed({
                config.temporarilyShowHidden = false
                config.tempSkipDeleteConfirmation = false
                config.tempSkipRecycleBin = false
            }, SHOW_TEMP_HIDDEN_DURATION)
        } else {
            mTempShowHiddenHandler.removeCallbacksAndMessages(null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(DIRECTORY, mPath)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (config.showAll && !isChangingConfigurations) {
            config.temporarilyShowHidden = false
            config.tempSkipDeleteConfirmation = false
            config.tempSkipRecycleBin = false
            unregisterFileUpdateListener()
            GalleryDatabase.destroyInstance()
        }

        mTempShowHiddenHandler.removeCallbacksAndMessages(null)
    }

    override fun onBackPressedCompat(): Boolean {
        return if (binding.mediaMenu.isSearchOpen) {
            binding.mediaMenu.closeSearch()
            true
        } else {
            if (config.showAll) {
                appLockManager.lock()
            }
            false
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, resultData: Intent?) {
        if (requestCode == REQUEST_EDIT_IMAGE) {
            if (resultCode == RESULT_OK && resultData != null) {
                GetMediaAsynctask.invalidateDurationsCache()
                synchronized(mediaLock) { mMedia.clear() }
                // Mesmo motivo do delete (ver deleteFilteredFiles): sem invalidar o cache da
                // pasta aqui também, voltar/recarregar essa pasta depois de editar uma imagem
                // podia mostrar a versão antiga (de antes da edição) vinda do cache, até uma
                // recarga posterior corrigir sozinha.
                synchronized(mFolderMediaCache) {
                    mFolderMediaCache.remove(mPath)
                    mFolderMediaCacheUpdatedAt.remove(mPath)
                    mFolderMtime.remove(mPath)
                }
                refreshItems()
            }
        } else if (requestCode == REQUEST_CODE_SPEECH_INPUT && resultCode == RESULT_OK) {
            if (resultData != null) {
                val res: ArrayList<String> =
                    resultData.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS) as ArrayList<String>

                val speechToText =  Objects.requireNonNull(res)[0]
                if (speechToText.isNotEmpty()) {
                    binding.mediaMenu.setText(speechToText)
                }
            }
        }
        super.onActivityResult(requestCode, resultCode, resultData)
    }

    private fun refreshMenuItems() {
        val isDefaultFolder = !config.defaultFolder.isEmpty()
            && File(config.defaultFolder).compareTo(File(mPath)) == 0

        binding.mediaMenu.requireToolbar().menu.apply {
            if (isNewApp()) {
                val showAsAction = if (config.hideIconsInMenu) {
                    MenuItem.SHOW_AS_ACTION_NEVER
                } else {
                    MenuItem.SHOW_AS_ACTION_IF_ROOM
                }
                findItem(R.id.sort).setShowAsAction(showAsAction)
                findItem(R.id.toggle_filename).setShowAsAction(showAsAction)
                findItem(R.id.filter).setShowAsAction(showAsAction)
                findItem(R.id.open_camera).setShowAsAction(showAsAction)
            }
            findItem(R.id.search).isVisible = !config.showSearchBar
            findItem(R.id.group).isVisible = !config.scrollHorizontally

            findItem(R.id.empty_recycle_bin).isVisible = mPath == RECYCLE_BIN
            findItem(R.id.empty_disable_recycle_bin).isVisible = mPath == RECYCLE_BIN
            findItem(R.id.restore_all_files).isVisible = mPath == RECYCLE_BIN

            findItem(R.id.folder_view).isVisible = mShowAll
            findItem(R.id.open_camera).isVisible = mShowAll
            findItem(R.id.about).isVisible = mShowAll
            findItem(R.id.create_new_folder).isVisible =
                !mShowAll && mPath != RECYCLE_BIN && mPath != FAVORITES
            findItem(R.id.open_recycle_bin).isVisible = config.useRecycleBin && mPath != RECYCLE_BIN

            findItem(R.id.temporarily_show_hidden).isVisible = !config.shouldShowHidden
            findItem(R.id.stop_showing_hidden).isVisible =
                (!isRPlus() || isExternalStorageManager()) && config.temporarilyShowHidden

            findItem(R.id.set_as_default_folder).isVisible = !isDefaultFolder && !mShowAll
            findItem(R.id.unset_as_default_folder).isVisible = isDefaultFolder

            val viewType = config.getFolderViewType(if (mShowAll) SHOW_ALL else mPath)
            findItem(R.id.column_count).isVisible = viewType == VIEW_TYPE_GRID
            findItem(R.id.toggle_filename).isVisible = viewType == VIEW_TYPE_GRID
        }
    }

    private fun setupOptionsMenu() {
        binding.mediaMenu.requireToolbar().inflateMenu(R.menu.menu_media)
        if (!mShowAll) {
            binding.mediaMenu.requireToolbar().navigationIcon =
                resources.getColoredDrawableWithColor(this, com.goodwy.commons.R.drawable.ic_chevron_left_vector, Color.WHITE)
            binding.mediaMenu.requireToolbar().setNavigationOnClickListener {
                super.onBackPressed()
            }
        }

        if (baseConfig.useSpeechToText) {
            isSpeechToTextAvailable = isSpeechToTextAvailable()
            binding.mediaMenu.showSpeechToText = isSpeechToTextAvailable
        }

//        binding.mediaMenu.toggleHideOnScroll(!config.scrollHorizontally && config.hideTopBarWhenScroll)
        // Top bar scroll
        val params = binding.mediaMenu.layoutParams as AppBarLayout.LayoutParams
        params.scrollFlags = if (!config.scrollHorizontally && config.hideTopBarWhenScroll) {
            AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS
        } else 0
        binding.mediaMenu.layoutParams = params
        binding.mediaMenu.setupMenu()

        binding.mediaMenu.onSpeechToTextClickListener = {
            speechToText()
        }

        binding.mediaMenu.onSearchTextChangedListener = { text ->
            mLastSearchedText = text
            val generation = ++mSearchGeneration

            mSearchHandler.removeCallbacksAndMessages(null)
            mSearchHandler.postDelayed({
                searchQueryChanged(text, generation)
            }, 180L)

            binding.mediaRefreshLayout.isEnabled =
                text.isEmpty() && config.enablePullToRefresh
            // clearSearch() removido: apagava o texto digitado a cada letra
        }

        binding.mediaMenu.requireToolbar().setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.search -> launchSearchActivity()
                R.id.folder_view -> switchToFolderView()
                R.id.sort -> showSortingDialog()
                R.id.filter -> showFilterMediaDialog()
                R.id.empty_recycle_bin -> emptyRecycleBin()
                R.id.empty_disable_recycle_bin -> emptyAndDisableRecycleBin()
                R.id.restore_all_files -> restoreAllFiles()
                R.id.toggle_filename -> toggleFilenameVisibility()
                R.id.open_camera -> launchCamera()
                R.id.change_view_type -> changeViewType()
                R.id.group -> showGroupByDialog()
                R.id.create_new_folder -> createNewFolder()
                R.id.open_recycle_bin -> openRecycleBin()
                R.id.temporarily_show_hidden -> tryToggleTemporarilyShowHidden()
                R.id.stop_showing_hidden -> tryToggleTemporarilyShowHidden()
                R.id.column_count -> changeColumnCount()
                R.id.set_as_default_folder -> setAsDefaultFolder()
                R.id.unset_as_default_folder -> unsetAsDefaultFolder()
                R.id.slideshow -> startSlideshow()
                R.id.settings -> launchSettings()
                R.id.about -> launchAbout()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    private fun launchSearchActivity() {
        hideKeyboard()
        Intent(this, SearchActivity::class.java).apply {
            startActivity(this)
        }
    }

    private fun startSlideshow() {
        if (mMedia.isNotEmpty()) {
            hideKeyboard()
            val mediums = ArrayList((getMediaAdapter()?.media ?: mMedia).filterIsInstance<Medium>())
            val item = mediums.firstOrNull() ?: return
            ViewPagerActivity.pendingMediums = mediums
            Intent(this, ViewPagerActivity::class.java).apply {
                putExtra(SKIP_AUTHENTICATION, shouldSkipAuthentication())
                putExtra(DIRECTORY, mPath)
                putExtra(PATH, item.path)
                putExtra("pos", 0)
                putExtra(SHOW_ALL, mShowAll)
                putExtra(SLIDESHOW_START_ON_ENTER, true)
                startActivity(this)
            }
        }
    }

    private fun updateMenuColors() {
        val useSurfaceColor = isDynamicTheme() && !isSystemInDarkMode()
        val backgroundColor = if (useSurfaceColor) getSurfaceColor() else getProperBackgroundColor()
        val statusBarColor = if (config.changeColourTopBar) getRequiredStatusBarColor(useSurfaceColor) else backgroundColor
        val scrollingViewOffset = scrollingView?.computeVerticalScrollOffset() ?: 0
        binding.mediaMenu.updateColors(statusBarColor, scrollingViewOffset)
    }

    private fun storeStateVariables() {
        mStoredTextColor = getProperTextColor()
        mStoredPrimaryColor = getProperPrimaryColor()
        config.apply {
            mStoredAnimateGifs = animateGifs
            mStoredCropThumbnails = cropThumbnails
            mStoredScrollHorizontally = scrollHorizontally
            mStoredShowFileTypes = showThumbnailFileTypes
            mStoredMarkFavoriteItems = markFavoriteItems
            mStoredThumbnailSpacing = thumbnailSpacing
            mStoredRoundedCorners = fileRoundedCorners
            mShowAll = showAll && mPath != RECYCLE_BIN
            mStoredHideTopBarWhenScroll = hideTopBarWhenScroll
            needRestart = false
        }
    }

    private fun searchQueryChanged(text: String, generation: Long = mSearchGeneration) {
        ensureBackgroundThread {
            try {
                val currentMedia =
                    synchronized(mediaLock) { mMedia.clone() as ArrayList<ThumbnailItem> }

                val filtered = currentMedia
                    .filter { it is Medium && it.name.contains(text, true) } as ArrayList
                filtered.sortBy { it is Medium && !it.name.startsWith(text, true) }
                val grouped = MediaFetcher(applicationContext).groupMedia(
                    media = filtered as ArrayList<Medium>, path = mPath
                )
                runOnUiThread {
                    if (generation != mSearchGeneration || text != mLastSearchedText) {
                        return@runOnUiThread
                    }

                    if (grouped.isEmpty() && mLoadedInitialPhotos) {
                        binding.mediaEmptyTextPlaceholder.text =
                            getString(com.goodwy.commons.R.string.no_items_found)
                        binding.mediaEmptyTextPlaceholder.beVisible()
                        binding.mediaFastscroller.beGone()
                    } else {
                        binding.mediaEmptyTextPlaceholder.beGone()
                        binding.mediaFastscroller.beVisible()
                    }

                    handleGridSpacing(grouped)
                    getMediaAdapter()?.updateMedia(grouped)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun tryLoadGallery() {
        requestMediaPermissions {
            val dirName = when (mPath) {
                FAVORITES -> getString(com.goodwy.commons.R.string.favorites)
                RECYCLE_BIN -> getString(com.goodwy.commons.R.string.recycle_bin)
                config.OTGPath -> getString(com.goodwy.commons.R.string.usb)
                else -> getHumanizedFilename(mPath)
            }

            val searchHint = if (mShowAll) {
                getString(com.goodwy.commons.R.string.search_files)
            } else {
                getString(com.goodwy.commons.R.string.search_in_placeholder, dirName)
            }

            binding.mediaMenu.updateHintText(searchHint)
//            if (!mShowAll) {
//                binding.mediaMenu.toggleForceArrowBackIcon(true)
//                binding.mediaMenu.onNavigateBackClickListener = {
//                    performDefaultBack()
//                }
//            }

            if (mShowLoadingIndicator) {
                binding.loadingIndicator.show()
                mShowLoadingIndicator = false
            }

            binding.mediaMenu.updateTitle(if (mShowAll) resources.getString(com.goodwy.strings.R.string.library) else {
                val dirSize = intent.getLongExtra(DIR_SIZE, 0L)
                if (config.showFolderSize && dirSize > 0) "$dirName · ${dirSize.formatSize()}"
                else dirName
            })
            binding.mediaMenu.searchBeVisibleIf(config.showSearchBar)
            getMedia()
            setupLayoutManager()
        }
    }

    private fun getMediaAdapter() = binding.mediaGrid.adapter as? MediaAdapter

    // Video que chega com duracao 0 (mp4 sem audio, arquivo recem-copiado) e lido do proprio
    // arquivo aqui, em segundo plano, DEPOIS que a grade ja apareceu. Nada de travar a pasta:
    // o scan continua usando apenas MediaStore e banco. O valor achado volta para a grade,
    // para o cache e para o banco, entao a proxima abertura ja mostra certo.
    private var duracaoEmAndamento = false

    private fun preencherDuracoesFaltantes() {
        if (duracaoEmAndamento) return
        val videos = mMedia.filterIsInstance<Medium>()
            .filter {
                it.isVideo() && it.videoDuration <= 0 &&
                    !com.goodwy.gallery.helpers.DuracaoVideos.jaTentou(it.path)
            }
        if (videos.isEmpty()) return
        duracaoEmAndamento = true
        Thread({
            var mudou = 0
            videos.forEach { medium ->
                val segundos = com.goodwy.gallery.helpers.DuracaoVideos.duracaoReal(
                    applicationContext, medium.path, medium.mediaStoreId
                )
                if (segundos > 0) {
                    medium.videoDuration = segundos
                    mudou++
                    try {
                        com.goodwy.gallery.databases.GalleryDatabase.getInstance(applicationContext)
                            .MediumDao().updateVideoDuration(medium.path, segundos)
                    } catch (_: Exception) {
                    }
                }
            }
            runOnUiThread {
                duracaoEmAndamento = false
                if (mudou == 0 || isFinishing || isDestroyed) return@runOnUiThread
                val adapter = binding.mediaGrid.adapter as? MediaAdapter ?: return@runOnUiThread
                // Aqui havia notifyDataSetChanged(), disparado so' porque a duracao de
                // alguns videos ficou pronta. Ele reconstruia TODAS as celulas visiveis -
                // foto e video - e cada uma voltava ao placeholder e pedia o bitmap de
                // novo. updateVideoDuration troca apenas o texto "00:32" daquela celula.
                // Observacao: setupAdapter() chama este metodo ANTES de criar o adapter, e
                // o runOnUiThread chegava depois - o rebind caia na grade recem-montada.
                videos.forEach { m ->
                    if (m.videoDuration > 0) adapter.updateVideoDuration(m.path, m.videoDuration)
                }
            }
        }, "Right100-Duracao").apply { isDaemon = true }.start()
    }

    // Fim de carga: so' mexe na interface se a activity continua viva. Antes eram tres
    // runOnUiThread identicos acessando binding direto (troca de tela no meio do scan).
    private fun finalizarCarregamento() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            setupAdapter()
            binding.loadingIndicator.hide()
            binding.mediaRefreshLayout.isRefreshing = false
        }
    }

    private fun setupAdapter() {
        if (!mShowAll && isDirEmpty()) {
            return
        }

        preencherDuracoesFaltantes()

        val currAdapter = binding.mediaGrid.adapter
        mGradeMontada = true
        if (currAdapter == null) {
            initZoomListener()
            setupGlideScrollPause()
            // Um cache pequeno reduz reinflações sem manter dezenas de imagens e referências
            // de Glide fora da tela. Valores altos aumentam muito a memória em grades grandes.
            // Poucas views fora da viewport reduzem pressão de memória; a reutilização
            // de bitmaps é responsabilidade do cache do Glide, não de dezenas de views.
            binding.mediaGrid.setItemViewCacheSize(2)
            MediaAdapter(
                activity = this,
                media = mMedia.clone() as ArrayList<ThumbnailItem>,
                listener = this,
                isAGetIntent = mIsGetImageIntent || mIsGetVideoIntent || mIsGetAnyIntent,
                allowMultiplePicks = mAllowPickingMultiple,
                path = mPath,
                recyclerView = binding.mediaGrid,
                swipeRefreshLayout = binding.mediaRefreshLayout
            ) {
                if (it is Medium && !isFinishing) {
                    itemClicked(it.path)
                }
            }.apply {
                setupZoomListener(mZoomListener)
                    binding.mediaGrid.adapter = this
                    binding.mediaGrid.itemAnimator = null
                    binding.mediaGrid.setHasFixedSize(true)
                    binding.mediaGrid.postDelayed({ setVisibleMediaGifAnimations(true) }, 250)
            }

            setupLayoutManager()
            handleGridSpacing()
        } else if (mLastSearchedText.isEmpty()) {
            (currAdapter as MediaAdapter).updateMedia(mMedia)
            handleGridSpacing()
        } else {
            searchQueryChanged(mLastSearchedText)
        }

        setupScrollDirection()
        if (config.hideGroupingBarWhenScroll && !config.hideGroupingBar && !mTabsHideListenerAdded) {
            mTabsHideListenerAdded = true
            setupTabsHide()
        }
    }

    private fun setupScrollDirection() {
        val viewType = config.getFolderViewType(if (mShowAll) SHOW_ALL else mPath)
        val scrollHorizontally = config.scrollHorizontally && viewType == VIEW_TYPE_GRID
        binding.mediaFastscroller.setScrollVertically(!scrollHorizontally)
    }

    // Antes esse pause/resume do Glide durante o scroll só existia dentro de setupTabsHide(),
    // que só roda se config.hideGroupingBarWhenScroll estiver ativo — duas configurações sem
    // relação nenhuma estavam amarradas juntas. A maioria dos usuários não tinha ESSA otimização
    // de scroll nenhuma. Agora roda sempre, independente dessa configuração.
    private fun setupGlideScrollPause() {
        binding.mediaGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                // Não pause os requests do Glide durante o scroll. Pausar todos os requests
                // fazia as células recicladas perderem a imagem e precisarem recarregar ao
                // voltar para cima. O custo pesado aqui são as animações GIF, então controle
                // somente os drawables animados e mantenha thumbnails estáticas em cache.
                setVisibleMediaGifAnimations(newState == RecyclerView.SCROLL_STATE_IDLE)
            }
        })
    }

    private fun setVisibleMediaGifAnimations(allowAnimating: Boolean) {
        binding.mediaGrid.children.forEach { child ->
            val thumbnail = child.findViewById<ImageView>(R.id.medium_thumbnail) ?: return@forEach
            val drawable = thumbnail.drawable as? Animatable ?: return@forEach
            try {
                if (allowAnimating) {
                    if (!drawable.isRunning) drawable.start()
                } else if (drawable.isRunning) {
                    drawable.stop()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun setupTabsHide() {
        val tabsContainer = binding.mainTopTabsContainer
        val duration: Long = 400
        binding.mediaGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            private var lastY = 0
            private val SCROLL_THRESHOLD = 10 // Minimal movement for reaction

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                super.onScrolled(recyclerView, dx, dy)

                // Ignore minor movements
                if (abs(dy) < SCROLL_THRESHOLD) return

                val layoutManager = recyclerView.layoutManager as LinearLayoutManager
                val firstVisibleItemPosition = layoutManager.findFirstVisibleItemPosition()
                val firstVisibleItem = layoutManager.findViewByPosition(firstVisibleItemPosition)

                // Checking whether we are at the top of the list
                val isAtTop = firstVisibleItemPosition == 0 &&
                    firstVisibleItem != null &&
                    firstVisibleItem.top >= 0 // The first element is fully visible and not shifted upwards.

                // If at the very top — always show
                if (isAtTop) {
                    if (tabsContainer.visibility != View.VISIBLE) {
                        tabsContainer.visibility = View.VISIBLE
                        tabsContainer.alpha = 0f
                        tabsContainer.translationY = tabsContainer.height.toFloat()
                        tabsContainer.animate()
                            .translationY(0f)
                            .alpha(1f)
                            .setDuration(duration)
                            .start()
                    }
                    return // We do not apply other rules if at the top
                }

                // If not at the top, process the scroll
                val isScrollingDown = dy > 0
                val isScrollingUp = dy < 0

                if (isScrollingDown) {
                    if (tabsContainer.isVisible) {
                        tabsContainer.animate()
                            .translationY(tabsContainer.height.toFloat())
                            .alpha(0f)
                            .setDuration(duration)
                            .withEndAction { tabsContainer.visibility = View.GONE }
                            .start()
                    }
                } else if (isScrollingUp) {
                    if (tabsContainer.isGone) {
                        tabsContainer.visibility = View.VISIBLE
                        tabsContainer.alpha = 0f
                        tabsContainer.translationY = tabsContainer.height.toFloat()
                        tabsContainer.animate()
                            .translationY(0f)
                            .alpha(1f)
                            .setDuration(duration)
                            .start()
                    }
                }

                lastY = dy
            }
        })
    }

    private fun checkLastMediaChanged() {
        if (isDestroyed || config.getFolderSorting(mPath) and SORT_BY_RANDOM != 0) {
            return
        }

        mLastMediaHandler.removeCallbacksAndMessages(null)
        mLastMediaHandler.postDelayed({
            ensureBackgroundThread {
                val mediaId = getLatestMediaId()
                val mediaDateId = getLatestMediaByDateId()
                val changed = mLatestMediaId != mediaId || mLatestMediaDateId != mediaDateId
                App.logGesture("checkLastMediaChanged path=%s prevId=%d newId=%d prevDateId=%d newDateId=%d changed=%b".format(mPath, mLatestMediaId, mediaId, mLatestMediaDateId, mediaDateId, changed))
                if (changed) {
                    mLatestMediaId = mediaId
                    mLatestMediaDateId = mediaDateId
                    runOnUiThread {
                        getMedia(forceRefresh = true)
                    }
                } else {
                    checkLastMediaChanged()
                }
            }
        }, LAST_MEDIA_CHECK_PERIOD)
    }

    private fun showSortingDialog() {
        ChangeSortingDialog(this, isDirectorySorting = false, showFolderCheckbox = true, path = mPath) {
            mLoadedInitialPhotos = false
            binding.mediaGrid.adapter = null
            getMedia()
        }
    }

    private fun showFilterMediaDialog() {
        FilterMediaDialog(this) {
            mLoadedInitialPhotos = false
            binding.mediaRefreshLayout.isRefreshing = true
            binding.mediaGrid.adapter = null
            getMedia()
        }
    }

    private fun emptyRecycleBin() {
        showRecycleBinEmptyingDialog {
            val quantos = contarItensNaTela()
            limparLixeiraNaTelaAgora()
            // Aviso com a contagem na hora: antes saia um texto fixo ("lixeira esvaziada")
            // sem numero, e so depois que o disco terminasse.
            avisarLixeiraEsvaziada(quantos)
            // Marca ANTES de fechar: a lista de pastas consome isso ao voltar e tira a lixeira
            // da tela na hora, sem varredura e sem consultar o banco.
            com.goodwy.gallery.helpers.LixeiraEsvaziada.marcar()
            // Sai da lixeira agora. Antes isso dependia do callback de emptyTheRecycleBin(), que
            // nao era chamado quando a limpeza do disco lancava excecao - a tela ficava aberta.
            finish()
            emptyTheRecycleBinSemAviso()
        }
    }

    private fun emptyAndDisableRecycleBin() {
        showRecycleBinEmptyingDialog {
            val quantos = contarItensNaTela()
            limparLixeiraNaTelaAgora()
            avisarLixeiraEsvaziada(quantos)
            com.goodwy.gallery.helpers.LixeiraEsvaziada.marcar()
            finish()
            emptyAndDisableTheRecycleBin { }
        }
    }

    private fun contarItensNaTela(): Int =
        synchronized(mediaLock) { mMedia.count { it is Medium } }

    private fun avisarLixeiraEsvaziada(quantos: Int) {
        if (quantos <= 0) return
        com.goodwy.gallery.extensions.Right100Toast.mostrar(
            applicationContext,
            resources.getQuantityString(R.plurals.acao_lixeira_esvaziada_qtd, quantos, quantos)
        )
    }

    private fun limparLixeiraNaTelaAgora() {
        val paths = synchronized(mediaLock) {
            mMedia.filterIsInstance<Medium>().map { it.path }
        }
        if (paths.isEmpty()) return
        com.goodwy.gallery.extensions.Right100Diag.add("lixeira: esvaziando, " + paths.size + " item(ns) fora da tela")
        removeMediaImmediately(paths)
    }

    private fun restoreAllFiles() {
        val paths = mMedia.filter { it is Medium }.map { (it as Medium).path } as ArrayList<String>
        showRestoreConfirmationDialog(paths.size) {
            restoreRecycleBinPaths(paths) { success ->
                if (success) {
                    ensureBackgroundThread {
                        directoryDB.deleteDirPath(RECYCLE_BIN)
                    }
                    finish()
                } else {
                    refreshItems()
                }
            }
        }
    }

    private fun toggleFilenameVisibility() {
        config.displayFileNames = !config.displayFileNames
        getMediaAdapter()?.updateDisplayFilenames(config.displayFileNames)
    }

    private fun switchToFolderView() {
        hideKeyboard()
        config.showAll = false
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun changeViewType() {
        ChangeViewTypeDialog(this, false, mPath) {
            refreshMenuItems()
            setupLayoutManager()
            binding.mediaGrid.adapter = null
            setupAdapter()
        }
    }

    private fun showGroupByDialog() {
        ChangeGroupingDialog(this, mPath) {
            mLoadedInitialPhotos = false
            binding.mediaGrid.adapter = null
            getMedia()
            setupTabs()
        }
    }

    private fun deleteDirectoryIfEmpty() {
        if (config.deleteEmptyFolders) {
            val fileDirItem = FileDirItem(mPath, mPath.getFilenameFromPath(), true)
            if (!fileDirItem.isDownloadsFolder() && fileDirItem.isDirectory) {
                ensureBackgroundThread {
                    if (fileDirItem.getProperFileCount(this, true) == 0) {
                        tryDeleteFileDirItem(fileDirItem, allowDeleteFolder = true, deleteFromDatabase = true)
                    }
                }
            }
        }
    }

    private fun getMedia(forceRefresh: Boolean = false) {
        if (mIsGettingMedia) {
            if (!forceRefresh) return

            mCurrAsyncTask?.stopFetching()
            mCurrAsyncTask = null
            mIsGettingMedia = false
            binding.loadingIndicator.hide()
            binding.mediaRefreshLayout.isRefreshing = false
        }

        if (forceRefresh) {
            mMediaInvalidated = true
        }

        // A LIXEIRA NAO USA CACHE (nem memoria, nem snapshot, nem Room).
        // RECYCLE_BIN e' uma pasta VIRTUAL: folderChangedOnDisk() nao consegue ver mudanca
        // nela, entao qualquer lista guardada era considerada "fresca" para sempre. Entrar na
        // lixeira reusava a lista antiga (ou vazia) e nunca revarria - a contagem ficava
        // congelada e midia nova nao aparecia. O diagnostico provou que banco e disco estavam
        // certos (banco=4 disco=4); o erro era esta camada. Aqui a lixeira vai sempre ao
        // disco, que e' a fonte da verdade (MediaFetcher.arquivosDaLixeira).
        if (mPath == RECYCLE_BIN) {
            synchronized(mFolderMediaCache) {
                mFolderMediaCache.remove(RECYCLE_BIN)
                mFolderMediaCacheUpdatedAt.remove(RECYCLE_BIN)
                mFolderMtime.remove(RECYCLE_BIN)
                mFolderNewestFile.remove(RECYCLE_BIN)
            }
            mIsGettingMedia = false
            mMediaInvalidated = false
            com.goodwy.gallery.extensions.Right100Diag.add("lixeira: cache ignorado, varrendo o disco")
            startAsyncTask()
            mLoadedInitialPhotos = true
            return
        }

        val now = System.currentTimeMillis()
        // O teste de tempo saiu desta condicao: ele derrubava uma lista que estava na
        // memoria so porque o relogio andou. Agora vale enquanto o conteudo da pasta
        // nao mudar no disco.
        val hasFreshCurrentMedia = mMediaPath == mPath
            && !mMediaInvalidated
            && !folderChangedOnDisk(mPath, true)
        if (hasFreshCurrentMedia) {
            // A lista e os requests do Glide já estão vivos; não reinicie o scanner
            // só porque a Activity voltou do visualizador ou foi recriada.
            mIsGettingMedia = false
            finalizarCarregamento()
            return
        }

        // Primeiro consulte o cache em memória. A versão anterior lia e agrupava o
        // JSON persistente antes do LRU, então A -> B -> A ainda fazia I/O e trabalho
        // de agrupamento em toda entrada, mesmo com a lista já pronta.
        val folderCacheState = synchronized(mFolderMediaCache) {
            val cached = mFolderMediaCache[mPath]?.let { ArrayList(it) }
            val updatedAt = mFolderMediaCacheUpdatedAt[mPath] ?: 0L
            cached to updatedAt
        }
        val folderCached = folderCacheState.first
        // Sem prazo de validade: a lista vale enquanto o conteudo da pasta nao mudar. Antes o
        // MEDIA_CACHE_TTL_MS (5 min) derrubava o cache so porque o tempo passou e disparava uma
        // revarredura da pasta inteira sem nada ter mudado.
        val folderCacheFresh = folderCacheState.second > 0L && !folderChangedOnDisk(mPath, true)
        if (!forceRefresh && folderCached != null && folderCacheFresh) {
            com.goodwy.gallery.extensions.Right100Diag.add("pasta " + mPath + ": mostrando cache em memoria n=" + folderCached.size + " fresco=" + folderCacheFresh)
            val ordenadaCache = ordenarListaDaPasta(folderCached)
            synchronized(mediaLock) {
                mMedia = ordenadaCache
                mMediaPath = mPath
            }
            mMediaInvalidated = !folderCacheFresh
            finalizarCarregamento()
            mIsGettingMedia = false
            if (!folderCacheFresh) {
                binding.mediaGrid.post { if (!isDestroyed && mPath == mMediaPath) startAsyncTask() }
            } else {
                checkLastMediaChanged()
            }
            mLoadedInitialPhotos = true
            return
        }

        // O snapshot pode ter milhares de itens. Ler JSON e agrupar no thread da UI
        // era exatamente a pausa de 2–3 s percebida ao entrar na pasta. Faça a leitura
        // fora da UI e pinte o resultado assim que voltar, sem bloquear toques/frames.
        if (!forceRefresh) {
            mIsGettingMedia = true
            val requestedPath = mPath
            ensureBackgroundThread {
                val persisted = try {
                    applicationContext.getPersistedMediaSnapshot(
                        requestedPath,
                        mIsGetVideoIntent && !mIsGetImageIntent,
                        mIsGetImageIntent && !mIsGetVideoIntent
                    )
                } catch (_: Exception) {
                    null
                }

                // A assinatura percorre os arquivos da pasta. Faça isso no background,
                // nunca na thread da interface.
                val persistedIsFresh = try {
                    applicationContext.isPersistedMediaSnapshotFresh(requestedPath)
                } catch (_: Exception) {
                    false
                }

                runOnUiThread {
                    if (isDestroyed || isFinishing || requestedPath != mPath) return@runOnUiThread
                    if (
                        persisted != null &&
                        persisted.isNotEmpty() &&
                        persistedIsFresh
                    ) {
                        val ordenadaPersistida = ordenarListaDaPasta(persisted)
                        synchronized(mediaLock) {
                            mMedia = ordenadaPersistida
                            mMediaPath = requestedPath
                        }
                        synchronized(mFolderMediaCache) {
                            mFolderMediaCache[requestedPath] = ArrayList(ordenadaPersistida)
                            mFolderMediaCacheUpdatedAt[requestedPath] = System.currentTimeMillis()
                            mFolderMtime[requestedPath] = folderMtimeNow(requestedPath)
                        mFolderNewestFile[requestedPath] = newestFileInFolder(requestedPath)}
                        // Falso: snapshot fresco E' a pasta (assinatura igual a do disco).
                        // Com true aqui a proxima getMedia() considerava a lista invalida
                        // e varria a pasta inteira de novo, sem nada ter mudado.
                        mMediaInvalidated = false
                        mLastSuccessfulMediaLoadAt = System.currentTimeMillis()
                        // A grade com snapshot é exibida imediatamente - nada bloqueia
                        // a pintura aqui. mLatestMediaId/mLatestMediaDateId (usados só
                        // pela checagem leve abaixo) são calculados DEPOIS, num
                        // background separado, sem atrasar essa pintura em nada; uma
                        // tentativa anterior de calculá-los antes de setupAdapter()
                        // fez toda abertura de pasta esperar duas consultas extras.
                        setupAdapter()
                        binding.loadingIndicator.hide()
                        binding.mediaRefreshLayout.isRefreshing = false
                        mIsGettingMedia = false
                        binding.mediaGrid.post {
                            if (isDestroyed || isFinishing || mPath != mMediaPath) return@post
                            // Snapshot pode estar incompleto/desatualizado: completa a
                            // lista com scan em background, sem spinner. Sem isso,
                            // mIsGettingMedia ficava true para sempre e bloqueava
                            // toda recarga (lista pela metade + pull-to-refresh morto).
                            startAsyncTask()
                            ensureBackgroundThread {
                                // mLatestMediaId/mLatestMediaDateId só eram calculados
                                // dentro de gotMedia() (depois de uma varredura de
                                // verdade) - nunca aqui. Como o padrão é 0L,
                                // checkLastMediaChanged() sempre via "mudou" na
                                // primeira checagem após reabrir o processo, forçando
                                // uma revarredura completa mesmo sem nada ter mudado.
                                val freshId = try { getLatestMediaId() } catch (_: Exception) { 0L }
                                val freshDateId = try { getLatestMediaByDateId() } catch (_: Exception) { 0L }
                                if (mLatestMediaId == 0L && mLatestMediaDateId == 0L) {
                                    mLatestMediaId = freshId
                                    mLatestMediaDateId = freshDateId
                                }
                                App.logGesture("snapshot restore path=%s items=%d latestMediaId=%d latestMediaDateId=%d".format(requestedPath, persisted.size, freshId, freshDateId))
                                runOnUiThread {
                                    if (!isDestroyed && !isFinishing && mPath == mMediaPath) checkLastMediaChanged()
                                }
                            }
                        }
                    } else {
                        loadMediaFromDatabaseAndScan(requestedPath)
                    }
                }
            }
            mLoadedInitialPhotos = true
            return
        }

        mIsGettingMedia = true

        // mMedia é companion object e persiste enquanto o processo continua vivo. Mostre
        // a grade imediatamente e revalide somente depois que a primeira pintura terminar;
        // consultar Room e iniciar o scanner antes disso competia com o Glide durante a entrada.
        if (
            !forceRefresh &&
            mMedia.isNotEmpty() &&
            mMediaPath == mPath &&
            !folderChangedOnDisk(mPath, true)
        ) {
            mIsGettingMedia = false
            finalizarCarregamento()
            checkLastMediaChanged()
            mLoadedInitialPhotos = true
            return
        }

        // Primeira visita: banco de dados → primeira pintura → scan assíncrono
        loadMediaFromDatabaseAndScan(mPath)
        mLoadedInitialPhotos = true
    }

    private fun loadMediaFromDatabaseAndScan(requestedPath: String) {
        if (requestedPath.startsWith("/")) {
            // Pasta real: se o banco ja tem a pasta, mostra essa lista na hora (com duracoes e
            // miniaturas ja calculadas). Se a pasta nunca foi aberta, mostra a lista do MediaStore
            // dela. Em todo caso, a varredura do disco atualiza a lista depois.
            getCachedMedia(
                requestedPath,
                mIsGetVideoIntent && !mIsGetImageIntent,
                mIsGetImageIntent && !mIsGetVideoIntent
            ) { cached ->
                if (requestedPath != mPath || isDestroyed || isFinishing) return@getCachedMedia
                if (cached.isNotEmpty()) {
                    gotMedia(cached, true)
                    startAsyncTask()
                    return@getCachedMedia
                }
                ensureBackgroundThread {
                    val rapida = try {
                        val mapa = com.goodwy.gallery.helpers.MediaFetcher(applicationContext).getAndroid11FolderMedia(
                            isPickImage = mIsGetImageIntent && !mIsGetVideoIntent,
                            isPickVideo = mIsGetVideoIntent && !mIsGetImageIntent,
                            favoritePaths = ArrayList(),
                            getFavoritePathsOnly = false,
                            getProperDateTaken = true,
                            dateTakens = HashMap(),
                            folderPath = requestedPath
                        )
                        val lista = ArrayList<ThumbnailItem>()
                        mapa.values.forEach { lista.addAll(it) }
                        lista
                    } catch (_: Exception) {
                        ArrayList<ThumbnailItem>()
                    }
                    // gotMedia percorre a lista (existencia de arquivo) em segundo plano;
                    // a thread principal so' atualiza a grade.
                    if (requestedPath == mPath && !isDestroyed && !isFinishing && rapida.isNotEmpty()) {
                        gotMedia(rapida, true)
                    }
                    runOnUiThread { startAsyncTask() }
                }
            }
            return
        }

        getCachedMedia(
            requestedPath,
            mIsGetVideoIntent && !mIsGetImageIntent,
            mIsGetImageIntent && !mIsGetVideoIntent
        ) { cached ->
            if (requestedPath != mPath || isDestroyed || isFinishing) return@getCachedMedia
            if (cached.isEmpty()) {
                // O callback externo ja' checa isDestroyed/isFinishing, mas a activity pode
                // morrer entre o cheque e o runOnUiThread.
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    binding.mediaRefreshLayout.isRefreshing = false
                }
            } else {
                gotMedia(cached, true)
            }
            startAsyncTask()
        }
    }

    // startAsyncTask() é chamado de dentro de callbacks de getCachedMedia(), que rodam em
    // background thread (ensureBackgroundThread). Isso fazia com que mCurrAsyncTask!!.execute()
    // — que dispara um AsyncTask — fosse chamado FORA da UI thread em praticamente toda
    // abertura de pasta, violando o contrato documentado do AsyncTask ("must be invoked on
    // the UI thread") e correndo em paralelo com qualquer outra chamada a startAsyncTask()
    // (ex.: usuário abrindo pastas rapidamente), sem nenhuma proteção. O runOnUiThread aqui
    // garante que toda a sequência (cancelar task antiga, criar e disparar a nova) aconteça
    // sempre na UI thread e sempre em sequência.
    private fun startAsyncTask() {
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread

            mCurrAsyncTask?.stopFetching()
            val generation = ++mMediaScanGeneration
            val requestedPath = mPath
            val task = GetMediaAsynctask(
                context = applicationContext,
                mPath = requestedPath,
                isPickImage = mIsGetImageIntent && !mIsGetVideoIntent,
                isPickVideo = mIsGetVideoIntent && !mIsGetImageIntent,
                showAll = mShowAll
            ) {
                ensureBackgroundThread {
                    // Cancelar AsyncTask não impede todo callback já enfileirado; descarte
                    // resultados que pertencem a uma pasta que deixou de estar visível.
                    if (generation != mMediaScanGeneration ||
                        requestedPath != mPath || isFinishing || isDestroyed
                    ) {
                        App.logGesture(
                            "descartando resultado de scan antigo path=%s generation=%d atual=%d"
                                .format(requestedPath, generation, mMediaScanGeneration)
                        )
                        return@ensureBackgroundThread
                    }
                    val oldMedia = synchronized(mediaLock) { mMedia.clone() as ArrayList<ThumbnailItem> }
                    val newMedia = it
                    try {
                        gotMedia(newMedia, false)

                        // remove cached files that are no longer valid for whatever reason
                        val newPaths = newMedia.asSequence()
                            .filterIsInstance<Medium>()
                            .map { it.path }
                            .toHashSet()
                        oldMedia
                            .asSequence()
                            .filterIsInstance<Medium>()
                            // Na lixeira e durante um rename, o que "nao veio" na varredura
                            // nao foi excluido: a lixeira simplesmente nao e' devolvida pelo
                            // scan, e o rename ainda nao foi indexado. Apagar aqui esvaziava
                            // a lixeira no banco - a segunda entrada em diante vinha vazia.
                            .filter {
                                it.path !in newPaths &&
                                    mPath != RECYCLE_BIN &&
                                    System.currentTimeMillis() > renameGuardUntil
                            }
                            .forEach {
                                if (mPath == FAVORITES && getDoesFilePathExist(it.path)) {
                                    favoritesDB.deleteFavoritePath(it.path)
                                    mediaDB.updateFavorite(it.path, false)
                                } else {
                                    mediaDB.deleteMediumPath(it.path)
                                }
                            }
                    } catch (_: Exception) {
                    }
                }
            }
            mCurrAsyncTask = task
            task.execute()
        }
    }

    private fun fillMissingVideoDurations(media: ArrayList<ThumbnailItem>) {
        if (!config.showThumbnailVideoDuration) return
        val requestedPath = mPath
        val videosWithout = media.filterIsInstance<Medium>()
            .filter { it.isVideo() && it.videoDuration <= 0 }
        if (videosWithout.isEmpty()) return

        val shouldStart = synchronized(durationFillLock) {
            if (durationFillPath == requestedPath) {
                false
            } else {
                durationFillPath = requestedPath
                true
            }
        }
        if (!shouldStart) return

        ensureBackgroundThread {
            try {
                val persistedDurations = try {
                    when (requestedPath) {
                        FAVORITES -> mediaDB.getFavorites()
                        RECYCLE_BIN -> mediaDB.getDeletedMedia()
                        else -> mediaDB.getMediaFromPath(requestedPath)
                    }.asSequence()
                        .filter { it.videoDuration > 0 }
                        .associate { it.path to it.videoDuration }
                } catch (_: Exception) {
                    emptyMap()
                }

                if (requestedPath != mPath || isDestroyed) {
                    return@ensureBackgroundThread
                }

                val executor = java.util.concurrent.Executors.newFixedThreadPool(
                    minOf(4, videosWithout.size)
                )

                try {
                    val futures = videosWithout.map { medium ->
                        executor.submit<Pair<Medium, Int>?> {
                            try {
                                val persisted = persistedDurations[medium.path]

                                fun retrieveDuration(setSource: (android.media.MediaMetadataRetriever) -> Unit): Int {
                                    return try {
                                        val retriever = android.media.MediaMetadataRetriever()
                                        try {
                                            setSource(retriever)
                                            retriever.extractMetadata(
                                                android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                                            )?.toLongOrNull()?.div(1000L)?.toInt() ?: 0
                                        } finally {
                                            try { retriever.release() } catch (_: Exception) {}
                                        }
                                    } catch (_: Exception) {
                                        0
                                    }
                                }

                                var duration = persisted ?: if (medium.path.startsWith("content://")) {
                                    retrieveDuration { it.setDataSource(this, medium.path.toUri()) }
                                } else {
                                    retrieveDuration { it.setDataSource(medium.path) }
                                }

                                // Mesmo muro de scoped storage dos thumbnails (ver onError no
                                // MediaAdapter): um caminho bruto de arquivo de outro app pode
                                // ser ilegivel no Android 11+ sem "acesso a todos os arquivos" -
                                // isto falhava calado aqui e travava a duracao em 0 ("00:00")
                                // pra sempre. Tenta de novo via content:// do MediaStore,
                                // resolvendo um _id atual se o salvo em cache estiver errado.
                                if (persisted == null && duration <= 0 && !medium.path.startsWith("content://") && android.os.Build.VERSION.SDK_INT >= 29) {
                                    val cachedId = medium.mediaStoreId
                                    if (cachedId > 0L) {
                                        duration = retrieveDuration {
                                            val uri = android.content.ContentUris.withAppendedId(android.provider.MediaStore.Files.getContentUri("external"), cachedId)
                                            it.setDataSource(this, uri)
                                        }
                                    }
                                    if (duration <= 0) {
                                        val freshId = try {
                                            contentResolver.query(
                                                android.provider.MediaStore.Files.getContentUri("external"),
                                                arrayOf(android.provider.MediaStore.MediaColumns._ID),
                                                "${android.provider.MediaStore.MediaColumns.DATA} = ?",
                                                arrayOf(medium.path), null
                                            )?.use { c -> if (c.moveToFirst()) c.getLong(0) else -1L } ?: -1L
                                        } catch (_: Exception) {
                                            -1L
                                        }
                                        if (freshId > 0L && freshId != cachedId) {
                                            duration = retrieveDuration {
                                                val uri = android.content.ContentUris.withAppendedId(android.provider.MediaStore.Files.getContentUri("external"), freshId)
                                                it.setDataSource(this, uri)
                                            }
                                        }
                                    }
                                }

                                if (duration <= 0 && persisted == null) {
                                    duration = com.goodwy.gallery.helpers.DuracaoVideos.duracaoReal(
                                        applicationContext, medium.path, medium.mediaStoreId
                                    )
                                }

                                if (duration > 0) {
                                    Pair(medium, duration)
                                } else {
                                    null
                                }
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }

                    futures.forEach { future ->
                        if (requestedPath != mPath || isDestroyed) {
                            return@ensureBackgroundThread
                        }

                        try {
                            val result = future.get() ?: return@forEach
                            val medium = result.first
                            val duration = result.second
                            val persisted = persistedDurations[medium.path]

                            medium.videoDuration = duration

                            if (persisted == null) {
                                try {
                                    mediaDB.updateVideoDuration(medium.path, duration)
                                } catch (_: Exception) {
                                }
                            }

                            runOnUiThread {
                                if (requestedPath == mPath && !isDestroyed) {
                                    getMediaAdapter()?.updateVideoDuration(
                                        medium.path,
                                        duration
                                    )
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                    // Duracoes resolvidas: regrava o snapshot para a proxima abertura (mesmo
                    // apos reiniciar o processo) ja mostrar o tempo certo, sem 00:00 temporario.
                    if (videosWithout.any { it.videoDuration > 0 }) {
                        try {
                            val atual = synchronized(mediaLock) { ArrayList(mMedia) }
                            if (requestedPath == mPath && atual.isNotEmpty()) {
                                applicationContext.saveMediaSnapshot(requestedPath, atual)
                            }
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    executor.shutdownNow()
                }
            } finally {
                synchronized(durationFillLock) {
                    if (durationFillPath == requestedPath) {
                        durationFillPath = ""
                    }
                }
            }
        }
    }

    private fun setupSelectAllFab() {
        binding.fabSelectAll.beVisibleIf(config.showSelectAllFab)
        if (config.showSelectAllFab) {
            binding.fabSelectAll.setOnClickListener { getMediaAdapter()?.selectAllItems() }
        }
    }

    // Atalhos flutuantes novos (substituem o FAB antigo). So aparecem com itens selecionados
    // e se a opcao estiver ligada em Configuracoes. Cada clique roda dentro de safeRun: se
    // algo falhar, aparece um dialogo com o erro real (e botao para copiar o texto).
    fun showSelectionActions(show: Boolean) {
        val visible = show && config.showSelectionFab
        binding.selectionFabHolder.beVisibleIf(visible)
        if (!visible) return

        val inRecycleBin = mPath == RECYCLE_BIN
        // Na lixeira nao existe "mover"; e o botao vira exclusao definitiva.
        binding.selectionFabMove.beVisibleIf(!inRecycleBin)
        binding.selectionFabTrash.text = getString(
            if (config.useRecycleBin && !inRecycleBin) R.string.selection_fab_trash else R.string.delete
        )

        binding.selectionFabCopy.setOnClickListener {
            safeRun("Copiar") { getMediaAdapter()?.fabCopy() }
        }
        binding.selectionFabMove.setOnClickListener {
            safeRun("Mover") { getMediaAdapter()?.fabMove() }
        }
        binding.selectionFabTrash.setOnClickListener {
            safeRun("Lixeira") { getMediaAdapter()?.fabTrash() }
        }
    }

    // Rename em massa: troca os caminhos na lista que ja esta na tela, nos caches e no
    // snapshot, sem varredura. Quem varre e' o MediaStore, e ele leva segundos para indexar
    // o nome novo - varrer antes disso devolvia a pasta vazia.
    // Guarda old -> new de cada rename ate o MediaStore indexar o nome novo. Enquanto a
    // varredura devolver o nome antigo, gotMedia() mostra o novo no lugar.
    fun registrarRename(oldPath: String, newPath: String) {
        if (oldPath.isNotEmpty() && newPath.isNotEmpty() && oldPath != newPath) {
            renomeadosRecentes[oldPath] = newPath
            unmarkRecentlyRemoved(listOf(newPath))
            renameGuardUntil = System.currentTimeMillis() + 30000L
        }
    }

    fun bulkRenameLocally(renamed: HashMap<String, String>) {
        if (renamed.isEmpty()) return
        val listaAtual = synchronized(mediaLock) { ArrayList(mMedia) }
        val novaLista = ArrayList<ThumbnailItem>(listaAtual.size)
        listaAtual.forEach { item ->
            if (item is Medium) {
                val novo = renamed[item.path]
                if (novo != null) {
                    item.path = novo
                    item.name = novo.getFilenameFromPath()
                }
            }
            novaLista.add(item)
        }

        val sortPath = if (mShowAll) SHOW_ALL else mPath
        val mediaFetcher = MediaFetcher(applicationContext)
        val sortedMedia = ArrayList(novaLista.filterIsInstance<Medium>())
        mediaFetcher.sortMedia(sortedMedia, config.getFolderSorting(sortPath))
        val listaOrdenada = mediaFetcher.groupMedia(sortedMedia, sortPath)

        renamed.forEach { (velho, novo) -> registrarRename(velho, novo) }
        synchronized(mediaLock) {
            mMedia = listaOrdenada
            mMediaPath = mPath
        }
        com.goodwy.gallery.extensions.Right100Diag.add(
            "rename em massa: " + renamed.size + " item(ns) atualizados na tela sem revarredura"
        )
        // Durante alguns segundos o MediaStore continua devolvendo os nomes ANTIGOS. Se uma
        // varredura rodar nesse intervalo, o filtro de fantasmas descarta esses itens, a
        // lista chega vazia e a pasta fecha sozinha. Com esta janela, gotMedia ignora
        // resultado vazio e a grade que esta na tela permanece.
        renameGuardUntil = System.currentTimeMillis() + 30000L
        mMediaInvalidated = false
        mLastSuccessfulMediaLoadAt = System.currentTimeMillis()
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            try {
                // Sem updateMedia() aqui: ele roda DiffUtil comparando objetos que acabaram
                // de ser alterados no lugar, e o diff sai inconsistente.
                getMediaAdapter()?.rebindAfterRename(listaOrdenada)
            } catch (_: Exception) {
            }
            binding.loadingIndicator.hide()
            binding.mediaRefreshLayout.isRefreshing = false
        }
        ensureBackgroundThread {
            try {
                synchronized(mFolderMediaCache) {
                    mFolderMediaCache[mPath] = ArrayList(listaOrdenada)
                    mFolderMediaCacheUpdatedAt[mPath] = System.currentTimeMillis()
                }
                applicationContext.saveMediaSnapshot(mPath, listaOrdenada)
                mFolderMtime[mPath] = folderMtimeNow(mPath)
                mFolderNewestFile[mPath] = newestFileInFolder(mPath)
            } catch (_: Exception) {
            }
        }
    }

    private fun isDirEmpty(): Boolean {
        // mMedia vazio NÃO quer dizer pasta vazia. Depois de renomear em massa (ou de mover
        // arquivos por fora do app, tipo Termux) o MediaStore leva alguns segundos para
        // indexar o nome novo. A varredura feita nesse intervalo devolve zero itens e, sem
        // esta checagem, a pasta fechava sozinha logo depois do rename.
        if (mMedia.none { it is Medium } && config.filterMedia > 0 && mPath.startsWith("/")) {
            val temMidiaNoDisco = try {
                File(mPath).listFiles()?.any { it.isFile && !it.name.startsWith('.') } == true
            } catch (_: Exception) {
                false
            }
            if (temMidiaNoDisco) {
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "pasta " + mPath + ": lista vazia mas ha midia no disco, nao fechando"
                )
                binding.mediaGrid.postDelayed({
                    if (!isDestroyed && !isFinishing && mPath == mMediaPath) {
                        getMedia(forceRefresh = true)
                    }
                }, 1200L)
                return false
            }
        }

        // A lixeira enche em segundo plano: a copia para a .trash privada termina DEPOIS de o
        // usuario ja ter voltado para a tela. Chamar finish() aqui fazia a lixeira fechar
        // sozinha e "sumir e voltar". Antes de concluir que esta vazia, tenta de novo.
        if (mPath == RECYCLE_BIN && mMedia.none { it is Medium }) {
            // Antes, depois de 3 tentativas, o codigo seguia adiante e chamava finish(): a
            // lixeira FECHAVA sozinha. Se ainda existir midia nas raizes da lixeira, ela
            // nao pode fechar nem desistir - so revarre.
            // Duas correcoes: (1) so roda quando a lista esta mesmo vazia - antes olhava o
            // disco toda vez e revarria sem necessidade; (2) conta SO arquivo de midia.
            // O diagnostico mostrou "arquivos=6" com "disco=4": os dois extras (nome com
            // ponto no inicio ou .tmp) faziam esta checagem achar midia para sempre.
            val temArquivoNaLixeira = try {
                com.goodwy.gallery.extensions.TrashStore.rootsFor(applicationContext).any { raiz ->
                    raiz.listFiles()?.any {
                        it.isFile && !it.name.startsWith('.') && !it.name.endsWith(".tmp")
                    } == true
                }
            } catch (_: Exception) {
                false
            }
            if (temArquivoNaLixeira && lixeiraVaziaTentativas < 6) {
                lixeiraVaziaTentativas++
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "lixeira: vazia na tela mas com arquivo no disco, revarrendo (" +
                        lixeiraVaziaTentativas + ")"
                )
                binding.root.postDelayed({
                    if (!isDestroyed && !isFinishing && mPath == RECYCLE_BIN) {
                        getMedia(forceRefresh = true)
                    }
                }, 1200L)
                return false
            }
        }

        if (mPath == RECYCLE_BIN && mMedia.none { it is Medium } && lixeiraVaziaTentativas < 3) {
            lixeiraVaziaTentativas++
            com.goodwy.gallery.extensions.Right100Diag.add(
                "lixeira: lista vazia, tentativa " + lixeiraVaziaTentativas + " de 3"
            )
            binding.root.postDelayed({
                if (!isDestroyed && !isFinishing && mPath == RECYCLE_BIN) {
                    getMedia(forceRefresh = true)
                }
            }, 1200L)
            return false
        }

        return if (mMedia.none { it is Medium } && config.filterMedia > 0) {
            if (mPath != FAVORITES && mPath != RECYCLE_BIN) {
                deleteDirectoryIfEmpty()
                deleteDBDirectory()
            }

            if (mPath == FAVORITES) {
                ensureBackgroundThread {
                    directoryDB.deleteDirPath(FAVORITES)
                }
            }

            // A lixeira era o unico caso que NAO fechava: ficava mostrando "nada encontrado"
            // e so saia na mao. Agora fecha como qualquer pasta que ficou vazia.
            finish()

            true
        } else {
            false
        }
    }

    private fun deleteDBDirectory() {
        ensureBackgroundThread {
            try {
                directoryDB.deleteDirPath(mPath)
            } catch (_: Exception) {
            }
        }
    }

    private fun createNewFolder() {
        CreateNewFolderDialog(this, mPath) {
            config.tempFolderPath = it
        }
    }

    private fun tryToggleTemporarilyShowHidden() {
        if (config.temporarilyShowHidden) {
            toggleTemporarilyShowHidden(false)
        } else {
            if (isRPlus() && !isExternalStorageManager()) {
                GrantAllFilesDialog(this)
            } else {
                handleHiddenFolderPasswordProtection {
                    toggleTemporarilyShowHidden(true)
                }
            }
        }
    }

    private fun toggleTemporarilyShowHidden(show: Boolean) {
        mLoadedInitialPhotos = false
        config.temporarilyShowHidden = show
        getMedia(forceRefresh = true)
        refreshMenuItems()
    }

    private fun setupLayoutManager() {
        val viewType = config.getFolderViewType(if (mShowAll) SHOW_ALL else mPath)
        if (viewType == VIEW_TYPE_GRID) {
            setupGridLayoutManager()
        } else {
            setupListLayoutManager()
        }
    }

    private fun setupGridLayoutManager() {
        val layoutManager = binding.mediaGrid.layoutManager as MyGridLayoutManager
        if (config.scrollHorizontally) {
            layoutManager.orientation = RecyclerView.HORIZONTAL
            binding.mediaRefreshLayout.layoutParams = RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        } else {
            layoutManager.orientation = RecyclerView.VERTICAL
            binding.mediaRefreshLayout.layoutParams = RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        layoutManager.spanCount = config.mediaColumnCnt
        val adapter = getMediaAdapter()
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (adapter?.isASectionTitle(position) == true) {
                    layoutManager.spanCount
                } else {
                    1
                }
            }
        }.also { it.isSpanIndexCacheEnabled = true }
    }

    private fun setupListLayoutManager() {
        val layoutManager = binding.mediaGrid.layoutManager as MyGridLayoutManager
        layoutManager.spanCount = 1
        layoutManager.orientation = RecyclerView.VERTICAL
        binding.mediaRefreshLayout.layoutParams = RelativeLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        mZoomListener = null
    }

    private fun handleGridSpacing(media: ArrayList<ThumbnailItem> = mMedia) {
        val viewType = config.getFolderViewType(if (mShowAll) SHOW_ALL else mPath)
        if (viewType == VIEW_TYPE_GRID) {
            val spanCount = config.mediaColumnCnt
            val limit = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) 8 else 12
            val spacing = if (spanCount > limit) 0 else config.thumbnailSpacing
            val useGridPosition = media.firstOrNull() is ThumbnailSection

            var currentGridDecoration: GridSpacingItemDecoration? = null
            if (binding.mediaGrid.itemDecorationCount > 0) {
                currentGridDecoration =
                    binding.mediaGrid.getItemDecorationAt(0) as GridSpacingItemDecoration
                currentGridDecoration.items = media
            }

            val newGridDecoration = GridSpacingItemDecoration(
                spanCount = spanCount,
                spacing = spacing,
                isScrollingHorizontally = config.scrollHorizontally,
                addSideSpacing = config.fileRoundedCorners,
                items = media,
                useGridPosition = useGridPosition
            )
            if (currentGridDecoration.toString() != newGridDecoration.toString()) {
                if (currentGridDecoration != null) {
                    binding.mediaGrid.removeItemDecoration(currentGridDecoration)
                }
                binding.mediaGrid.addItemDecoration(newGridDecoration)
            }
        }
    }

    private fun initZoomListener() {
        val viewType = config.getFolderViewType(if (mShowAll) SHOW_ALL else mPath)
        if (viewType == VIEW_TYPE_GRID) {
            val layoutManager = binding.mediaGrid.layoutManager as MyGridLayoutManager
            mZoomListener = object : MyRecyclerView.MyZoomListener {
                override fun zoomIn() {
                    if (layoutManager.spanCount > 1) {
                        reduceColumnCount()
                        getMediaAdapter()?.finishActMode()
                    }
                }

                override fun zoomOut() {
                    if (layoutManager.spanCount < MAX_COLUMN_COUNT) {
                        increaseColumnCount()
                        getMediaAdapter()?.finishActMode()
                    }
                }
            }
        } else {
            mZoomListener = null
        }
    }

    private fun changeColumnCount() {
        val items = ArrayList<RadioItem>()
        for (i in 1..MAX_COLUMN_COUNT) {
            items.add(
                RadioItem(
                    id = i,
                    title = resources.getQuantityString(
                        com.goodwy.commons.R.plurals.column_counts, i, i
                    )
                )
            )
        }

        val currentColumnCount = (binding.mediaGrid.layoutManager as MyGridLayoutManager).spanCount
        RadioGroupDialog(this, items, currentColumnCount, com.goodwy.commons.R.string.column_count) {
            val newColumnCount = it as Int
            if (currentColumnCount != newColumnCount) {
                config.mediaColumnCnt = newColumnCount
                columnCountChanged()
            }
        }
    }

    private fun increaseColumnCount() {
        config.mediaColumnCnt += 1
        columnCountChanged()
    }

    private fun reduceColumnCount() {
        config.mediaColumnCnt -= 1
        columnCountChanged()
    }

    private fun columnCountChanged() {
        (binding.mediaGrid.layoutManager as MyGridLayoutManager).spanCount = config.mediaColumnCnt
        handleGridSpacing()
        refreshMenuItems()
        getMediaAdapter()?.apply {
            notifyItemRangeChanged(0, media.size)
        }
    }

    private fun isSetWallpaperIntent() = intent.getBooleanExtra(SET_WALLPAPER_INTENT, false)

    private fun itemClicked(path: String) {
        hideKeyboard()
        if (isSetWallpaperIntent()) {
            toast(R.string.setting_wallpaper)

            val wantedWidth = wallpaperDesiredMinimumWidth
            val wantedHeight = wallpaperDesiredMinimumHeight
            val ratio = wantedWidth.toFloat() / wantedHeight

            val options = RequestOptions()
                .override((wantedWidth * ratio).toInt(), wantedHeight)
                .fitCenter()

            Glide.with(this)
                .asBitmap()
                .load(File(path))
                .apply(options)
                .into(object : SimpleTarget<Bitmap>() {
                    override fun onResourceReady(
                        resource: Bitmap,
                        transition: Transition<in Bitmap>?
                    ) {
                        try {
                            WallpaperManager.getInstance(applicationContext).setBitmap(resource)
                            setResult(RESULT_OK)
                        } catch (_: IOException) {
                        }

                        finish()
                    }
                })
        } else if (mIsGetImageIntent || mIsGetVideoIntent || mIsGetAnyIntent) {
            Intent().apply {
                data = path.toUri()
                setResult(RESULT_OK, this)
            }
            finish()
        } else {
            mWasFullscreenViewOpen = true
            if (!path.isVideoFast()) {
                openInViewPager(path)
                return
            }

            when (config.videoPlayerType) {
                VIDEO_PLAYER_SYSTEM -> openSystemDefaultPlayer(path)
                VIDEO_PLAYER_APP -> if (config.gestureVideoPlayer) launchGesturePlayer(path) else openInViewPager(path)
                else -> openInViewPager(path) // unreachable by design
            }
        }
    }

    private fun openInViewPager(path: String) {
        val mediums = ArrayList((getMediaAdapter()?.media ?: mMedia).filterIsInstance<Medium>())
        val pos = mediums.indexOfFirst { it.path == path }.coerceAtLeast(0)
        ViewPagerActivity.pendingMediums = mediums
        Intent(this, ViewPagerActivity::class.java).apply {
            putExtra(SKIP_AUTHENTICATION, shouldSkipAuthentication())
            putExtra(DIRECTORY, mPath)
            putExtra(PATH, path)
            putExtra("pos", pos)
            putExtra(SHOW_ALL, mShowAll)
            putExtra(SHOW_FAVORITES, mPath == FAVORITES)
            putExtra(SHOW_RECYCLE_BIN, mPath == RECYCLE_BIN)
            putExtra(IS_FROM_GALLERY, true)
            startActivity(this)
        }
    }

    private fun openSystemDefaultPlayer(path: String) {
        openPath(
            path = path,
            forceChooser = false,
            extras = hashMapOf(SHOW_FAVORITES to (mPath == FAVORITES)).apply {
                if (path.startsWith(trashRootPath)) put(IS_IN_RECYCLE_BIN, true)
                if (shouldSkipAuthentication()) put(SKIP_AUTHENTICATION, true)
            }
        )
    }

    // Se esta Activity ja fez a primeira rolagem para o topo. Evita pular para o
    // comeco a cada atualizacao da lista depois que a pasta ja foi aberta.
    private var didInitialScrollToTop = false

    // Ordena a lista com a opcao atual da pasta (ou da visualizacao 'mostrar tudo').
    // Usada tambem quando a lista vem do cache, para ela nunca ficar na ordem antiga.
    private fun ordenarListaDaPasta(lista: ArrayList<ThumbnailItem>): ArrayList<ThumbnailItem> {
        val sortPath = if (mShowAll) SHOW_ALL else mPath
        val mediaFetcher = MediaFetcher(applicationContext)
        val sortedMedia = ArrayList(lista.filterIsInstance<Medium>())
        mediaFetcher.sortMedia(sortedMedia, config.getFolderSorting(sortPath))
        return mediaFetcher.groupMedia(sortedMedia, sortPath)
    }

    private fun gotMedia(media: ArrayList<ThumbnailItem>, isFromCache: Boolean) {
        // A lixeira enche em segundo plano. Entrar nela antes de a copia terminar gravava
        // uma lista VAZIA no cache e no snapshot, e esse vazio ficava "fresco" por minutos.
        // Resultado: ora aparecia cheia (cache expirado), ora vazia (cache fresco).
        if (mPath == RECYCLE_BIN && isFromCache) {
            lixeiraCacheIgnorado++
            synchronized(mFolderMediaCache) {
                mFolderMediaCache.remove(RECYCLE_BIN)
                mFolderMediaCacheUpdatedAt.remove(RECYCLE_BIN)
            }
            com.goodwy.gallery.extensions.Right100Diag.add("lixeira: veio do cache, varrendo de novo")
            mIsGettingMedia = false
            getMedia(forceRefresh = true)
            return
        }
        if (mPath != RECYCLE_BIN) lixeiraCacheIgnorado = 0
        mIsGettingMedia = false
        checkLastMediaChanged()
        // Filtra itens recentemente removidos pelo usuário — impede que o MediaStore
        // (que pode estar desatualizado) reintroduza arquivos já apagados/movidos.
        // Mover/renomear arquivos por fora do app (Termux, ADB, PC, outro gerenciador) nao
        // avisa o MediaStore: a linha antiga fica no banco e a pasta continua mostrando
        // miniatura de arquivo que ja nao existe. filterRecentlyRemoved so conhece o que foi
        // removido PELO app. Aqui a lista e' conferida no disco antes de ir para a grade.
        val filteredMedia = run {
            val brutos = filterRecentlyRemoved(media)
            val vivos = ArrayList<ThumbnailItem>(brutos.size)
            val sumiram = ArrayList<String>()
            brutos.forEach { item ->
                if (item is Medium && item.deletedTS == 0L && !File(item.path).exists()) {
                    // Pode nao ser arquivo apagado: pode ser um item que ACABOU de ser
                    // renomeado e que o MediaStore ainda devolve com o nome antigo. Nesse
                    // caso, mostra o nome novo em vez de descartar (era isso que fazia a
                    // pasta voltar aos nomes velhos ou esvaziar depois do rename).
                    val novo = renomeadosRecentes[item.path]
                    if (novo != null && File(novo).exists()) {
                        item.path = novo
                        item.name = novo.getFilenameFromPath()
                        vivos.add(item)
                    } else {
                        sumiram.add(item.path)
                    }
                } else {
                    vivos.add(item)
                }
            }
            if (renomeadosRecentes.isNotEmpty()) {
                val jaIndexados = vivos.filterIsInstance<Medium>().map { it.path }.toHashSet()
                renomeadosRecentes.values.removeAll(jaIndexados)
            }
            if (sumiram.isNotEmpty()) {
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "pasta " + mPath + ": " + sumiram.size +
                        " item(ns) do banco sem arquivo no disco, removidos da grade"
                )
                // NAO apaga a linha do banco aqui. O caminho pode estar diferente apenas
                // porque o arquivo foi renomeado (pelo app ou por fora) e o MediaStore ainda
                // nao indexou o nome novo: apagar a linha perdia o item de vez. A linha e
                // corrigida pela proxima varredura do sistema; ate la, o item so fica oculto.
            }
            vivos
        }

        if (filteredMedia.isNotEmpty()) lixeiraVaziaTentativas = 0

        // Depois de renomear (em massa ou um so), o MediaStore ainda devolve os nomes antigos
        // por alguns segundos. A varredura chega vazia ou so com fantasmas, e trocar a lista
        // por isso fazia a pasta parecer vazia - e fechar sozinha. Nessa janela, mantem.
        if (filteredMedia.isEmpty() && renameGuardUntil > System.currentTimeMillis() &&
            synchronized(mediaLock) { mMedia.any { it is Medium } }
        ) {
            com.goodwy.gallery.extensions.Right100Diag.add("pasta " + mPath + ": varredura vazia durante rename, lista mantida")
            mMediaInvalidated = false
            runOnUiThread {
                binding.loadingIndicator.hide()
                binding.mediaRefreshLayout.isRefreshing = false
            }
            return
        }

        // Se o conjunto de itens e' o mesmo que ja esta na tela, a varredura nao trouxe
        // nada novo. Reconstruir aqui e' o "carrega as thumbnails de novo": setupAdapter()
        // zera o RecyclerView e o Glide decodifica outra vez todas as capas ja prontas.
        // ThumbnailItem e' uma classe VAZIA (open class ThumbnailItem): os itens reais
        // dentro da lista sao Medium. Por isso o cast explicito antes de ler .path.
        val mesmaLista = synchronized(mediaLock) {
            val antes = mMedia.filterIsInstance<Medium>().map { it.path }.toHashSet()
            val agora = filteredMedia.filterIsInstance<Medium>().map { it.path }.toHashSet()
            mMediaPath == mPath &&
                mMedia.size == filteredMedia.size &&
                antes == agora &&
                // A comparacao acima olha o mMedia ESTATICO. Se esta Activity ainda nao
                // montou a grade, lista igual nao serve para nada: e' preciso descer ate
                // setupAdapter() para criar o adapter do RecyclerView.
                mGradeMontada
        }
        if (mesmaLista) {
            com.goodwy.gallery.extensions.Right100Diag.add(
                "pasta " + mPath + ": varredura sem diferenca, grade preservada n=" +
                    filteredMedia.size
            )
            // Duração de vídeo: este retorno antecipado era o motivo de uma pasta inteira
            // ficar em 00:00. fillMissingVideoDurations() só era chamado no fim do método,
            // depois daqui; quando a varredura não trazia diferença (o caso comum agora),
            // ele nunca rodava e o vídeo ficava sem duração para sempre.
            fillMissingVideoDurations(filteredMedia)
            // Lixeira ainda vazia agora: pode ser copia em andamento. Revarre em vez de
            // deixar a tela vazia ate o usuario sair e voltar.
            if (mPath == RECYCLE_BIN && filteredMedia.isEmpty() && lixeiraVaziaTentativas < 3) {
                lixeiraVaziaTentativas++
                binding.root.postDelayed({
                    if (!isDestroyed && !isFinishing && mPath == RECYCLE_BIN) {
                        getMedia(forceRefresh = true)
                    }
                }, 1200L)
            }
            mMediaInvalidated = false
            mLastSuccessfulMediaLoadAt = System.currentTimeMillis()
            runOnUiThread {
                binding.loadingIndicator.hide()
                binding.mediaRefreshLayout.isRefreshing = false
            }
            return
        }

        synchronized(mediaLock) {
            mMedia = filteredMedia
            mMediaPath = mPath
        }
        // Registre também uma pasta vazia: sem isso, cada reentrada em uma pasta sem
        // mídias repetia toda a consulta ao banco e o scan completo.
        com.goodwy.gallery.extensions.Right100Diag.add("pasta " + mPath + ": lista final da varredura n=" + filteredMedia.size)
        // Lixeira vazia no instante da copia nao pode virar cache: isso congelava a tela
        // vazia pelos minutos seguintes. Para a lixeira, lista vazia nunca e' guardada.
        if (mPath != RECYCLE_BIN || filteredMedia.isNotEmpty()) {
            synchronized(mFolderMediaCache) {
                mFolderMediaCache[mPath] = ArrayList(filteredMedia)
                mFolderMediaCacheUpdatedAt[mPath] = System.currentTimeMillis()
                mFolderMtime[mPath] = folderMtimeNow(mPath)
                mFolderNewestFile[mPath] = newestFileInFolder(mPath)
            }
            applicationContext.saveMediaSnapshot(mPath, filteredMedia)
        }

        // Também preenche os itens que vieram do Room/cache, não apenas os que chegaram
        // pelo scan novo do MediaStore.
        fillMissingVideoDurations(filteredMedia)

        // Lista chegou vazia: confere o disco e fecha a pasta real (ex.: depois de mover tudo).
        if (filteredMedia.none { it is Medium } && !mShowAll && mPath.startsWith("/") && mPath != FAVORITES && mPath != RECYCLE_BIN) {
            runOnUiThread { if (!isDestroyed && !isFinishing) isDirEmpty() }
        }

        // Arquivo criado ou movido por fora do app (Termux, PC, outro gerenciador) nao entra no
        // MediaStore sozinho, e a lista da pasta vem do banco: ele ficaria invisivel. Aqui a pasta
        // e' conferida no disco e, se houver arquivo que a lista nao tem, pede a indexacao e
        // re-varre uma unica vez.
        if (mPath.startsWith("/") && mPath != FAVORITES && mPath != RECYCLE_BIN) {
            val naLista = filteredMedia.filterIsInstance<Medium>().map { it.path }.toHashSet()
            val noDisco = try {
                File(mPath).listFiles()?.filter { it.isFile && !it.name.startsWith('.') }?.map { it.absolutePath } ?: emptyList()
            } catch (_: Exception) {
                emptyList<String>()
            }
            val faltando = noDisco.filter { !naLista.contains(it) }
            if (faltando.isNotEmpty() && right100UltimoRescan != mPath) {
                right100UltimoRescan = mPath
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "pasta " + mPath + ": " + faltando.size + " arquivo(s) no disco fora do MediaStore, pedindo indexacao"
                )
                android.media.MediaScannerConnection.scanFile(applicationContext, faltando.toTypedArray(), null) { _, _ -> }
                binding.root.postDelayed({
                    if (!isDestroyed && !isFinishing) {
                        getMedia(forceRefresh = true)
                    }
                }, 2500L)
            } else if (faltando.isEmpty()) {
                right100UltimoRescan = ""
            }
        }
        runOnUiThread {
            binding.loadingIndicator.hide()
            binding.mediaRefreshLayout.isRefreshing = false
            binding.mediaEmptyTextPlaceholder.beVisibleIf(filteredMedia.isEmpty() && !isFromCache)
            binding.mediaEmptyTextPlaceholder2.beVisibleIf(filteredMedia.isEmpty() && !isFromCache)

            if (binding.mediaEmptyTextPlaceholder.isVisible()) {
                binding.mediaEmptyTextPlaceholder.text = getString(R.string.no_media_with_filters)
            }
            binding.mediaFastscroller.beVisibleIf(binding.mediaEmptyTextPlaceholder.isGone())
            // Uma reconciliacao do scan nao pode sobrescrever uma pesquisa ativa.
            if (mLastSearchedText.isNotEmpty()) {
                searchQueryChanged(mLastSearchedText, mSearchGeneration)
            } else if (filteredMedia.isNotEmpty() || !isFromCache) {
                // Entrar na pasta tem que comecar sempre no topo. Rola so na primeira carga
                // real desta tela (que e quando a pasta e aberta). Depois disso - excluir
                // midia, atualizar a lista - a posicao do usuario e preservada, senao uma
                // exclusao no meio da grade jogaria a grade inteira para o comeco.
                setupAdapter()
                if (!isFromCache && !didInitialScrollToTop) {
                    didInitialScrollToTop = true
                    binding.mediaGrid.post {
                        if (isDestroyed || isFinishing || mPath != mMediaPath) return@post
                        // Se o usuario ja rolou enquanto o scan e os thumbnails ainda carregavam,
                        // terminar de carregar NAO pode puxar a grade de volta para o topo.
                        // So reposiciona quando a grade ainda esta no comeco mesmo.
                        val lm = binding.mediaGrid.layoutManager
                            as? androidx.recyclerview.widget.LinearLayoutManager
                        if (lm == null || lm.findFirstVisibleItemPosition() < 1) {
                            binding.mediaGrid.scrollToPosition(0)
                        }
                    }
                }
            }
        }

        if (!isFromCache) {
            mMediaInvalidated = false
            mLastSuccessfulMediaLoadAt = System.currentTimeMillis()
        }

        mLatestMediaId = getLatestMediaId()
        mLatestMediaDateId = getLatestMediaByDateId()
        if (!isFromCache) {
            val mediaToInsert =
                (filteredMedia).filter { it is Medium && it.deletedTS == 0L }.map { it as Medium }
            Thread {
                try {
                    mediaDB.insertAll(mediaToInsert)
                } catch (_: Exception) {
                }
            }.start()
        }
    }

    override fun tryDeleteFiles(fileDirItems: ArrayList<FileDirItem>, skipRecycleBin: Boolean) {
        val filtered = fileDirItems
            .filter { !getIsPathDirectory(it.path) && it.path.isMediaFile() } as ArrayList
        if (filtered.isEmpty()) {
            return
        }

        if (
            config.useRecycleBin
            && !skipRecycleBin
            && !filtered.first().path.startsWith(trashRootPath)
        ) {
            toast(resources.getQuantityString(R.plurals.acao_para_lixeira_qtd, filtered.size, filtered.size))

            val caminhosOtimistas = filtered.map { it.path } as ArrayList<String>
            // SAI DA GRADE AGORA, e a copia para a lixeira segue em background. Num video
            // grande a copia leva segundos (a lixeira privada e outra montagem); antes a grade
            // so era atualizada DEPOIS que a copia terminava, e o item parecia nao sair.
            // Se a copia falhar, o item volta: unmarkRecentlyRemoved + refreshItems.
            removeMediaImmediately(caminhosOtimistas)
            Right100Diag.add("lixeira: " + caminhosOtimistas.size + " item(ns) fora da grade, copiando em background")

            movePathsInRecycleBin(caminhosOtimistas) { moved ->
                if (moved) {
                    // O arquivo ja saiu da pasta (foi movido para a lixeira). O commons ainda roda
                    // para limpar a linha do MediaStore, mas se ele reclamar de um arquivo que nao
                    // existe mais, nao adianta mostrar erro nem deixar de atualizar a grade.
                    deleteFilteredFiles(filtered, alreadyMovedToBin = true)
                } else {
                    // Nao foi para a lixeira: nao pode continuar escondido na grade.
                    unmarkRecentlyRemoved(caminhosOtimistas)
                    Right100Diag.add("lixeira: falhou, devolvendo " + caminhosOtimistas.size + " item(ns) a grade")
                    toast(com.goodwy.commons.R.string.unknown_error_occurred)
                    refreshItems()
                }
            }
        } else {
            toast(resources.getQuantityString(R.plurals.acao_excluindo_qtd, filtered.size, filtered.size))
            deleteFilteredFiles(filtered)
        }
    }

    private fun shouldSkipAuthentication(): Boolean {
        return intent.getBooleanExtra(SKIP_AUTHENTICATION, false)
    }

    private fun deleteFilteredFiles(filtered: ArrayList<FileDirItem>, alreadyMovedToBin: Boolean = false) {
        deleteFiles(filtered) {
            if (!it && !alreadyMovedToBin) {
                toast(com.goodwy.commons.R.string.unknown_error_occurred)
                return@deleteFiles
            }

            // Segunda mensagem da exclusao DEFINITIVA: antes este caminho so falava em caso de
            // erro ("Excluindo..." no inicio, e nada no fim). O caminho da lixeira ja confirma
            // dentro de movePathsInRecycleBin, por isso alreadyMovedToBin fica de fora.
            if (!alreadyMovedToBin) {
                com.goodwy.gallery.extensions.Right100Toast.mostrar(
                    this,
                    resources.getQuantityString(R.plurals.acao_excluido_qtd, filtered.size, filtered.size)
                )
            }

            val filteredPaths = filtered.asSequence().map { it.path }.toHashSet()

            // Aqui a operação física já confirmou sucesso.
            // Centraliza cache e DiffUtil em uma única atualização.
            removeMediaImmediately(filteredPaths.toList())

            GetMediaAsynctask.invalidateDurationsCache()

            ensureBackgroundThread {
                val useRecycleBin = config.useRecycleBin
                filtered.forEach {
                    if (it.path.startsWith(trashRootPath) || !useRecycleBin) {
                        deleteDBPath(it.path)
                    }
                }
            }

            // UI já será atualizada pelo caller (MediaAdapter.tryDeleteFiles)
            // via removeMediaImmediately() -> updateMedia(). Não precisa atualizar
            // aqui de novo, senão o DiffUtil roda duas vezes.

            // mMedia guarda tambem ThumbnailSection (cabecalhos de agrupamento). Com
            // agrupamento ligado isEmpty() nunca era verdade e a tela ficava aberta numa
            // pasta sem midia ate a varredura seguinte (3 s). Conta so Medium.
            if (mMedia.none { it is Medium }) {
                deleteDirectoryIfEmpty()
                deleteDBDirectory()
                finish()
            }
        }
    }

    fun updateMediaPathAfterRename(oldPath: String, newPath: String) {
        bulkRenameLocally(hashMapOf(oldPath to newPath))
    }

    override fun refreshItems() {
        getMedia(forceRefresh = true)
    }

    fun invalidateMediaFolderCaches(paths: Collection<String>) {
        synchronized(mFolderMediaCache) {
            paths.forEach { path ->
                mFolderMediaCache.remove(path)
                mFolderMediaCacheUpdatedAt.remove(path)
            }
        }

        if (paths.contains(mPath)) {
            mMediaInvalidated = true
            mLastSuccessfulMediaLoadAt = 0L
        }
    }

    override fun removeMediaImmediately(paths: List<String>) {
        val pathSet = paths.toHashSet()
        App.logGesture("removeMediaImmediately called paths=%s mPath=%s mMediaPath=%s mMediaSizeBefore=%d".format(paths, mPath, mMediaPath, mMedia.size))
        // Marca os paths como "recentemente removidos" para impedir que uma varredura
        // do MediaStore anterior à atualização do sistema os reintroduza.
        markRecentlyRemoved(paths)
        // "Sobrou midia?" era perguntado so no caminho da exclusao (deleteFilteredFiles).
        // Mover a ultima midia para outra pasta nao passa por la: a grade ficava vazia e a
        // pasta continuava aberta ate a varredura de 3 s (checkLastMediaChanged). Aqui e o
        // funil por onde TODAS as remocoes passam - excluir, lixeira, mover, esvaziar.
        var ficouSemMidia = false
        synchronized(mediaLock) {
            if (mMediaPath == mPath) {
                val tinhaMidia = mMedia.any { it is Medium }
                mMedia = ArrayList(mMedia.filter { item ->
                    !(item is Medium && pathSet.contains(item.path))
                })
                ficouSemMidia = tinhaMidia && mMedia.none { it is Medium }
            }
        }
        synchronized(mFolderMediaCache) {
            // "Mostrar tudo" usa a entrada global "" (vazia), entao este filtro ja
            // cobre os dois casos. O que faltava era atualizar o timestamp junto:
            // sem isso a entrada continuava "fresca" com o conteudo antigo e valia
            // pelos 5 min do MEDIA_CACHE_TTL_MS - mais que os 3 min do
            // recentlyRemovedPaths - e a foto deletada voltava sozinha.
            mFolderMediaCache[mPath]?.let { cached ->
                mFolderMediaCache[mPath] = ArrayList(cached.filter { item ->
                    !(item is Medium && pathSet.contains(item.path))
                })
            }
            mFolderMediaCacheUpdatedAt[mPath] = System.currentTimeMillis()
            mFolderMtime[mPath] = folderMtimeNow(mPath)
        mFolderNewestFile[mPath] = newestFileInFolder(mPath)}
        // Também limpa do snapshot em disco para não ressurgir ao reabrir o app
        applicationContext.saveMediaSnapshot(mPath, mMedia)
        // Atualizar UI imediatamente com DiffUtil (sem flicker)
        runOnUiThread {
            getMediaAdapter()?.updateMedia(mMedia)
            if (ficouSemMidia && mMediaPath == mPath && !isFinishing && !isDestroyed) {
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "pasta " + mPath + ": ficou sem midia, fechando na hora"
                )
                // isDirEmpty() ja trata cada caso: pasta real fecha, lixeira/favoritos
                // mostram o texto de vazio em vez de fechar a tela.
                isDirEmpty()
            }
        }
        App.logGesture("removeMediaImmediately done mMediaSizeAfter=%d".format(mMedia.size))
        // markRecentlyRemoved() só protege por 30s. Sem isto, a linha antiga no Room
        // (mediaDB) nunca era apagada - getCachedMedia() (usado pelo caminho de
        // atualização forçada do checkLastMediaChanged, a cada 3s) continuava
        // devolvendo-a, e assim que a janela de 30s expirava o item "voltava"
        // sozinho, mesmo já estando na lixeira/apagado de verdade.
        val folderPath = mPath
        val newThumbnailCandidate = mMedia.firstOrNull { it is Medium } as? Medium
        ensureBackgroundThread {
            paths.forEach { path ->
                // A midia saiu de vez: a miniatura e o fundo desfocado dela nao servem mais.
                // Antes ficavam em disco ate' o proximo boot ou ate' esvaziar a lixeira.
                // esquecer() mexe SO' nos arquivos desta midia (prefixo "nome@mtime").
                try {
                    MiniaturaPermanente.esquecer(applicationContext, path)
                } catch (_: Exception) {
                }
                try {
                    mediaDB.deleteMediumPath(path)
                    App.logGesture("mediaDB.deleteMediumPath ok path=$path")
                } catch (e: Exception) {
                    App.logGesture("mediaDB.deleteMediumPath FAILED path=$path error=${e.message}")
                }
            }
            // A capa de uma pasta (directories.thumbnail) é um caminho de arquivo
            // específico, em cache - se justamente esse arquivo for removido e nada
            // atualizar a referência, a pasta passa a apontar pra um arquivo
            // inexistente e mostra o ícone de aviso amarelo até uma varredura
            // completa (que essas otimizações evitam) recalcular a capa sozinha.
            try {
                val currentThumbnail = directoryDB.getDirectoryThumbnail(folderPath)
                if (currentThumbnail != null && pathSet.contains(currentThumbnail)) {
                    if (newThumbnailCandidate != null) {
                        directoryDB.updateDirectoryThumbnail(folderPath, newThumbnailCandidate.path)
                    } else {
                        if (folderPath != RECYCLE_BIN && folderPath != FAVORITES) directoryDB.deleteDirPath(folderPath)
                    }
                    App.logGesture("directoryDB thumbnail refreshed for folder=$folderPath new=${newThumbnailCandidate?.path}")
                }
            } catch (e: Exception) {
                App.logGesture("directoryDB thumbnail refresh FAILED error=${e.message}")
            }
        }
    }

    override fun selectedPaths(paths: ArrayList<String>) {
        Intent().apply {
            putExtra(PICKED_PATHS, paths)
            setResult(RESULT_OK, this)
        }
        finish()
    }

    override fun updateMediaGridDecoration(media: ArrayList<ThumbnailItem>) {
        var currentGridPosition = 0
        media.forEach {
            if (it is Medium) {
                it.gridPosition = currentGridPosition++
            } else if (it is ThumbnailSection) {
                currentGridPosition = 0
            }
        }

        if (binding.mediaGrid.itemDecorationCount > 0) {
            val currentGridDecoration =
                binding.mediaGrid.getItemDecorationAt(0) as GridSpacingItemDecoration
            currentGridDecoration.items = media
        }
    }

    private fun setAsDefaultFolder() {
        config.defaultFolder = mPath
        refreshMenuItems()
    }

    private fun unsetAsDefaultFolder() {
        config.defaultFolder = ""
        refreshMenuItems()
    }

    private fun setupTabsColor() {
        val tabBackground = when {
            isDynamicTheme() && !isSystemInDarkMode() -> getProperBackgroundColor()
            isLightTheme() -> resources.getColor(R.color.tab_background_light)
            isGrayTheme() -> resources.getColor(R.color.tab_background_gray)
            isDarkTheme() -> resources.getColor(R.color.tab_background_dark)
            isBlackTheme() -> resources.getColor(R.color.tab_background_black)
            else -> getSurfaceColor().adjustAlpha(0.95f)
        }
        binding.mainTopTabsBackground.backgroundTintList = ColorStateList.valueOf(tabBackground)
        binding.groupButton.backgroundTintList = ColorStateList.valueOf(tabBackground)
        binding.groupButton.setColorFilter(getProperTextColor())

        val useSurfaceColor = isDynamicTheme() && !isSystemInDarkMode()
        val backgroundColor = if (useSurfaceColor) getSurfaceColor() else getProperBackgroundColor()
        binding.mainTopTabsHolder.setSelectedTabIndicatorColor(backgroundColor)
        binding.mainTopTabsHolder.setTabTextColors(getProperTextColor(), getProperPrimaryColor())
    }

    private fun setupTabs() {
        binding.mainTopTabsHolder.removeAllTabs()
        val pathToUse = mPath.ifEmpty { SHOW_ALL }
        val currGrouping = config.getFolderGrouping(pathToUse)
        val tabType = getTabType(currGrouping)
        if (tabType != 0 && !config.scrollHorizontally && !config.hideGroupingBar) {
            binding.mainTopTabsContainer.beVisible()
            binding.groupButton.beGoneIf(config.hideGroupingButton)
            tabsList.forEachIndexed { index, _ ->
                val tab = binding.mainTopTabsHolder.newTab().setText(getTabLabel(index, tabType))
                tab.contentDescription = getTabLabel(index, tabType)
                binding.mainTopTabsHolder.addTab(tab, index)
                binding.mainTopTabsHolder.setTabTextColors(getProperTextColor(),
                    getProperPrimaryColor())
            }

            binding.mainTopTabsHolder.onTabSelectionChanged(
                tabUnselectedAction = {
                    it.icon?.applyColorFilter(getProperTextColor())
                    it.icon?.alpha = 220 // max 255
                },
                tabSelectedAction = {
                    it.icon?.applyColorFilter(getProperPrimaryColor())
                    it.icon?.alpha = 220 // max 255
                    getMediaAdapter()?.finishActMode()
                    toggleGroup(getTabGroupBy(it.position, tabType), pathToUse, currGrouping)
                }
            )

            binding.mainTopTabsHolder.selectTab(binding.mainTopTabsHolder.getTabAt(getDefaultTab(currGrouping)))

            binding.groupButton.setOnClickListener { showGroupByDialog() }
        } else binding.mainTopTabsContainer.beGone()
    }

    private fun getTabType(currGrouping: Int): Int {
        return when {
            currGrouping and GROUP_BY_LAST_MODIFIED_YEARLY != 0 || currGrouping and GROUP_BY_LAST_MODIFIED_MONTHLY != 0 ||
                currGrouping and GROUP_BY_LAST_MODIFIED_DAILY != 0 || currGrouping and GROUP_BY_LAST_MODIFIED_NONE != 0-> 1
            currGrouping and GROUP_BY_DATE_TAKEN_YEARLY != 0 || currGrouping and GROUP_BY_DATE_TAKEN_MONTHLY != 0 ||
                currGrouping and GROUP_BY_DATE_TAKEN_DAILY != 0 || currGrouping and GROUP_BY_DATE_TAKEN_NONE != 0-> 2
            currGrouping and GROUP_BY_FILE_TYPE != 0 || currGrouping and GROUP_BY_EXTENSION != 0 ||
                currGrouping and GROUP_BY_FOLDER != 0 || currGrouping and GROUP_BY_OTHER_NONE != 0-> 3
            else -> 0
        }
    }

    private fun getDefaultTab(currGrouping: Int): Int {
        return when {
            currGrouping and GROUP_BY_LAST_MODIFIED_YEARLY != 0 ||
                currGrouping and GROUP_BY_DATE_TAKEN_YEARLY != 0 ||
                    currGrouping and GROUP_BY_FILE_TYPE != 0 -> 0
            currGrouping and GROUP_BY_LAST_MODIFIED_MONTHLY != 0 ||
                currGrouping and GROUP_BY_DATE_TAKEN_MONTHLY != 0 ||
                    currGrouping and GROUP_BY_EXTENSION != 0 -> 1
            currGrouping and GROUP_BY_LAST_MODIFIED_DAILY != 0 ||
                currGrouping and GROUP_BY_DATE_TAKEN_DAILY != 0 ||
                    currGrouping and GROUP_BY_FOLDER != 0 -> 2
            else -> 3
        }
    }

    private fun getTabLabel(position: Int, tabType: Int): String {
        val stringId = if (tabType == 3) {
            when (position) {
                0 -> R.string.by_file_type
                1 -> R.string.by_extension
                2 -> R.string.by_folder
                else -> com.goodwy.strings.R.string.all_g
            }
        } else {
            when (position) {
                0 -> R.string.years
                1 -> R.string.months
                2 -> R.string.days
                else -> com.goodwy.strings.R.string.all_g
            }
        }

        return resources.getString(stringId)
    }

    private fun getTabGroupBy(position: Int, tabType: Int): Int {
        val stringId = when (tabType) {
            1 -> {
                when (position) {
                    0 -> GROUP_BY_LAST_MODIFIED_YEARLY
                    1 -> GROUP_BY_LAST_MODIFIED_MONTHLY
                    2 -> GROUP_BY_LAST_MODIFIED_DAILY
                    else -> GROUP_BY_LAST_MODIFIED_NONE
                }
            }
            2 -> {
                when (position) {
                    0 -> GROUP_BY_DATE_TAKEN_YEARLY
                    1 -> GROUP_BY_DATE_TAKEN_MONTHLY
                    2 -> GROUP_BY_DATE_TAKEN_DAILY
                    else -> GROUP_BY_DATE_TAKEN_NONE
                }
            }
            3 -> {
                when (position) {
                    0 -> GROUP_BY_FILE_TYPE
                    1 -> GROUP_BY_EXTENSION
                    2 -> GROUP_BY_FOLDER
                    else -> GROUP_BY_OTHER_NONE
                }
            }
            else -> GROUP_BY_NONE
        }

        return stringId
    }

    private fun toggleGroup(groupBy: Int, path: String, currGrouping: Int) {
        var groupNew = groupBy
        if (currGrouping and GROUP_DESCENDING != 0) groupNew = groupNew or GROUP_DESCENDING
        if (currGrouping and GROUP_SHOW_FILE_COUNT != 0) groupNew = groupNew or GROUP_SHOW_FILE_COUNT

        if (config.hasCustomGrouping(path)) {
            config.saveFolderGrouping(path, groupNew)
        } else {
            config.removeFolderGrouping(path)
            config.groupBy = groupNew
        }

        mLoadedInitialPhotos = false
//        binding.mediaGrid.adapter = null
        getMedia()
    }

    // Goodwy
    private fun setupKeyboardListener() {
        binding.root.viewTreeObserver.addOnGlobalLayoutListener {
            val rootView = binding.root
            val displayMetrics = resources.displayMetrics
            val screenHeight = displayMetrics.heightPixels

            // We obtain the height of the visible area
            val rect = android.graphics.Rect()
            rootView.getWindowVisibleDisplayFrame(rect)

            // Calculate the height of the invisible area (potentially the keyboard)
            val heightDiff = screenHeight - rect.bottom

            val isKeyboardVisible = heightDiff > 200.dpToPx(this)

            if (wasKeyboardVisible && !isKeyboardVisible) {
                // The keyboard has just disappeared.
                onKeyboardHidden()
            }

            wasKeyboardVisible = isKeyboardVisible
        }
    }

    private fun onKeyboardHidden() {
        if (config.scrollHorizontally) {
            recreateLayoutManager()
        }
    }

    private fun recreateLayoutManager() {
        if (config.scrollHorizontally) {
            val oldAdapter = binding.mediaGrid.adapter
            val scrollPosition = (binding.mediaGrid.layoutManager as? GridLayoutManager)?.findFirstVisibleItemPosition() ?: 0

            // Save the adapter
            binding.mediaGrid.adapter = null

            // Creating a new layoutManager
            val newLayoutManager = MyGridLayoutManager(this, config.mediaColumnCnt).apply {
                orientation = RecyclerView.HORIZONTAL
                spanCount = config.mediaColumnCnt
            }

            binding.mediaGrid.layoutManager = newLayoutManager
            binding.mediaGrid.adapter = oldAdapter
            binding.mediaGrid.scrollToPosition(scrollPosition)
        }
    }
}

// Ultima pasta em que ja pedimos indexacao de arquivo criado por fora do app.
private var right100UltimoRescan: String = ""

// Quantas vezes ja reabrimos a lixeira por ela estar vazia apenas no instante da copia.
private var lixeiraVaziaTentativas: Int = 0

// Quantas vezes a lixeira ja recusou uma lista vinda do cache.
private var lixeiraCacheIgnorado: Int = 0

// Ate quando uma varredura vazia deve ser ignorada (rename aguardando indexacao).
private var renameGuardUntil: Long = 0L

// Renames ainda nao indexados pelo MediaStore: caminho antigo -> caminho novo.
private val renomeadosRecentes = HashMap<String, String>()
