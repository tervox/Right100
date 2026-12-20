package com.goodwy.gallery.activities

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.database.ContentObserver
import android.graphics.drawable.Animatable
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.MediaStore.Images
import android.provider.MediaStore.Video
import android.speech.RecognizerIntent
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.children
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.goodwy.commons.dialogs.CreateNewFolderDialog
import com.goodwy.commons.dialogs.FilePickerDialog
import com.goodwy.commons.dialogs.RadioGroupDialog
import com.goodwy.commons.extensions.*
import com.goodwy.commons.helpers.*
import com.goodwy.commons.models.FileDirItem
import com.goodwy.commons.models.RadioItem
import com.goodwy.commons.views.MyGridLayoutManager
import com.goodwy.commons.views.MyRecyclerView
import com.goodwy.gallery.BuildConfig
import com.goodwy.gallery.R
import com.goodwy.gallery.adapters.DirectoryAdapter
import com.goodwy.gallery.databases.GalleryDatabase
import com.goodwy.gallery.databinding.ActivityMainBinding
import com.goodwy.gallery.dialogs.ChangeSortingDialog
import com.goodwy.gallery.dialogs.ChangeViewTypeDialog
import com.goodwy.gallery.dialogs.FilterMediaDialog
import com.goodwy.gallery.dialogs.GrantAllFilesDialog
import com.goodwy.gallery.extensions.*
import com.goodwy.gallery.helpers.*
import com.goodwy.gallery.interfaces.DirectoryOperationsListener
import com.goodwy.gallery.jobs.NewPhotoFetcher
import com.goodwy.gallery.models.Directory
import com.goodwy.gallery.models.Medium
import com.google.android.material.appbar.AppBarLayout
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.Objects

class MainActivity : SimpleActivity(), DirectoryOperationsListener {
    override var isSearchBarEnabled = true

    companion object {
        private const val PICK_MEDIA = 2
        private const val PICK_WALLPAPER = 3
        private const val LAST_MEDIA_CHECK_PERIOD = 3000L
        private const val WHATS_NEW_PREFS = "right100_whats_new"
        private const val WHATS_NEW_ROUND_KEY = "round11_dont_show"
    }

    private var mIsPickImageIntent = false
    private var mIsPickVideoIntent = false
    private var mIsGetImageContentIntent = false
    private var mIsGetVideoContentIntent = false
    private var mIsGetAnyContentIntent = false
    private var mIsSetWallpaperIntent = false
    private var mAllowPickingMultiple = false
    private var mIsThirdPartyIntent = false
    @Volatile private var mIsGettingDirs = false
    private var mLoadedInitialPhotos = false
    @Volatile private var mShouldStopFetching = false
    private var mWasDefaultFolderChecked = false
    private var mWasMediaManagementPromptShown = false
    private var mLatestMediaId = 0L
    private var mLatestMediaDateId = 0L

    // used at "Group direct subfolders" for navigation
    private var mCurrentPathPrefix = ""

    // used at "Group direct subfolders" for navigating Up with the back button
    private var mOpenedSubfolders = arrayListOf("")

    private var mDateFormat = ""
    private var mTimeFormat = ""
    private var mLastMediaHandler = Handler()
    private var mTempShowHiddenHandler = Handler()
    private val mWhatsNewHandler = Handler(Looper.getMainLooper())
    private var mWhatsNewShownForSession = false
    private var mZoomListener: MyRecyclerView.MyZoomListener? = null
    private var mLastMediaFetcher: MediaFetcher? = null
    private var mDirs = ArrayList<Directory>()
    private val mEmptyScanCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var mDirsIgnoringSearch = ArrayList<Directory>()

    // Observer que detecta novas mídias automaticamente sem recarregar tudo
    private var mMediaStoreObserver: ContentObserver? = null
    private val mMediaObserverHandler = Handler(Looper.getMainLooper())
    private var mMediaStoreDirty = false
    private val mRefreshHandler = Handler(Looper.getMainLooper())

    // Recarrega as pastas quando o MediaStore avisa de mudanca. Antes o aviso era DESCARTADO
    // (flag limpo antes de checar) se uma varredura ja estava rodando ou se a janela estava sem
    // foco; como a nova midia costuma gerar varios avisos seguidos, o ultimo caia no meio da
    // varredura e a lista ficava desatualizada. Agora ele tenta de novo ate conseguir.
    // Varredura completa em andamento (diferente de mIsGettingDirs, que so cobre a leitura do cache).
    // Antes, QUALQUER aviso de mudanca chamava getDirectories() no meio de uma varredura, o que
    // a interrompia e recomecava do zero: com avisos seguidos (apagar/mover varios arquivos) ela
    // nunca terminava, as pastas vazias nao saiam e as novas nao entravam.
    @Volatile private var mScanRunning = false
    @Volatile private var mScanGeneration = 0
    @Volatile private var mScanStartedAt = 0L
    // Evita repetir a varredura completa em cada retorno à tela principal.
    // Mudanças reais continuam sendo tratadas pelo observer e pela checagem periódica.
    @Volatile private var mLastCompletedScanAt = 0L


    // true enquanto um puxao-para-atualizar espera a varredura terminar, para o
    // indicador do SwipeRefreshLayout nao ficar girando sem resposta alguma.
    @Volatile private var mPendingSwipeRefresh = false
    // Linha base da checagem periodica ja foi tirada? Enquanto nao, a checagem apenas a tira
    // (antes comparava com zero e achava "mudou" a cada 3 s, recomecando a varredura sem parar).
    @Volatile private var mBaselineReady = false
    // Pastas (com midia) que o MediaStore tinha na ultima varredura completa: se nao mudaram, nao
    // ha pasta nova para descobrir e a descoberta (cara) e pulada.
    private var mLastFolderKeys: Set<String>? = null
    @Volatile private var mRescanPending = false
    // Momento e geração do MediaStore quando o app saiu da tela.
    private var mPausedAt = 0L
    private var mPausedGeneration = -1L

    // Contador do Android que muda a cada inserção/edição/remoção de mídia
    // (Android 11+). Consultar é instantâneo, não percorre arquivos.
    private fun currentMediaGeneration(): Long {
        if (android.os.Build.VERSION.SDK_INT < 30) return -1L
        return try {
            MediaStore.getExternalVolumeNames(this).sumOf { MediaStore.getGeneration(this, it) }
        } catch (_: Exception) {
            -1L
        }
    }
    private var mScanSignature = ""
    // Resumo de cada pasta (ver resumoDaPasta): so muda quando a lista de midias muda.
    private val mFolderMtimes = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // Resumo de uma pasta feito SO com a lista do MediaStore, lida no inicio da varredura.
    // Quantidade, soma dos IDs e dos tamanhos e a data mais nova: apagar, trocar ou acrescentar
    // uma midia muda pelo menos um desses valores. Nao le o disco arquivo por arquivo.
    private fun resumoDaPasta(lista: List<Medium>?): Long {
        if (lista == null) return 1L shl 40
        var ids = 0L
        var tamanhos = 0L
        var modificado = 0L
        for (item in lista) {
            ids += item.mediaStoreId
            tamanhos += item.size
            if (item.modified > modificado) modificado = item.modified
        }
        val texto = "${lista.size}|$ids|$tamanhos|$modificado"
        return (texto.hashCode().toLong() and 0xFFFFFFFFL) or (1L shl 40)
    }

    // Guarda as datas das pastas e as chaves do MediaStore entre sessoes.
    // Sem isso, ao reiniciar o processo, o mapa comeca vazio e todas as pastas
    // voltam a ser percorridas, mesmo que nada tenha mudado.
    private fun loadPersistentFolderScanCache() {
        try {
            val prefs = getSharedPreferences(
                "right100_folder_scan_cache",
                MODE_PRIVATE
            )

            mScanSignature = prefs.getString("signature", "") ?: ""

            val savedMtimes = org.json.JSONObject(
                prefs.getString("folder_mtimes", "{}") ?: "{}"
            )
            val iterator = savedMtimes.keys()
            while (iterator.hasNext()) {
                val path = iterator.next()
                val mtime = savedMtimes.optLong(path, 0L)
                if (path.startsWith("/") && mtime > 0L) {
                    mFolderMtimes[path] = mtime
                }
            }

            val savedKeys = org.json.JSONArray(
                prefs.getString("folder_keys", "[]") ?: "[]"
            )
            val keys = HashSet<String>()
            for (i in 0 until savedKeys.length()) {
                val path = savedKeys.optString(i, "")
                if (path.isNotEmpty()) keys.add(path)
            }
            mLastFolderKeys = if (keys.isEmpty()) null else keys

            com.goodwy.gallery.extensions.Right100Diag.add(
                "principal: cache persistente carregado pastas=" +
                    mFolderMtimes.size + " chaves=" + (mLastFolderKeys?.size ?: 0)
            )
        } catch (e: Exception) {
            mFolderMtimes.clear()
            mLastFolderKeys = null
            mScanSignature = ""
            com.goodwy.gallery.extensions.Right100Diag.add(
                "principal: cache persistente indisponivel: " + e.message
            )
        }
    }

    private fun savePersistentFolderScanCache() {
        try {
            val savedMtimes = org.json.JSONObject()
            mFolderMtimes.forEach { (path, mtime) ->
                if (path.startsWith("/") && mtime > 0L) {
                    savedMtimes.put(path, mtime)
                }
            }

            val savedKeys = org.json.JSONArray()
            mLastFolderKeys?.sorted()?.forEach { savedKeys.put(it) }

            getSharedPreferences(
                "right100_folder_scan_cache",
                MODE_PRIVATE
            ).edit()
                .putString("signature", mScanSignature)
                .putString("folder_mtimes", savedMtimes.toString())
                .putString("folder_keys", savedKeys.toString())
                .apply()
        } catch (e: Exception) {
            com.goodwy.gallery.extensions.Right100Diag.add(
                "principal: falha ao salvar cache persistente: " + e.message
            )
        }
    }

    private fun isScanBusy() = mIsGettingDirs || mScanRunning

    private val mDirtyRefreshRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || !mMediaStoreDirty) return
            // sem foco: retomado em onWindowFocusChanged
            if (!hasWindowFocus() || mIsThirdPartyIntent) return
            if (isScanBusy()) {
                // Varredura em andamento: nao interrompe; uma nova roda quando ela terminar.
                mRescanPending = true
                return
            }
            mMediaStoreDirty = false
            getDirectories()
            // Depois da varredura, confirma se o sistema ja indexou tudo. MediaStore demora
            // alguns segundos para absorver arquivos criados por OUTRO app; uma unica
            // varredura pode cair no meio da indexacao e mostrar a lista incompleta — sintoma
            // de "abri e demorou pra atualizar" ou update sozinho depois. Reconsulta apos 1,5s.
            mRefreshHandler.postDelayed({
                if (!isFinishing && !isDestroyed && mMediaStoreDirty) getDirectories()
            }, 1500L)
        }
    }

    private var mStoredAnimateGifs = true
    private var mStoredCropThumbnails = true
    private var mStoredScrollHorizontally = true
    private var mStoredTextColor = 0
    private var mStoredPrimaryColor = 0
    private var mStoredStyleString = ""
    private var mStoredHideTopBarWhenScroll = false
    private var isSpeechToTextAvailable = false
    private var wasKeyboardVisible = false

    private val binding by viewBinding(ActivityMainBinding::inflate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        // Recupera o cache de pastas da sessao anterior antes da primeira varredura.
        // Assim, pastas que nao mudaram podem ser reutilizadas mesmo apos fechar o app.
        loadPersistentFolderScanCache()
        appLaunched(BuildConfig.APPLICATION_ID)

        if (savedInstanceState == null) {
            config.temporarilyShowHidden = false
            config.temporarilyShowExcluded = false
            config.tempSkipDeleteConfirmation = false
            config.tempSkipRecycleBin = false
            removeTempFolder()
            checkRecycleBinItems()
            startNewPhotoFetcher()
        }

        mIsPickImageIntent = isPickImageIntent(intent)
        mIsPickVideoIntent = isPickVideoIntent(intent)
        mIsGetImageContentIntent = isGetImageContentIntent(intent)
        mIsGetVideoContentIntent = isGetVideoContentIntent(intent)
        mIsGetAnyContentIntent = isGetAnyContentIntent(intent)
        mIsSetWallpaperIntent = isSetWallpaperIntent(intent)
        mAllowPickingMultiple = intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
        mIsThirdPartyIntent = mIsPickImageIntent
            || mIsPickVideoIntent
            || mIsGetImageContentIntent
            || mIsGetVideoContentIntent
            || mIsGetAnyContentIntent
            || mIsSetWallpaperIntent

        setupOptionsMenu()
        refreshMenuItems()
        binding.mainMenu.updateTitle(getString(R.string.app_launcher_name))
        binding.mainMenu.searchBeVisibleIf(config.showSearchBar)

        val scrollHorizontally = config.scrollHorizontally
        val view = if (scrollHorizontally) binding.directoriesFastscroller else binding.directoriesGrid
        setupEdgeToEdge(
            padBottomImeAndSystem = listOf(view)
        )

        if (config.changeColourTopBar) {
            val useSurfaceColor = isDynamicTheme() && !isSystemInDarkMode()
            setupSearchMenuScrollListener(
                scrollingView = binding.directoriesGrid,
                searchMenu = binding.mainMenu,
                surfaceColor = useSurfaceColor
            )
        }

        // Não pause requests globais do Glide durante o scroll: isso fazia imagens estáticas
        // desaparecerem/reaparecerem e reiniciava decodificações ao voltar para cima. Controle
        // apenas os drawables animados que estão efetivamente visíveis.
        binding.directoriesGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                try {
                    setVisibleGifAnimations(newState == RecyclerView.SCROLL_STATE_IDLE)
                    // O refresh por mudanca de midia agora e feito pelo ContentObserver.
                } catch (_: Exception) {}
            }
        })

        binding.directoriesRefreshLayout.setOnRefreshListener {
            // O return sem mais nada era o bug: o puxao nao fazia nada visivel. O
            // SwipeRefreshLayout continuava girando e nada o desligava enquanto a varredura
            // em andamento nao chegasse ao fim — o usuario puxava, esperava, o indicador
            // sumia e a lista nao tinha mudado.
            binding.directoriesRefreshLayout.isRefreshing = true
            mPendingSwipeRefresh = true
            mFolderMtimes.clear()
            mLastFolderKeys = null
            if (mScanRunning && android.os.SystemClock.elapsedRealtime() - mScanStartedAt < 120_000L) {
                return@setOnRefreshListener
            }
            getDirectories()
        }
        storeStateVariables()

        setupLatestMediaId()

        if (!config.wereFavoritesPinned) {
            config.addPinnedFolders(hashSetOf(FAVORITES))
            config.wereFavoritesPinned = true
        }

        if (!config.wasRecycleBinPinned) {
            config.addPinnedFolders(hashSetOf(RECYCLE_BIN))
            config.wasRecycleBinPinned = true
            config.saveFolderGrouping(SHOW_ALL, GROUP_BY_DATE_TAKEN_DAILY or GROUP_DESCENDING)
        }

        if (!config.wasSVGShowingHandled) {
            config.wasSVGShowingHandled = true
            if (config.filterMedia and TYPE_SVGS == 0) {
                config.filterMedia += TYPE_SVGS
            }
        }

        if (!config.wasSortingByNumericValueAdded) {
            config.wasSortingByNumericValueAdded = true
            config.sorting = config.sorting or SORT_USE_NUMERIC_VALUE
        }

        updateWidgets()
        registerFileUpdateListener()

        binding.directoriesSwitchSearching.setOnClickListener {
            launchSearchActivity()
        }

        // just request the permission, tryLoadGallery will then trigger in onResume
        handleMediaPermissions()

        if (scrollHorizontally) setupKeyboardListener()

        checkWhatsNewDialog()
    }

    private fun handleMediaPermissions(callback: (() -> Unit)? = null) {
        requestMediaPermissions(enableRationale = true) {
            callback?.invoke()
            if (isRPlus() && !mWasMediaManagementPromptShown) {
                mWasMediaManagementPromptShown = true
                handleMediaManagementPrompt { }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        mTempShowHiddenHandler.removeCallbacksAndMessages(null)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) (binding.directoriesGrid.adapter as? com.goodwy.gallery.adapters.DirectoryAdapter)?.retomarAnimacoes()
        if (hasFocus && mMediaStoreDirty) {
            mRefreshHandler.removeCallbacks(mDirtyRefreshRunnable)
            mRefreshHandler.postDelayed(mDirtyRefreshRunnable, 300L)
        }
        if (hasFocus && (mChangedFolders.isNotEmpty() || mNeedFullRefresh)) {
            scheduleFolderFlush()
        }
        if (hasFocus && !mWhatsNewShownForSession) {
            // Permissões e o aviso de gerenciamento de arquivos podem ocupar a janela
            // logo após onCreate. Só exiba a novidade quando esses diálogos terminarem.
            mWhatsNewHandler.removeCallbacksAndMessages(null)
            mWhatsNewHandler.postDelayed({ checkWhatsNewDialog() }, 450L)
        }
    }

    @SuppressLint("UnsafeIntentLaunch")
    override fun onResume() {
        super.onResume()
        updateMenuColors()
        config.isThirdPartyIntent = false
        mDateFormat = config.dateFormat
        mTimeFormat = getTimeFormat()

        refreshMenuItems()
        if (!mWhatsNewShownForSession) {
            mWhatsNewHandler.postDelayed({ checkWhatsNewDialog() }, 900L)
        }

        if (config.needRestart || mStoredHideTopBarWhenScroll != config.hideTopBarWhenScroll) {
            finish()
            startActivity(intent)
            return
        }

        if (mStoredAnimateGifs != config.animateGifs) {
            getRecyclerAdapter()?.updateAnimateGifs(config.animateGifs)
        }

        if (mStoredCropThumbnails != config.cropThumbnails) {
            getRecyclerAdapter()?.updateCropThumbnails(config.cropThumbnails)
        }

        if (mStoredScrollHorizontally != config.scrollHorizontally) {
//            mLoadedInitialPhotos = false
//            binding.directoriesGrid.adapter = null
//            getDirectories()
            finish()
            startActivity(intent)
            return
        }

        if (mStoredTextColor != getProperTextColor()) {
            getRecyclerAdapter()?.updateTextColor(getProperTextColor())
        }

        val primaryColor = getProperPrimaryColor()
        if (mStoredPrimaryColor != primaryColor) {
            getRecyclerAdapter()?.updatePrimaryColor()
        }

        val styleString =
            "${config.folderStyle}${config.showFolderMediaCount}${config.limitFolderTitle}"
        if (mStoredStyleString != styleString) {
            setupAdapter(mDirs, forceRecreate = true)
        }

        if (isDynamicTheme() && !isSystemInDarkMode()) {
            binding.directoriesGrid.setBackgroundColor(getSurfaceColor())
        }

        val accentColor = getProperAccentColor()
        binding.directoriesFastscroller.updateColors(accentColor)
        binding.directoriesRefreshLayout.isEnabled = config.enablePullToRefresh
        getRecyclerAdapter()?.apply {
            dateFormat = config.dateFormat
            timeFormat = getTimeFormat()
        }

        binding.directoriesEmptyPlaceholder.setTextColor(getProperTextColor())
        binding.directoriesEmptyPlaceholder2.setTextColor(primaryColor)
        binding.directoriesSwitchSearching.setTextColor(primaryColor)
        binding.directoriesSwitchSearching.underlineText()
        binding.directoriesEmptyPlaceholder2.bringToFront()

        // Detecta o que mudou enquanto o app estava fora da tela, ANTES do
        // tryLoadGallery(), para que a varredura comece imediatamente.
        if (mPausedAt > 0L && mLastCompletedScanAt > 0L) {
            val generationNow = currentMediaGeneration()
            if (generationNow < 0L || mPausedGeneration < 0L || generationNow != mPausedGeneration) {
                mMediaStoreDirty = true
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "principal: midia mudou com o app fora da tela, varrendo"
                )
            }
            mPausedAt = 0L
            // onPause() cancela a checagem periódica; religa ao voltar.
            if (mLoadedInitialPhotos) {
                mLastMediaHandler.removeCallbacksAndMessages(null)
                checkLastMediaChanged()
            }
        }

        // Esvaziou a lixeira dentro da pasta: a pasta sai da lista neste instante.
        tirarLixeiraVaziaDaLista()
        inserirLixeiraSeCheia()

        if (!binding.mainMenu.isSearchOpen) {
            refreshMenuItems()
            tryLoadGallery()
        }

        if (config.searchAllFilesByDefault) {
            binding.mainMenu.updateHintText(getString(com.goodwy.commons.R.string.search_files))
        } else {
            binding.mainMenu.updateHintText(getString(com.goodwy.commons.R.string.search_folders))
        }

        newAppRecommendation()

        // Registrar observer para detectar novas mídias automaticamente. IMPORTANTE: só marca
        // que precisa atualizar (mMediaStoreDirty) — NÃO recarrega na hora. Antes disso disparava
        // getDirectories() (recarregar TODAS as pastas, incluindo as ~30 capas GIF) direto na
        // callback, a qualquer momento — inclusive por mudanças de OUTROS apps no MediaStore
        // inteiro (WhatsApp, câmera, backup na nuvem etc.), já que notifyForDescendants=true
        // observa QUALQUER foto/vídeo do aparelho, não só os deste app. Isso podia recarregar
        // tudo no meio de um scroll ou toque, em qualquer tela, em momento imprevisível — o que
        // bate com "trava em todo lugar, sem padrão". Agora só recarrega quando a lista de
        // pastas está parada (ver SCROLL_STATE_IDLE no listener acima), nunca no meio de uma
        // interação.
        if (mMediaStoreObserver == null) {
            val observer = object : ContentObserver(mMediaObserverHandler) {
                override fun onChange(selfChange: Boolean) {
                    handleMediaStoreChange(null)
                }

                override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                    handleMediaStoreChange(uri)
                }
            }
            contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer
            )
            contentResolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer
            )
            mMediaStoreObserver = observer
        }
        updateFolderWatchers(mLatestDirs)
    }

    override fun onPause() {
        super.onPause()
        mPausedAt = android.os.SystemClock.elapsedRealtime()
        mPausedGeneration = currentMediaGeneration()
        binding.directoriesRefreshLayout.isRefreshing = false
        mRefreshHandler.removeCallbacksAndMessages(null)
        mIsGettingDirs = false
        storeStateVariables()
        mLastMediaHandler.removeCallbacksAndMessages(null)
        // Desregistrar observer ao sair
        mMediaStoreObserver?.let { contentResolver.unregisterContentObserver(it) }
        mMediaStoreObserver = null
        stopFolderWatchers()
    }

    override fun onStop() {
        super.onStop()

        if (config.temporarilyShowHidden || config.tempSkipDeleteConfirmation || config.temporarilyShowExcluded) {
            mTempShowHiddenHandler.postDelayed({
                config.temporarilyShowHidden = false
                config.temporarilyShowExcluded = false
                config.tempSkipDeleteConfirmation = false
                config.tempSkipRecycleBin = false
            }, SHOW_TEMP_HIDDEN_DURATION)
        } else {
            mTempShowHiddenHandler.removeCallbacksAndMessages(null)
        }
    }

    override fun onDestroy() {
        mWhatsNewHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
        if (!isChangingConfigurations) {
            config.temporarilyShowHidden = false
            config.temporarilyShowExcluded = false
            config.tempSkipDeleteConfirmation = false
            config.tempSkipRecycleBin = false
            mTempShowHiddenHandler.removeCallbacksAndMessages(null)
            removeTempFolder()
            unregisterFileUpdateListener()

            if (!config.showAll) {
                mLastMediaFetcher?.shouldStop = true
                GalleryDatabase.destroyInstance()
            }
        }
    }

    override fun onBackPressedCompat(): Boolean {
        return if (binding.mainMenu.isSearchOpen) {
            binding.mainMenu.closeSearch()
            true
        } else if (config.groupDirectSubfolders) {
            if (mCurrentPathPrefix.isEmpty()) {
                appLockManager.lock()
                false
            } else {
                mOpenedSubfolders.removeAt(mOpenedSubfolders.lastIndex)
                mCurrentPathPrefix = mOpenedSubfolders.last()
                setupAdapter(mDirs)
                true
            }
        } else {
            appLockManager.lock()
            false
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, resultData: Intent?) {
        if (resultCode == RESULT_OK) {
            if (requestCode == PICK_MEDIA && resultData != null) {
                val resultIntent = Intent()
                var resultUri: Uri? = null
                if (mIsThirdPartyIntent) {
                    when {
                        intent.extras?.containsKey(MediaStore.EXTRA_OUTPUT) == true
                            && intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0 -> {
                            resultUri = fillExtraOutput(resultData)
                        }

                        resultData.extras?.containsKey(PICKED_PATHS) == true -> {
                            fillPickedPaths(resultData, resultIntent)
                        }

                        else -> fillIntentPath(resultData, resultIntent)
                    }
                }

                if (resultUri != null) {
                    resultIntent.data = resultUri
                    resultIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                setResult(RESULT_OK, resultIntent)
                finish()
            } else if (requestCode == PICK_WALLPAPER) {
                setResult(RESULT_OK)
                finish()
            } else if (requestCode == REQUEST_CODE_SPEECH_INPUT) {
                if (resultData != null) {
                    val res: ArrayList<String> =
                        resultData.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS) as ArrayList<String>

                    val speechToText =  Objects.requireNonNull(res)[0]
                    if (speechToText.isNotEmpty()) {
                        binding.mainMenu.setText(speechToText)
                    }
                }
            }
        }
        super.onActivityResult(requestCode, resultCode, resultData)
    }

    private fun refreshMenuItems() {
        if (!mIsThirdPartyIntent) {
            binding.mainMenu.requireToolbar().menu.apply {
                if (isNewApp()) {
                    val showAsAction = if (config.hideIconsInMenu) {
                        MenuItem.SHOW_AS_ACTION_NEVER
                    } else {
                        MenuItem.SHOW_AS_ACTION_IF_ROOM
                    }
                    findItem(R.id.sort).setShowAsAction(showAsAction)
                    findItem(R.id.filter).setShowAsAction(showAsAction)
                    findItem(R.id.open_camera).setShowAsAction(showAsAction)
                }
                findItem(R.id.search).isVisible = !config.showSearchBar
                findItem(R.id.column_count).isVisible = config.viewTypeFolders == VIEW_TYPE_GRID
                findItem(R.id.set_as_default_folder).isVisible = config.defaultFolder.isNotEmpty()
                findItem(R.id.open_recycle_bin).isVisible =
                    config.useRecycleBin && !config.showRecycleBinAtFolders
//                findItem(R.id.more_apps_from_us).isVisible = !resources.getBoolean(com.goodwy.commons.R.bool.hide_google_relations)
            }
        }

        binding.mainMenu.requireToolbar().menu.apply {
            findItem(R.id.temporarily_show_hidden).isVisible = !config.shouldShowHidden
            findItem(R.id.stop_showing_hidden).isVisible =
                (!isRPlus() || isExternalStorageManager()) && config.temporarilyShowHidden

            findItem(R.id.temporarily_show_excluded).isVisible = !config.temporarilyShowExcluded
            findItem(R.id.stop_showing_excluded).isVisible = config.temporarilyShowExcluded
        }
    }

    private fun setupOptionsMenu() {
        val menuId = if (mIsThirdPartyIntent) {
            R.menu.menu_main_intent
        } else {
            R.menu.menu_main
        }

        if (baseConfig.useSpeechToText) {
            isSpeechToTextAvailable = isSpeechToTextAvailable()
            binding.mainMenu.showSpeechToText = isSpeechToTextAvailable
        }

        binding.mainMenu.requireToolbar().inflateMenu(menuId)
//        binding.mainMenu.toggleHideOnScroll(!config.scrollHorizontally && config.hideTopBarWhenScroll)
        // Top bar scroll
        val params = binding.mainMenu.layoutParams as AppBarLayout.LayoutParams
        params.scrollFlags = if (!config.scrollHorizontally && config.hideTopBarWhenScroll) {
            AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS
        } else 0
        binding.mainMenu.layoutParams = params
        binding.mainMenu.setupMenu()

        binding.mainMenu.onSearchOpenListener = {
            if (config.searchAllFilesByDefault) {
                launchSearchActivity()
            }
        }

        binding.mainMenu.onSpeechToTextClickListener = {
            speechToText()
        }

        binding.mainMenu.onSearchTextChangedListener = { text ->
            setupAdapter(mDirsIgnoringSearch, text, fromSearch = true)
            binding.directoriesRefreshLayout.isEnabled =
                text.isEmpty() && config.enablePullToRefresh
            binding.directoriesSwitchSearching.beVisibleIf(text.isNotEmpty())
            // Removido binding.mainMenu.clearSearch(): chamado a cada letra, apagava o texto digitado
            // (o campo voltava a vazio e a lista voltava a mostrar tudo). Isto vale tambem para as
            // pesquisas dentro da pasta e de arquivos.
            logSearchTyped(text)
        }

        binding.mainMenu.requireToolbar().setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.search -> launchSearchActivity()
                R.id.show_all -> showAllMedia()
                R.id.sort -> showSortingDialog()
                R.id.filter -> showFilterMediaDialog()
                R.id.open_camera -> launchCamera()
                R.id.change_view_type -> changeViewType()
                R.id.temporarily_show_hidden -> tryToggleTemporarilyShowHidden()
                R.id.stop_showing_hidden -> tryToggleTemporarilyShowHidden()
                R.id.temporarily_show_excluded -> tryToggleTemporarilyShowExcluded()
                R.id.stop_showing_excluded -> tryToggleTemporarilyShowExcluded()
                R.id.create_new_folder -> createNewFolder()
                R.id.open_recycle_bin -> openRecycleBin()
                R.id.column_count -> changeColumnCount()
                R.id.set_as_default_folder -> setAsDefaultFolder()
//                R.id.more_apps_from_us -> launchMoreAppsFromUsIntent()
                R.id.settings -> launchSettings()
                R.id.about -> launchAbout()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    private fun updateMenuColors() {
        val useSurfaceColor = isDynamicTheme() && !isSystemInDarkMode()
        val backgroundColor = if (useSurfaceColor) getSurfaceColor() else getProperBackgroundColor()
        val statusBarColor = if (config.changeColourTopBar) getRequiredStatusBarColor(useSurfaceColor) else backgroundColor
        val scrollingViewOffset = scrollingView?.computeVerticalScrollOffset() ?: 0
        binding.mainMenu.updateColors(statusBarColor, scrollingViewOffset)
    }

    private fun getRecyclerAdapter() = binding.directoriesGrid.adapter as? DirectoryAdapter

    private fun storeStateVariables() {
        mStoredTextColor = getProperTextColor()
        mStoredPrimaryColor = getProperPrimaryColor()
        config.apply {
            mStoredAnimateGifs = animateGifs
            mStoredCropThumbnails = cropThumbnails
            mStoredScrollHorizontally = scrollHorizontally
            mStoredStyleString = "$folderStyle$showFolderMediaCount$limitFolderTitle"
            mStoredHideTopBarWhenScroll = hideTopBarWhenScroll
            needRestart = false
        }
    }

    private fun startNewPhotoFetcher() {
        val photoFetcher = NewPhotoFetcher()
        if (!photoFetcher.isScheduled(applicationContext)) {
            photoFetcher.scheduleJob(applicationContext)
        }
    }

    private fun removeTempFolder() {
        if (config.tempFolderPath.isNotEmpty()) {
            val newFolder = File(config.tempFolderPath)
            if (getDoesFilePathExist(newFolder.absolutePath) && newFolder.isDirectory) {
                if (
                    newFolder.getProperSize(true) == 0L
                    && newFolder.getFileCount(true) == 0
                    && newFolder.list()?.isEmpty() == true
                ) {
                    toast(
                        String.format(
                            getString(com.goodwy.commons.R.string.deleting_folder),
                            config.tempFolderPath
                        ), Toast.LENGTH_LONG
                    )
                    tryDeleteFileDirItem(newFolder.toFileDirItem(applicationContext), true, true)
                }
            }
            config.tempFolderPath = ""
        }
    }

    private fun checkOTGPath() {
        ensureBackgroundThread {
            if (!config.wasOTGHandled && hasPermission(getPermissionToRequest()) && hasOTGConnected() && config.OTGPath.isEmpty()) {
                getStorageDirectories().firstOrNull {
                    it.trimEnd('/') != internalStoragePath
                        && it.trimEnd('/') != sdCardPath
                }?.apply {
                    config.wasOTGHandled = true
                    val otgPath = trimEnd('/')
                    config.OTGPath = otgPath
                    config.addIncludedFolder(otgPath)
                }
            }
        }
    }

    private fun checkDefaultSpamFolders() {
        if (!config.spamFoldersChecked) {
            val spamFolders = arrayListOf(
                "/storage/emulated/0/Android/data/com.facebook.orca/files/stickers"
            )

            val OTGPath = config.OTGPath
            spamFolders.forEach {
                if (getDoesFilePathExist(it, OTGPath)) {
                    config.addExcludedFolder(it)
                }
            }
            config.spamFoldersChecked = true
        }
    }

    private fun tryLoadGallery() {
        // avoid calling anything right after granting the permission, it will be called from onResume()
        val wasMissingPermission =
            config.appRunCount == 1 && !hasAllPermissions(getPermissionsToRequest())
        handleMediaPermissions {
            if (wasMissingPermission) {
                return@handleMediaPermissions
            }

            if (!mWasDefaultFolderChecked) {
                openDefaultFolder()
                mWasDefaultFolderChecked = true
            }

            checkOTGPath()
            checkDefaultSpamFolders()

            if (config.showAll) {
                showAllMedia()
            } else if (mScanRunning && android.os.SystemClock.elapsedRealtime() - mScanStartedAt < 120_000L) {
                // A varredura em andamento entrega a lista COMPLETA de pastas - nao ha motivo
                // para enfileirar outra atras dela. Era esta linha que produzia o laco do
                // diagnostico: 4 varreduras completas em 40 s, todas iniciadas por tryLoadGallery.
                // Nada fica adiado: entrar no app continua disparando a varredura na hora.
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "principal: varredura extra nao enfileirada (a atual entrega a lista completa)"
                )
            } else if (mLastCompletedScanAt > 0L && !mMediaStoreDirty) {
                // A lista já foi carregada nesta sessão. O ContentObserver e a
                // checagem periódica detectam mudanças; atualizar manualmente
                // continua chamando getDirectories() diretamente.
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "principal: varredura omitida no onResume (lista já carregada)"
                )
            } else {
                getDirectories()
            }

            setupLayoutManager()
        }
    }

    private fun getDirectories() {
        // Varredura ja em andamento: nao inicia outra por cima. Quando a atual terminar,
        // a lista e atualizada de novo (mRescanPending).
        if (mIsGettingDirs || (mScanRunning && android.os.SystemClock.elapsedRealtime() - mScanStartedAt < 120_000L)) {
            mRescanPending = true
            return
        }

        mIsGettingDirs = true
        // Puxar para atualizar ou voltar ao app: lixeira esvaziada sai e lixeira com itens entra, na hora.
        tirarLixeiraVaziaDaLista()
        inserirLixeiraSeCheia()
        mMediaStoreDirty = false
        mShouldStopFetching = false
        mScanRunning = true
        mScanStartedAt = android.os.SystemClock.elapsedRealtime()
        mScanGeneration++
        com.goodwy.gallery.extensions.Right100Diag.add("principal: varredura completa INICIO #" + mScanGeneration)
        com.goodwy.gallery.extensions.Right100Diag.add("principal: iniciada por " + Throwable().stackTrace.drop(1).take(5).joinToString(" < ") { it.methodName })
        // Se algo que muda o resultado da varredura mudou (filtros, ocultos, excluidas...), as
        // datas guardadas das pastas deixam de valer.
        val signature = "${config.filterMedia}|${config.shouldShowHidden}|${config.temporarilyShowExcluded}|" +
            "${config.excludedFolders.hashCode()}|${config.includedFolders.hashCode()}|" +
            "${config.directorySorting}|${config.showFolderSize}|${config.groupDirectSubfolders}"
        if (signature != mScanSignature) {
            mScanSignature = signature
            mFolderMtimes.clear()
            mLastFolderKeys = null
        }
        // Linha base da checagem periodica: tirada no INICIO da varredura. Antes ela era tirada
        // so no onCreate (ids) e nunca (total), entao a primeira checagem sempre via "mudou" e
        // a checagem parava de rodar; qualquer midia nova depois disso nao era percebida.
        ensureBackgroundThread { captureBaseline() }
        val getImages = mIsPickImageIntent || mIsGetImageContentIntent
        val getVideos = mIsPickVideoIntent || mIsGetVideoContentIntent

        try {
            val geracaoDaVarredura = mScanGeneration
            getCachedDirectories(getVideos && !getImages, getImages && !getVideos) {
                gotDirectories(addTempFolderIfNeeded(it), geracaoDaVarredura)
            }
        } catch (e: Exception) {
            mIsGettingDirs = false
            mScanRunning = false
            throw e
        }
    }

    private fun launchSearchActivity() {
        hideKeyboard()
        Intent(this, SearchActivity::class.java).apply {
            startActivity(this)
        }

        binding.mainMenu.postDelayed({
            binding.mainMenu.closeSearch()
        }, 500)
    }

    private fun showSortingDialog() {
        ChangeSortingDialog(this, true, false) {
            binding.directoriesGrid.adapter = null
            if (config.directorySorting and SORT_BY_DATE_MODIFIED != 0 || config.directorySorting and SORT_BY_DATE_TAKEN != 0) {
                getDirectories()
            } else {
                ensureBackgroundThread {
                    gotDirectories(getCurrentlyDisplayedDirs())
                }
            }

            getRecyclerAdapter()?.directorySorting = config.directorySorting
        }
    }

    private fun showFilterMediaDialog() {
        FilterMediaDialog(this) {
            mShouldStopFetching = true
            binding.directoriesRefreshLayout.isRefreshing = true
            binding.directoriesGrid.adapter = null
            getDirectories()
        }
    }

    private fun showAllMedia() {
        config.showAll = true
        Intent(this, MediaActivity::class.java).apply {
            putExtra(DIRECTORY, "")

            if (mIsThirdPartyIntent) {
                handleMediaIntent(this)
            } else {
                hideKeyboard()
                startActivity(this)
                finish()
            }
        }
    }

    private fun changeViewType() {
        ChangeViewTypeDialog(this, true) {
            refreshMenuItems()
            setupLayoutManager()
            binding.directoriesGrid.adapter = null
            setupAdapter(getRecyclerAdapter()?.dirs ?: mDirs)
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
        binding.directoriesGrid.adapter = null
        getDirectories()
        refreshMenuItems()
    }

    private fun tryToggleTemporarilyShowExcluded() {
        if (config.temporarilyShowExcluded) {
            toggleTemporarilyShowExcluded(false)
        } else {
            handleExcludedFolderPasswordProtection {
                toggleTemporarilyShowExcluded(true)
            }
        }
    }

    private fun toggleTemporarilyShowExcluded(show: Boolean) {
        mLoadedInitialPhotos = false
        config.temporarilyShowExcluded = show
        binding.directoriesGrid.adapter = null
        getDirectories()
        refreshMenuItems()
    }

    override fun deleteFolders(folders: ArrayList<File>) {
        val fileDirItems = folders
            .asSequence()
            .filter { it.isDirectory }
            .map { FileDirItem(it.absolutePath, it.name, true) }
            .toMutableList() as ArrayList<FileDirItem>

        when {
            fileDirItems.isEmpty() -> return
            fileDirItems.size == 1 -> {
                try {
                    toast(
                        String.format(
                            getString(com.goodwy.commons.R.string.deleting_folder),
                            fileDirItems.first().name
                        )
                    )
                } catch (e: Exception) {
                    showErrorToast(e)
                }
            }

            else -> {
                val baseString = if (config.useRecycleBin && !config.tempSkipRecycleBin) {
                    com.goodwy.commons.R.plurals.moving_items_into_bin
                } else {
                    com.goodwy.commons.R.plurals.delete_items
                }

                toast(
                    msg = resources.getQuantityString(
                        baseString, fileDirItems.size, fileDirItems.size
                    )
                )
            }
        }

        val itemsToDelete = ArrayList<FileDirItem>()
        val filter = config.filterMedia
        val showHidden = config.shouldShowHidden
        fileDirItems.filter { it.isDirectory }.forEach {
            val files = File(it.path).listFiles()
            files?.filter {
                it.absolutePath.isMediaFile()
                    && (showHidden || !it.name.startsWith('.'))
                    && ((it.isImageFast() && filter and TYPE_IMAGES != 0)
                    || (it.isVideoFast() && filter and TYPE_VIDEOS != 0)
                    || (it.isGif() && filter and TYPE_GIFS != 0)
                    || (it.isRawFast() && filter and TYPE_RAWS != 0)
                    || (it.isSvg() && filter and TYPE_SVGS != 0))
            }?.mapTo(itemsToDelete) { it.toFileDirItem(applicationContext) }
        }

        if (config.useRecycleBin && !config.tempSkipRecycleBin) {
            val pathsToDelete = ArrayList<String>()
            itemsToDelete.mapTo(pathsToDelete) { it.path }

            movePathsInRecycleBin(pathsToDelete) {
                if (it) {
                    deleteFilteredFileDirItems(itemsToDelete, folders)
                } else {
                    toast(com.goodwy.commons.R.string.unknown_error_occurred)
                }
            }
        } else {
            deleteFilteredFileDirItems(itemsToDelete, folders)
        }
    }

    private fun deleteFilteredFileDirItems(
        fileDirItems: ArrayList<FileDirItem>,
        folders: ArrayList<File>
    ) {
        val OTGPath = config.OTGPath
        deleteFiles(fileDirItems) {
            runOnUiThread {
                refreshItems()
            }

            ensureBackgroundThread {
                folders.filter { !getDoesFilePathExist(it.absolutePath, OTGPath) }.forEach {
                    directoryDB.deleteDirPath(it.absolutePath)
                }

                if (config.deleteEmptyFolders) {
                    folders.filter {
                        !it.absolutePath.isDownloadsFolder()
                            && it.isDirectory
                            && it.toFileDirItem(this).getProperFileCount(this, true) == 0
                    }
                        .forEach {
                            tryDeleteFileDirItem(it.toFileDirItem(this), true, true)
                        }
                }
            }
        }
    }

    private fun setupLayoutManager() {
        if (config.viewTypeFolders == VIEW_TYPE_GRID) {
            setupGridLayoutManager()
        } else {
            setupListLayoutManager()
        }

        (binding.directoriesRefreshLayout.layoutParams as RelativeLayout.LayoutParams)
            .addRule(RelativeLayout.BELOW, R.id.directories_switch_searching)
    }

    private fun setupGridLayoutManager() {
        val layoutManager = binding.directoriesGrid.layoutManager as MyGridLayoutManager
        if (config.scrollHorizontally) {
            layoutManager.orientation = RecyclerView.HORIZONTAL
            binding.directoriesRefreshLayout.layoutParams =
                RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
        } else {
            binding.directoriesRefreshLayout.layoutParams =
                RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
        }

        layoutManager.spanCount = config.dirColumnCnt
    }

    private fun setupListLayoutManager() {
        val layoutManager = binding.directoriesGrid.layoutManager as MyGridLayoutManager
        layoutManager.spanCount = 1
        layoutManager.orientation = RecyclerView.VERTICAL
        binding.directoriesRefreshLayout.layoutParams = RelativeLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        mZoomListener = null
    }

    private fun initZoomListener() {
        if (config.viewTypeFolders == VIEW_TYPE_GRID) {
            val layoutManager = binding.directoriesGrid.layoutManager as MyGridLayoutManager
            mZoomListener = object : MyRecyclerView.MyZoomListener {
                override fun zoomIn() {
                    if (layoutManager.spanCount > 1) {
                        reduceColumnCount()
                        getRecyclerAdapter()?.finishActMode()
                    }
                }

                override fun zoomOut() {
                    if (layoutManager.spanCount < MAX_COLUMN_COUNT) {
                        increaseColumnCount()
                        getRecyclerAdapter()?.finishActMode()
                    }
                }
            }
        } else {
            mZoomListener = null
        }
    }

    private fun createNewFolder() {
        FilePickerDialog(this, internalStoragePath, false, config.shouldShowHidden, false, true) {
            CreateNewFolderDialog(this, it) {
                config.tempFolderPath = it
                ensureBackgroundThread {
                    gotDirectories(addTempFolderIfNeeded(getCurrentlyDisplayedDirs()))
                }
            }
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

        val currentColumnCount =
            (binding.directoriesGrid.layoutManager as MyGridLayoutManager).spanCount
        RadioGroupDialog(this, items, currentColumnCount, com.goodwy.commons.R.string.column_count) {
            val newColumnCount = it as Int
            if (currentColumnCount != newColumnCount) {
                config.dirColumnCnt = newColumnCount
                columnCountChanged()
            }
        }
    }

    private fun increaseColumnCount() {
        config.dirColumnCnt += 1
        columnCountChanged()
    }

    private fun reduceColumnCount() {
        config.dirColumnCnt -= 1
        columnCountChanged()
    }

    private fun columnCountChanged() {
        (binding.directoriesGrid.layoutManager as MyGridLayoutManager).spanCount =
            config.dirColumnCnt
        refreshMenuItems()
        getRecyclerAdapter()?.apply {
            notifyItemRangeChanged(0, dirs.size)
        }
    }

    private fun isPickImageIntent(intent: Intent): Boolean {
        return isPickIntent(intent) && (hasImageContentData(intent) || isImageType(intent))
    }

    private fun isPickVideoIntent(intent: Intent): Boolean {
        return isPickIntent(intent) && (hasVideoContentData(intent) || isVideoType(intent))
    }

    private fun isPickIntent(intent: Intent): Boolean {
        return intent.action == Intent.ACTION_PICK
    }

    private fun isGetContentIntent(intent: Intent): Boolean {
        return intent.action == Intent.ACTION_GET_CONTENT && intent.type != null
    }

    private fun anyExtraMimeTypeStartingWith(intent: Intent, mimeTypePrefix: String): Boolean {
        return intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
            ?.any { it.startsWith(mimeTypePrefix) } == true
    }

    private fun isGetImageContentIntent(intent: Intent): Boolean {
        return isGetContentIntent(intent)
            && (intent.type!!.startsWith("image/")
            || intent.type == Images.Media.CONTENT_TYPE
            || anyExtraMimeTypeStartingWith(intent, "image/"))
    }

    private fun isGetVideoContentIntent(intent: Intent): Boolean {
        return isGetContentIntent(intent)
            && (intent.type!!.startsWith("video/")
            || intent.type == Video.Media.CONTENT_TYPE
            || anyExtraMimeTypeStartingWith(intent, "video/"))
    }

    private fun isGetAnyContentIntent(intent: Intent): Boolean {
        return isGetContentIntent(intent) && intent.type == "*/*"
    }

    private fun isSetWallpaperIntent(intent: Intent?): Boolean {
        return intent?.action == Intent.ACTION_SET_WALLPAPER
    }

    private fun hasImageContentData(intent: Intent): Boolean {
        return intent.data == Images.Media.EXTERNAL_CONTENT_URI
            || intent.data == Images.Media.INTERNAL_CONTENT_URI
    }

    private fun hasVideoContentData(intent: Intent): Boolean {
        return intent.data == Video.Media.EXTERNAL_CONTENT_URI
            || intent.data == Video.Media.INTERNAL_CONTENT_URI
    }

    private fun isImageType(intent: Intent): Boolean {
        return (intent.type?.startsWith("image/") == true
            || intent.type == Images.Media.CONTENT_TYPE)
    }

    private fun isVideoType(intent: Intent): Boolean {
        return (intent.type?.startsWith("video/") == true
            || intent.type == Video.Media.CONTENT_TYPE)
    }

    private fun fillExtraOutput(resultData: Intent): Uri? {
        val selectedPath = resultData.getStringArrayListExtra(PICKED_PATHS)?.firstOrNull()
        val file = selectedPath?.let { File(it) }
        val sourceUri = resultData.data
        var inputStream: InputStream? = null
        var outputStream: OutputStream? = null
        try {
            val output = intent.extras?.get(MediaStore.EXTRA_OUTPUT) as? Uri ?: return null
            inputStream = if (file != null) {
                FileInputStream(file)
            } else {
                sourceUri?.let { contentResolver.openInputStream(it) } ?: return null
            }
            outputStream = contentResolver.openOutputStream(output) ?: return null
            inputStream.copyTo(outputStream)
        } catch (e: SecurityException) {
            showErrorToast(e)
        } catch (_: FileNotFoundException) {
            if (file != null) return getFilePublicUri(file, BuildConfig.APPLICATION_ID)
        } finally {
            inputStream?.close()
            outputStream?.close()
        }

        return null
    }

    private fun fillPickedPaths(resultData: Intent, resultIntent: Intent) {
        val paths = resultData.extras?.getStringArrayList(PICKED_PATHS) ?: return
        if (paths.isEmpty()) return
        val uris = paths
            .map { getFilePublicUri(File(it), BuildConfig.APPLICATION_ID) } as ArrayList
        val clipData = ClipData(
            "Attachment",
            arrayOf("image/*", "video/*"),
            ClipData.Item(uris.removeAt(0))
        )

        uris.forEach {
            clipData.addItem(ClipData.Item(it))
        }

        resultIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        resultIntent.clipData = clipData
    }

    private fun fillIntentPath(resultData: Intent, resultIntent: Intent) {
        val data = resultData.data
        val path = if (data.toString().startsWith("/")) data.toString() else data!!.path
        val uri = getFilePublicUri(File(path!!), BuildConfig.APPLICATION_ID)
        val type = path.getMimeType()
        resultIntent.setDataAndTypeAndNormalize(uri, type)
        resultIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun itemClicked(path: String, dirSize: Long = 0L) {
        // Pastas comuns não precisam passar por uma cadeia de autenticação que pode
        // atrasar o startActivity. Pastas protegidas continuam usando o fluxo seguro.
        val openFolder = {
            Intent(this, MediaActivity::class.java).apply {
                putExtra(SKIP_AUTHENTICATION, true)
                putExtra(DIRECTORY, path)
                if (dirSize > 0) putExtra(DIR_SIZE, dirSize)
                handleMediaIntent(this)
            }
        }
        if (config.isFolderProtected(path)) {
            handleLockedFolderOpening(path) { success -> if (success) openFolder() }
        } else {
            openFolder()
        }
    }

    private fun handleMediaIntent(intent: Intent) {
        intent.apply {
            if (mIsSetWallpaperIntent) {
                putExtra(SET_WALLPAPER_INTENT, true)
                startActivityForResult(this, PICK_WALLPAPER)
            } else {
                putExtra(GET_IMAGE_INTENT, mIsPickImageIntent || mIsGetImageContentIntent)
                putExtra(GET_VIDEO_INTENT, mIsPickVideoIntent || mIsGetVideoContentIntent)
                putExtra(GET_ANY_INTENT, mIsGetAnyContentIntent)
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, mAllowPickingMultiple)
                startActivityForResult(this, PICK_MEDIA)
            }
        }
        // Não atrase o startActivity por uma chamada ao InputMethodManager.
        hideKeyboard()
    }

    private fun gotDirectories(newDirs: ArrayList<Directory>, geracao: Int = mScanGeneration) {
        val generation = geracao
        if (generation != mScanGeneration) {
            // Varredura antiga, ja substituida por outra: nao mostra a lista dela.
            return
        }
        try {
            gotDirectoriesInternal(newDirs)
        } finally {
            // So a varredura mais recente libera o flag (uma interrompida nao pode liberar a nova).
            com.goodwy.gallery.extensions.Right100Diag.add("principal: varredura completa FIM #" + generation + (if (generation == mScanGeneration) "" else " (substituida por outra)") + " em " + (android.os.SystemClock.elapsedRealtime() - mScanStartedAt) + " ms")
            if (generation == mScanGeneration) {
                // Persiste apenas ao terminar a varredura mais recente.
                // Uma varredura interrompida nao deve gravar um cache incompleto.
                savePersistentFolderScanCache()
                mLastCompletedScanAt = android.os.SystemClock.elapsedRealtime()
                mScanRunning = false
                if (mRescanPending && !isDestroyed && !isFinishing) {
                    mRescanPending = false
                    runOnUiThread { requestFullRefresh(300L) }
                }

                if (mPendingSwipeRefresh) {
                    mPendingSwipeRefresh = false
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        binding.directoriesRefreshLayout.isRefreshing = false
                    }
                }
            }
        }
    }

    private fun gotDirectoriesInternal(newDirs: ArrayList<Directory>) {
        mIsGettingDirs = false
        mShouldStopFetching = false

        val diagT0 = android.os.SystemClock.elapsedRealtime()
        // if hidden item showing is disabled but all Favorite items are hidden, hide the Favorites folder
        if (!config.shouldShowHidden) {
            val favoritesFolder = newDirs.firstOrNull { it.areFavorites() }
            if (
                favoritesFolder != null
                && favoritesFolder.tmb.getFilenameFromPath().startsWith('.')
            ) {
                newDirs.remove(favoritesFolder)
            }
        }

        // A Lixeira e' virtual: a linha dela no banco pode ter sido apagada (capa removida,
        // esvaziamento parcial). Se ha arquivo no disco, ela precisa estar na lista desde a
        // primeira pintura - senao aparece so' depois da varredura (o "sai e volta").
        if (config.showRecycleBinAtFolders && newDirs.none { it.path == RECYCLE_BIN } && lixeiraTemArquivoNoDisco()) {
            val capaCustom = config.parseAlbumCovers().firstOrNull { it.path == RECYCLE_BIN }?.tmb
            val capa = if (capaCustom != null && File(capaCustom).exists()) capaCustom else capaLixeiraDoDisco()
            val qtdBin = try { mediaDB.getDeletedMediaCount().toInt() } catch (_: Exception) { 0 }
            newDirs.add(Directory().apply {
                path = RECYCLE_BIN
                name = getString(com.goodwy.commons.R.string.recycle_bin)
                location = LOCATION_INTERNAL
                tmb = capa
                mediaCnt = qtdBin
                subfoldersMediaCount = qtdBin
            })
        }
        val dirs = getSortedDirectories(newDirs)
        if (config.groupDirectSubfolders) {
            mDirs = dirs.clone() as ArrayList<Directory>
        }

        var isPlaceholderVisible = dirs.isEmpty()

        runOnUiThread {
            checkPlaceholderVisibility(dirs)
            setupAdapter(dirs.clone() as ArrayList<Directory>)
        }

        // cached folders have been loaded, recheck folders one by one starting with the first displayed
        mLastMediaFetcher?.shouldStop = true
        mLastMediaFetcher = MediaFetcher(applicationContext)
        val getImages = mIsPickImageIntent || mIsGetImageContentIntent
        val getVideos = mIsPickVideoIntent || mIsGetVideoContentIntent
        val getImagesOnly = getImages && !getVideos
        val getVideosOnly = getVideos && !getImages
        val favoritePaths = getFavoritePaths()
        val hiddenString = getString(R.string.hidden)
        val albumCovers = config.parseAlbumCovers()
        val includedFolders = config.includedFolders
        val noMediaFolders = getNoMediaFoldersSync()
        val tempFolderPath = config.tempFolderPath
        // Com acesso total a arquivos a listagem vem do proprio armazenamento (confiavel): pasta
        // vazia esta mesmo vazia. A regra de "duas varreduras vazias" so serve quando a lista vem
        // do MediaStore, que pode estar atrasado.
        val reliableListing = if (android.os.Build.VERSION.SDK_INT >= 30) android.os.Environment.isExternalStorageManager() else true
        // O tamanho da pasta e' gravado no banco e usado pela ordenacao por tamanho. Ficar
        // dependendo de "ordenar por tamanho" estar ligado significava que, ao ligar a opcao
        // depois da primeira varredura, todas as pastas mostravam 0 - a config nao valia nada.
        // Agora calcula sempre; e um sumOf sobre a lista que ja esta em memoria.
        val getProperFileSize = true
        val dirPathsToRemove = ArrayList<String>()
        val lastModifieds = mLastMediaFetcher!!.getLastModifieds()
        val dateTakens = mLastMediaFetcher!!.getDateTakens()
        com.goodwy.gallery.extensions.Right100Diag.add("principal: etapa banco: modificados=" + lastModifieds.size + " datas=" + dateTakens.size + " (" + (android.os.SystemClock.elapsedRealtime() - diagT0) + " ms)")

        if (
            config.showRecycleBinAtFolders
            && !dirs.map { it.path }.contains(RECYCLE_BIN)
        ) {
            try {
                if (mediaDB.getDeletedMediaCount() > 0 || lixeiraTemArquivoNoDisco()) {
                    val recycleBin = Directory().apply {
                        path = RECYCLE_BIN
                        name = getString(com.goodwy.commons.R.string.recycle_bin)
                        location = LOCATION_INTERNAL
                        tmb = capaLixeiraDoDisco()
                    }

                    dirs.add(0, recycleBin)
                }
            } catch (_: Exception) {
            }
        }

        if (dirs.map { it.path }.contains(FAVORITES)) {
            if (mediaDB.getFavoritesCount() > 0) {
                val favorites = Directory().apply {
                    path = FAVORITES
                    name = getString(com.goodwy.commons.R.string.favorites)
                    location = LOCATION_INTERNAL
                }

                dirs.add(0, favorites)
            }
        }

        // fetch files from MediaStore only, unless the app has the MANAGE_EXTERNAL_STORAGE permission on Android 11+
        val android11Files = mLastMediaFetcher?.getAndroid11FolderMedia(
            isPickImage = getImagesOnly,
            isPickVideo = getVideosOnly,
            favoritePaths = favoritePaths,
            getFavoritePathsOnly = false,
            getProperDateTaken = true,
            dateTakens = dateTakens
        )
        com.goodwy.gallery.extensions.Right100Diag.add("principal: etapa MediaStore: pastas=" + (android11Files?.size ?: -1) + " itens=" + (android11Files?.values?.sumOf { it.size } ?: -1) + " (" + (android.os.SystemClock.elapsedRealtime() - diagT0) + " ms desde o inicio)")
        var diagPrevPath: String? = null
        var diagPrevT = 0L
        var uiDirty = false
        var lastLoopUiAt = 0L
        // VARREDURA EM ORDEM A-Z, SOBRE SNAPSHOT FIXO. O laco seguia a ordem da lista
        // na tela (data, tamanho, o que o usuario escolheu): como cada pasta grande custa
        // segundos, a grade enchia fora de ordem e o mesmo conjunto era relido em ordens
        // diferentes a cada varredura. `dirs` continua sendo a lista exibida.
        val ordemVarredura = ArrayList<Directory>(dirs)
            .sortedBy { it.name.lowercase(java.util.Locale.getDefault()) }
        try {
            for (directory in ordemVarredura) {
                if (mShouldStopFetching || isDestroyed || isFinishing) {
                    return
                }
                val diagNow = android.os.SystemClock.elapsedRealtime()
                if (diagPrevPath != null && diagNow - diagPrevT > 400L) {
                    com.goodwy.gallery.extensions.Right100Diag.add("principal: pasta LENTA " + diagPrevPath + " " + (diagNow - diagPrevT) + " ms")
                }
                diagPrevPath = directory.path
                diagPrevT = diagNow

                // Mostra contadores/tamanhos corrigidos sem esperar o fim do laço.
                if (uiDirty && diagNow - lastLoopUiAt > 350L) {
                    uiDirty = false
                    lastLoopUiAt = diagNow
                    val progressDirs = dirs.clone() as ArrayList<Directory>
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing) setupAdapter(progressDirs)
                    }
                }

                                // A ASSINATURA E CALCULADA NOS DOIS MODOS. Antes, com a
                // "listagem rapida pelo MediaStore" ligada, folderMtime virava 0 e o
                // continue abaixo nunca rodava: NENHUMA pasta era pulada e as grandes
                // (General 19 s, Facebook 23 s) eram relidas em toda varredura sem nada
                // ter mudado. O modo da listagem diz de ONDE vem a lista de midia, nao
                // se a pasta pode ser reaproveitada.
                val folderMtime = try {
                    resumoDaPasta(android11Files?.get(directory.path.lowercase(java.util.Locale.getDefault())))
                } catch (_: Exception) {
                    0L
                }
                if (folderMtime != 0L && !config.groupDirectSubfolders
                    && mFolderMtimes[directory.path] == folderMtime
                    && directory.path != tempFolderPath && !directory.isRecycleBin() && !directory.areFavorites()
                ) {
                    continue
                }

                val sorting = config.getFolderSorting(directory.path)
                val grouping = config.getFolderGrouping(directory.path)
                val getProperDateTaken = config.directorySorting and SORT_BY_DATE_TAKEN != 0
                    || sorting and SORT_BY_DATE_TAKEN != 0
                    || grouping and GROUP_BY_DATE_TAKEN_DAILY != 0
                    || grouping and GROUP_BY_DATE_TAKEN_MONTHLY != 0
                    || grouping and GROUP_BY_DATE_TAKEN_YEARLY != 0

                val getProperLastModified =
                    config.directorySorting and SORT_BY_DATE_MODIFIED != 0
                        || sorting and SORT_BY_DATE_MODIFIED != 0
                        || grouping and GROUP_BY_LAST_MODIFIED_DAILY != 0
                        || grouping and GROUP_BY_LAST_MODIFIED_MONTHLY != 0
                        || grouping and GROUP_BY_LAST_MODIFIED_YEARLY != 0

                // Um getDirectories() novo mata a varredura anterior por mShouldStopFetching.
                // Essa anterior saia por `return` antes de chegar em gotDirectories(), que e' o
                // unico que restaura o flag — ele ficava true para sempre e TODA varredura
                // seguinte abortava no primeiro passo (contador congelado ate reiniciar o app).
                val curMedia = try {
                    mLastMediaFetcher!!.getFilesFrom(
                    curPath = directory.path,
                    isPickImage = getImagesOnly,
                    isPickVideo = getVideosOnly,
                    getProperDateTaken = getProperDateTaken,
                    getProperLastModified = getProperLastModified,
                    getProperFileSize = getProperFileSize,
                    favoritePaths = favoritePaths,
                    getVideoDurations = false,
                    lastModifieds = lastModifieds,
                    dateTakens = dateTakens,
                    android11Files = android11Files
                    )
                } catch (e: Exception) {
                    com.goodwy.gallery.App.logGesture(
                        "DIRDIAG getFilesFrom falhou path=" + directory.path + " erro=" + e.message
                    )
                    // Vazio, nao null: o resto do laco usa curMedia como ArrayList<Medium>
                    // (isEmpty(), getDirMediaTypes(), etc) e nao aceita null.
                    ArrayList()
                }

                // Uma varredura que devolve 0 midias pode ser momentanea (MediaStore ainda atualizando depois
                // de copiar/mover, pasta em uso). Antes a pasta era apagada da lista e do banco na hora e
                // voltava na varredura seguinte ("sumindo e voltando"), apagando tambem o cache de midias dela.
                // Agora so remove depois de 2 varreduras vazias seguidas.
                // Uma varredura interrompida (shouldStop) devolve a pasta contada pela
                // metade — e esse numero parcial ia para o banco, por isso o contador
                // demorava a sincronizar. Descarta o resultado incompleto: a proxima
                // varredura conta de verdade.
                // Uma varredura interrompida devolve a pasta contada pela METADE. Antes eu
                // checava mLastMediaFetcher?.shouldStop aqui — mas quem cancela troca o
                // objeto MediaFetcher, e o novo nasce com shouldStop=false. A checagem
                // olhava o fetcher errado e nunca descartava nada: o numero parcial ia para
                // o banco (era o 620 de 640). Agora o fetcher diz se foi interrompido.
                if (mLastMediaFetcher?.wasStopped == true) {
                    com.goodwy.gallery.App.logGesture(
                        "DIRDIAG varredura INTERROMPIDA, descartando path=" + directory.path
                    )
                    continue
                }

                if (curMedia.isEmpty() && directory.path != tempFolderPath && !directory.isRecycleBin() && !directory.areFavorites()) {
                    val emptyScans = (mEmptyScanCounts[directory.path] ?: 0) + 1
                    mEmptyScanCounts[directory.path] = emptyScans
                    com.goodwy.gallery.App.logGesture("DIRDIAG pasta sem midia na varredura n=" + emptyScans + " path=" + directory.path)
                    val diskConfirmsEmpty = try {
                        val filter = config.filterMedia
                        val files = File(directory.path).listFiles()
                        files != null && !files.any { file ->
                            file.isFile &&
                                (config.shouldShowHidden || !file.name.startsWith('.')) &&
                                (
                                    (file.isImageFast() && filter and TYPE_IMAGES != 0) ||
                                    (file.isVideoFast() && filter and TYPE_VIDEOS != 0) ||
                                    (file.isGif() && filter and TYPE_GIFS != 0) ||
                                    (file.isRawFast() && filter and TYPE_RAWS != 0) ||
                                    (file.isSvg() && filter and TYPE_SVGS != 0)
                                )
                        }
                    } catch (_: Exception) {
                        false
                    }
                    if (emptyScans < 2 && !reliableListing && !diskConfirmsEmpty) {
                        continue
                    }
                } else if (curMedia.isNotEmpty()) {
                    mEmptyScanCounts.remove(directory.path)
                }

                val newDir = if (curMedia.isEmpty()) {
                    if (directory.path != tempFolderPath && !directory.isRecycleBin()) {
                        dirPathsToRemove.add(directory.path)
                    }
                    directory
                } else {
                    createDirectoryFromMedia(
                        path = directory.path,
                        curMedia = curMedia,
                        albumCovers = albumCovers,
                        hiddenString = hiddenString,
                        includedFolders = includedFolders,
                        getProperFileSize = getProperFileSize,
                        noMediaFolders = noMediaFolders
                    )
                }

                // we are looping through the already displayed folders looking for changes, do not do anything if nothing changed
                // Antes so reescrevia a pasta no banco se o Directory INTEIRO
                // diferisse. Se so o contador estivesse errado (e continuasse errado),
                // nada mudava e o continue pulava a gravacao - o numero errado
                // ficava congelado no banco para sempre.
                if (directory.copy(subfoldersCount = 0, subfoldersMediaCount = 0) == newDir) {
                    // "Nada mudou" NAO pode significar "nao grava nada": a lista le
                    // subfoldersMediaCount e o selo do tamanho le size. Antes so mediaCnt era
                    // sincronizado, entao o numero na tela ficava congelado e um size errado no
                    // banco nunca convergia - e, como o == abaixo compara o Directory inteiro, a
                    // pasta caia no caminho pesado (insertAll + getCachedMedia) em TODA varredura.
                    var dirty = false
                    if (directory.mediaCnt != newDir.mediaCnt) {
                        directory.mediaCnt = newDir.mediaCnt
                        dirty = true
                    }
                    if (!config.groupDirectSubfolders && directory.subfoldersMediaCount != newDir.mediaCnt) {
                        directory.subfoldersMediaCount = newDir.mediaCnt
                        dirty = true
                    }
                    if (directory.size != newDir.size) {
                        directory.size = newDir.size
                        dirty = true
                    }
                    if (dirty) {
                        uiDirty = true
                        try {
                            updateDBDirectory(directory)
                        } catch (_: Exception) {
                        }
                    }
                    if (folderMtime != 0L) mFolderMtimes[directory.path] = folderMtime
                    continue
                }

                directory.apply {
                    tmb = newDir.tmb
                    name = newDir.name
                    mediaCnt = newDir.mediaCnt
                    modified = newDir.modified
                    taken = newDir.taken
                    this@apply.size = newDir.size
                    types = newDir.types
                    sortValue = getDirectorySortingValue(curMedia, path, name, size, mediaCnt)
                    // A lista le subfoldersMediaCount (DirectoryAdapter), nao mediaCnt: sem esta
                    // linha a pasta era reescrita no banco e o numero na tela continuava o antigo.
                    if (!config.groupDirectSubfolders) subfoldersMediaCount = newDir.mediaCnt
                }

                // update directories and media files in the local db, delete invalid items. Intentionally creating a new thread
                uiDirty = true
                val tDb = android.os.SystemClock.elapsedRealtime()
                updateDBDirectory(directory)
                com.goodwy.gallery.extensions.Right100Diag.add(
                    "DIRDIAG updateDB " + directory.path.substringAfterLast('/') + " " +
                        (android.os.SystemClock.elapsedRealtime() - tDb) + " ms"
                )
                if (!directory.isRecycleBin() && !directory.areFavorites()) {
                    Thread {
                        try {
                            mediaDB.insertAll(curMedia.filterNot {
                                com.goodwy.gallery.extensions.RecentlyDeletedPaths.isGone(it.path)
                            })
                        } catch (_: Exception) {
                        }
                    }.start()
                }

                if (!directory.isRecycleBin()) {
                    // PERFORMANCE: curMedia.contains(it) em ArrayList e O(n) por item => O(n*m)
                    // em pastas grandes. Um HashSet deixa cada checagem O(1) (mesma igualdade).
                    val curMediaSet = HashSet<Any>(curMedia)
                    getCachedMedia(directory.path, getVideosOnly, getImagesOnly) {
                        val mediaToDelete = ArrayList<Medium>()
                        it.forEach {
                            if (!curMediaSet.contains(it)) {
                                val medium = it as? Medium
                                val path = medium?.path
                                if (path != null) {
                                    mediaToDelete.add(medium)
                                }
                            }
                        }
                        // Apaga pelo caminho: o @Delete do Room usa o id, nulo nestes objetos
                        // (a query do DAO nao seleciona id), entao nunca apagava nada.
                        mediaToDelete.forEach { mediaDB.deleteMediumPath(it.path) }
                    }
                }
                if (folderMtime != 0L) mFolderMtimes[directory.path] = folderMtime
            }

            if (dirPathsToRemove.isNotEmpty()) {
                com.goodwy.gallery.extensions.Right100Diag.add("principal: REMOVENDO pastas sem midia: " + dirPathsToRemove.joinToString(" | "))
                val dirsToRemove = dirs.filter { dirPathsToRemove.contains(it.path) }
                dirsToRemove.forEach {
                    directoryDB.deleteDirPath(it.path)
                }
                dirs.removeAll(dirsToRemove)
            }
            runOnUiThread { setupAdapterAgrupado(dirs) }
        } catch (_: Exception) {
        }

        // getFoldersToScan() consulta o MediaStore e confere cada pasta no disco (.nomedia, ocultas):
        // caro, e rodava a cada varredura. Se o conjunto de pastas com midia no MediaStore e o mesmo
        // da ultima varredura completa, nao ha pasta nova e a descoberta e pulada.
        val folderKeys: Set<String>? = android11Files?.keys?.toHashSet()
        val skipDiscovery = folderKeys != null && folderKeys.isNotEmpty() && folderKeys == mLastFolderKeys
        // Pular a descoberta tambem PULAVA os contadores: com a lista vazia o laco abaixo
        // nao ia em nenhuma pasta e mediaCnt ficava com o valor da ultima varredura
        // completa — o numero so se mexia quando o observador de arquivos batia na pasta
        // certa (por isso as vezes "acertava sozinho depois de um tempo"). A parte cara da
        // descoberta continua pulada; em vez de vazio, passa as pastas que ja estao no banco.
        val anteriorKeys: Set<String>? = mLastFolderKeys
        val foldersToScan: ArrayList<String> = if (skipDiscovery) {
            ArrayList(directoryDB.getAll().map { it.path })
        } else if (folderKeys != null && folderKeys.isNotEmpty() && anteriorKeys != null) {
            // Mudou so o conjunto de pastas: nao refaz a descoberta completa (le o MediaStore
            // inteiro e confere cada pasta, ~15 s). Trata so as diferencas. As chaves do MediaStore
            // estao em minusculas: o caminho real da pasta vem da primeira midia dela.
            val sumidas = HashSet<String>()
            anteriorKeys.forEach { if (!folderKeys.contains(it)) sumidas.add(it) }
            val bancoAgora = directoryDB.getAll()
            val lista = ArrayList<String>()
            val restantes = ArrayList<Directory>()
            bancoAgora.forEach { dir ->
                if (sumidas.contains(dir.path.lowercase(java.util.Locale.getDefault()))) {
                    directoryDB.deleteDirPath(dir.path)
                } else {
                    lista.add(dir.path)
                    restantes.add(dir)
                }
            }
            if (sumidas.isNotEmpty()) {
                val visiveis = getSortedDirectories(restantes)
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) setupAdapterAgrupado(visiveis)
                }
            }
            val noMediaStatuses = HashMap<String, Boolean>()
            getNoMediaFoldersSync().forEach { noMediaStatuses["$it/$NOMEDIA"] = true }
            val excluded: MutableSet<String> = if (config.temporarilyShowExcluded) HashSet() else config.excludedFolders
            folderKeys.forEach { chave ->
                if (anteriorKeys.contains(chave)) return@forEach
                val primeira = android11Files?.get(chave)?.firstOrNull() ?: return@forEach
                val caminho = primeira.path.substringBeforeLast('/')
                val visivel = caminho.shouldFolderBeVisible(
                    excluded, config.includedFolders, config.shouldShowHidden, noMediaStatuses
                ) { p, hasNoMedia -> noMediaStatuses[p] = hasNoMedia }
                if (visivel) lista.add(caminho)
            }
            com.goodwy.gallery.extensions.Right100Diag.add(
                "principal: descoberta incremental: sumidas=" + sumidas.size + " pastas=" + lista.size
            )
            lista
        } else {
            mLastMediaFetcher!!.getFoldersToScan()
        }
        com.goodwy.gallery.extensions.Right100Diag.add("principal: descoberta de pastas " + (if (skipDiscovery) "PULADA (mesmas " + folderKeys?.size + " pastas do MediaStore)" else "feita") + " (" + (android.os.SystemClock.elapsedRealtime() - diagT0) + " ms desde o inicio)")
        foldersToScan.remove(FAVORITES)
        foldersToScan.add(0, FAVORITES)
        // Lixeira com itens entra na varredura mesmo quando a lista de pastas nao mudou
        if (config.showRecycleBinAtFolders && !foldersToScan.contains(RECYCLE_BIN) && (mediaDB.getDeletedMediaCount() > 0 || lixeiraTemArquivoNoDisco())) {
            foldersToScan.add(RECYCLE_BIN)
        }
        if (config.showRecycleBinAtFolders) {
            if (foldersToScan.contains(RECYCLE_BIN)) {
                foldersToScan.remove(RECYCLE_BIN)
                foldersToScan.add(0, RECYCLE_BIN)
            } else {
                foldersToScan.add(0, RECYCLE_BIN)
            }
        } else {
            foldersToScan.remove(RECYCLE_BIN)
        }

        dirs.filterNot { it.path == RECYCLE_BIN || it.path == FAVORITES }.forEach {
            foldersToScan.remove(it.path)
        }

        // check the remaining folders which were not cached at all yet
        var lastProgressUiAt = 0L
        for (folder in foldersToScan) {
            if (mShouldStopFetching || isDestroyed || isFinishing) {
                return
            }

            val newFolderFingerprint = resumoDaPasta(android11Files?.get(folder.lowercase(java.util.Locale.getDefault())))
            // Só pula a pasta se a assinatura do conteúdo continuar igual.
            // Assim, mudanças de tamanho dos arquivos também invalidam o cache.
            if (
                newFolderFingerprint != 0L &&
                !config.groupDirectSubfolders &&
                mFolderMtimes[folder] == newFolderFingerprint
            ) {
                continue
            }

            val sorting = config.getFolderSorting(folder)
            val grouping = config.getFolderGrouping(folder)
            val getProperDateTaken = config.directorySorting and SORT_BY_DATE_TAKEN != 0
                || sorting and SORT_BY_DATE_TAKEN != 0
                || grouping and GROUP_BY_DATE_TAKEN_DAILY != 0
                || grouping and GROUP_BY_DATE_TAKEN_MONTHLY != 0
                || grouping and GROUP_BY_DATE_TAKEN_YEARLY != 0

            val getProperLastModified = config.directorySorting and SORT_BY_DATE_MODIFIED != 0
                || sorting and SORT_BY_DATE_MODIFIED != 0
                || grouping and GROUP_BY_LAST_MODIFIED_DAILY != 0
                || grouping and GROUP_BY_LAST_MODIFIED_MONTHLY != 0
                || grouping and GROUP_BY_LAST_MODIFIED_YEARLY != 0

            val newMedia = mLastMediaFetcher!!.getFilesFrom(
                curPath = folder,
                isPickImage = getImagesOnly,
                isPickVideo = getVideosOnly,
                getProperDateTaken = getProperDateTaken,
                getProperLastModified = getProperLastModified,
                getProperFileSize = getProperFileSize,
                favoritePaths = favoritePaths,
                getVideoDurations = false,
                lastModifieds = lastModifieds,
                dateTakens = dateTakens,
                android11Files = android11Files
            )

            if (newMedia.isEmpty()) {
                if (newFolderFingerprint != 0L) mFolderMtimes[folder] = newFolderFingerprint
                continue
            }

            if (isPlaceholderVisible) {
                isPlaceholderVisible = false
                runOnUiThread {
                    binding.directoriesEmptyPlaceholder.beGone()
                    binding.directoriesEmptyPlaceholder2.beGone()
                    binding.directoriesFastscroller.beVisible()
                }
            }

            val newDir = createDirectoryFromMedia(
                path = folder,
                curMedia = newMedia,
                albumCovers = albumCovers,
                hiddenString = hiddenString,
                includedFolders = includedFolders,
                getProperFileSize = getProperFileSize,
                noMediaFolders = noMediaFolders
            )
            dirs.add(newDir)
            if (newFolderFingerprint != 0L) mFolderMtimes[folder] = newFolderFingerprint
            // Antes a tela so era atualizada DEPOIS de varrer todas as pastas: sem cache (primeira
            // abertura, apos atualizar o app, ou cache limpo) a tela ficava vazia por muito tempo e
            // parecia travada. Agora mostra o que ja foi achado, no maximo a cada 700 ms
            // (evita o jank de uma chamada por pasta).
            val nowMs = android.os.SystemClock.uptimeMillis()
            if (nowMs - lastProgressUiAt > 700L) {
                lastProgressUiAt = nowMs
                val snapshot = dirs.clone() as ArrayList<Directory>
                runOnUiThread { if (!isDestroyed) setupAdapter(snapshot) }
            }

            // make sure to create a new thread for these operations, dont just use the common bg thread
            Thread {
                try {
                    directoryDB.insert(newDir)
                    if (folder != RECYCLE_BIN && folder != FAVORITES) {
                        mediaDB.insertAll(newMedia.filterNot {
                            com.goodwy.gallery.extensions.RecentlyDeletedPaths.isGone(it.path)
                        })
                    }
                } catch (_: Exception) {
                }
            }.start()
        }

        mLastFolderKeys = folderKeys
        // Atualização em batch após descobrir todas as novas pastas — evita jank por N chamadas dentro do loop
        if (dirs.isNotEmpty()) {
            runOnUiThread { setupAdapterAgrupado(dirs) }
        }

        mLoadedInitialPhotos = true
        if (config.appRunCount > 1) {
            checkLastMediaChanged(true)
        }

        runOnUiThread {
            binding.directoriesRefreshLayout.isRefreshing = false
            checkPlaceholderVisibility(dirs)
        }

        checkInvalidDirectories(dirs)
        if (mDirs.size > 50) {
            excludeSpamFolders()
        }

        val excludedFolders = config.excludedFolders
        val everShownFolders = config.everShownFolders.toMutableSet() as HashSet<String>

        // do not add excluded folders and their subfolders at everShownFolders
        dirs.filter { dir ->
            return@filter !excludedFolders.any { dir.path.startsWith(it) }
        }.mapTo(everShownFolders) { it.path }

        try {
            // scan the internal storage from time to time for new folders
            if (config.appRunCount == 1 || config.appRunCount % 30 == 0) {
                everShownFolders.addAll(getFoldersWithMedia(config.internalStoragePath))
            }

            // catch some extreme exceptions like too many everShownFolders for storing, shouldnt really happen
            config.everShownFolders = everShownFolders
        } catch (_: Exception) {
            config.everShownFolders = HashSet()
        }

        mDirs = dirs.clone() as ArrayList<Directory>
    }

    private fun setAsDefaultFolder() {
        config.defaultFolder = ""
        refreshMenuItems()
    }

    private fun openDefaultFolder() {
        if (config.defaultFolder.isEmpty()) {
            return
        }

        val defaultDir = File(config.defaultFolder)

        if ((!defaultDir.exists() || !defaultDir.isDirectory) && (config.defaultFolder != RECYCLE_BIN && config.defaultFolder != FAVORITES)) {
            config.defaultFolder = ""
            return
        }

        Intent(this, MediaActivity::class.java).apply {
            putExtra(DIRECTORY, config.defaultFolder)
            handleMediaIntent(this)
        }
    }

    private fun checkPlaceholderVisibility(dirs: ArrayList<Directory>) {
        binding.directoriesEmptyPlaceholder.beVisibleIf(dirs.isEmpty() && mLoadedInitialPhotos)
        binding.directoriesEmptyPlaceholder2.beVisibleIf(dirs.isEmpty() && mLoadedInitialPhotos)

        if (binding.mainMenu.isSearchOpen) {
            binding.directoriesEmptyPlaceholder.text =
                getString(com.goodwy.commons.R.string.no_items_found)
            binding.directoriesEmptyPlaceholder2.beGone()
        } else if (dirs.isEmpty() && config.filterMedia == getDefaultFileFilter()) {
            if (isRPlus() && !isExternalStorageManager()) {
                binding.directoriesEmptyPlaceholder.text =
                    getString(com.goodwy.commons.R.string.no_items_found)
                binding.directoriesEmptyPlaceholder2.beGone()
            } else {
                binding.directoriesEmptyPlaceholder.text = getString(R.string.no_media_add_included)
                binding.directoriesEmptyPlaceholder2.text = getString(R.string.add_folder)
            }

            binding.directoriesEmptyPlaceholder2.setOnClickListener {
                showAddIncludedFolderDialog {
                    refreshItems()
                }
            }
        } else {
            binding.directoriesEmptyPlaceholder.text = getString(R.string.no_media_with_filters)
            binding.directoriesEmptyPlaceholder2.text =
                getString(R.string.change_filters_underlined)

            binding.directoriesEmptyPlaceholder2.setOnClickListener {
                showFilterMediaDialog()
            }
        }

        binding.directoriesEmptyPlaceholder2.underlineText()
        binding.directoriesFastscroller.beVisibleIf(binding.directoriesEmptyPlaceholder.isGone())
    }

    // Tira a pasta da lixeira da LISTA na hora em que ela e' esvaziada.
    // Antes quem fazia isso era o laco de uma varredura completa (checkInvalidDirectories), e a
    // varredura e' justamente pulada no retorno ("lista ja carregada") - a pasta vazia ficava na
    // tela ate uma varredura acontecer. O aviso vem em memoria (LixeiraEsvaziada), entao a pasta
    // some no mesmo quadro, sem varrer nada e sem consultar o banco.
    // Capa da lixeira direto do disco: um arquivo que esta dentro dela (nao depende do banco).
    private fun capaLixeiraDoDisco(): String = try {
        com.goodwy.gallery.extensions.TrashStore.rootsFor(applicationContext).asSequence()
            .flatMap { raiz -> (raiz.listFiles()?.toList() ?: emptyList()).asSequence() }
            .firstOrNull { it.isFile && !it.name.startsWith('.') && !it.name.endsWith(".tmp") }
            ?.absolutePath ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun lixeiraTemArquivoNoDisco(): Boolean = try {
        com.goodwy.gallery.extensions.TrashStore.rootsFor(applicationContext).any { raiz ->
            raiz.listFiles()?.any { it.isFile && !it.name.startsWith('.') && !it.name.endsWith(".tmp") } == true
        }
    } catch (_: Exception) {
        true
    }

    private fun tirarLixeiraVaziaDaLista() {
        if (!com.goodwy.gallery.helpers.LixeiraEsvaziada.consumir()) return
        val base = if (mLatestDirs.isNotEmpty()) mLatestDirs else mDirs
        if (base.none { it.path == RECYCLE_BIN }) return

        val nova = ArrayList(base.filterNot { it.path == RECYCLE_BIN })
        mDirs.removeAll { it.path == RECYCLE_BIN }
        com.goodwy.gallery.extensions.Right100Diag.add(
            "principal: lixeira vazia saiu da lista de pastas (na hora)"
        )
        runOnUiThread {
            if (isDestroyed || isFinishing) return@runOnUiThread
            checkPlaceholderVisibility(nova)
            setupAdapter(nova)
        }
    }

    // Atualizacoes da lista que chegam em sequencia (cache, varredura, fim) viram uma so:
    // vale sempre a lista mais recente, sem redesenhar a grade a cada chamada.
    private var mSetupPendente: ArrayList<Directory>? = null
    private var mSetupAgendado = false

    private fun setupAdapterAgrupado(dirs: ArrayList<Directory>) {
        mSetupPendente = dirs
        if (mSetupAgendado) return
        mSetupAgendado = true
        binding.directoriesGrid.postDelayed({
            mSetupAgendado = false
            val pendente = mSetupPendente ?: return@postDelayed
            mSetupPendente = null
            if (!isDestroyed && !isFinishing) setupAdapter(pendente)
        }, 100L)
    }

    // Mover para a lixeira: a pasta Lixeira entra na lista na hora, sem esperar a varredura.
    private fun inserirLixeiraSeCheia() {
        if (!com.goodwy.gallery.helpers.LixeiraCheia.consumir()) return
        if (!config.showRecycleBinAtFolders) return
        Thread {
            val qtdItens = try { mediaDB.getDeletedMediaCount().toInt() } catch (_: Exception) { 0 }
            if (qtdItens <= 0) return@Thread
            // Capa personalizada do usuario tem prioridade; senao um arquivo do disco.
            val capaCustom = config.parseAlbumCovers().firstOrNull { it.path == RECYCLE_BIN }?.tmb
            val capaLixeira = if (capaCustom != null && File(capaCustom).exists()) capaCustom else capaLixeiraDoDisco()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val base = if (mLatestDirs.isNotEmpty()) mLatestDirs else mDirs
                if (base.any { it.path == RECYCLE_BIN }) return@runOnUiThread
                val lixeira = Directory().apply {
                    path = RECYCLE_BIN
                    name = getString(com.goodwy.commons.R.string.recycle_bin)
                    location = LOCATION_INTERNAL
                    tmb = capaLixeira
                    mediaCnt = qtdItens
                    subfoldersMediaCount = qtdItens
                }
                val nova = ArrayList(base)
                if (config.showRecycleBinLast) nova.add(lixeira) else nova.add(0, lixeira)
                mDirs.removeAll { it.path == RECYCLE_BIN }
                if (config.showRecycleBinLast) mDirs.add(lixeira) else mDirs.add(0, lixeira)
                checkPlaceholderVisibility(nova)
                setupAdapter(nova)
            }
        }.start()
    }

    private fun setupAdapter(
        dirs: ArrayList<Directory>,
        textToSearch: String = binding.mainMenu.getCurrentQuery(),
        forceRecreate: Boolean = false,
        fromSearch: Boolean = false
    ) {
        val currAdapter = binding.directoriesGrid.adapter
        com.goodwy.gallery.extensions.Right100Diag.add("principal: lista na tela pastas=" + dirs.size + " busca='" + textToSearch + "'" + (if (fromSearch) " (so pesquisa)" else ""))
        if (!fromSearch) {
            // A pesquisa filtra ESTA lista, entao ela precisa ser sempre a mais recente. Antes ficava
            // com a lista do primeiro carregamento: a pesquisa mostrava pastas antigas (e apagadas) e
            // ainda sobrescrevia mLatestDirs com ela.
            mDirsIgnoringSearch = dirs
            mLatestDirs = dirs.clone() as ArrayList<Directory>
        }
        val distinctDirs = dirs
            .distinctBy { it.path.getDistinctPath() }
            .toMutableList() as ArrayList<Directory>

        val sortedDirs = getSortedDirectories(distinctDirs)
        var dirsToShow = getDirsToShow(
            dirs = sortedDirs,
            allDirs = mDirs,
            currentPathPrefix = mCurrentPathPrefix
        ).clone() as ArrayList<Directory>

        if (currAdapter == null || forceRecreate) {
            mDirsIgnoringSearch = dirs
            initZoomListener()
            DirectoryAdapter(
                this,
                dirsToShow,
                this,
                binding.directoriesGrid,
                isPickIntent(intent) || isGetAnyContentIntent(intent),
                binding.directoriesRefreshLayout
            ) {
                val clickedDir = it as Directory
                val path = clickedDir.path
                if (clickedDir.subfoldersCount == 1 || !config.groupDirectSubfolders) {
                    if (path != config.tempFolderPath) {
                        itemClicked(path, clickedDir.size)
                    }
                } else {
                    mCurrentPathPrefix = path
                    mOpenedSubfolders.add(path)
                    setupAdapter(mDirs, "")
                }
            }.apply {
                setupZoomListener(mZoomListener)
                runOnUiThread {
                    binding.directoriesGrid.adapter = this
                    binding.directoriesGrid.itemAnimator = null
                    binding.directoriesGrid.setHasFixedSize(true)
                    // Cache pequeno: evita reinflações imediatas sem manter muitas capas e
                    // requests do Glide fora da tela.
                    binding.directoriesGrid.setItemViewCacheSize(8)
                    setupScrollDirection()

                    // Não execute animação global de layout: ela reinflava/reposicionava
                    // todos os cards na entrada e disputava CPU com os GIFs visíveis.
                    binding.directoriesGrid.post { setVisibleGifAnimations(true) }
                }
            }
        } else {
            runOnUiThread {
                if (textToSearch.isNotEmpty()) {
                    dirsToShow = dirsToShow
                        .filter { it.name.contains(textToSearch, true) }
                        .sortedBy { !it.name.startsWith(textToSearch, true) }
                        .toMutableList() as ArrayList
                }
                checkPlaceholderVisibility(dirsToShow)

                (binding.directoriesGrid.adapter as? DirectoryAdapter)?.updateDirs(dirsToShow)
            }
        }

        runOnUiThread { updateFolderWatchers(mLatestDirs) }

        // recyclerview sometimes becomes empty at init/update, triggering an invisible refresh like this seems to work fine
        binding.directoriesGrid.postDelayed({
            binding.directoriesGrid.scrollBy(0, 0)
        }, 500)
    }

    private fun setupScrollDirection() {
        val scrollHorizontally =
            config.scrollHorizontally && config.viewTypeFolders == VIEW_TYPE_GRID
        binding.directoriesFastscroller.setScrollVertically(!scrollHorizontally)
    }

    // Percorre só as capas de pasta ATUALMENTE visíveis (poucas dezenas no máximo, nunca as
    // ~30 pastas todas de uma vez) e chama start()/stop() diretamente no Drawable animado
    // (GifDrawable/WebpDrawable implementam Animatable). Isso interrompe a decodificação
    // de quadros durante o scroll — pauseRequests()/resumeRequests() não param drawables
    // que já terminaram de carregar. Em repouso, todas as capas GIF visíveis retomam a animação.
    private fun setVisibleGifAnimations(allowAnimating: Boolean) {
        binding.directoriesGrid.children.forEach { child ->
            val thumbnail = child.findViewById<ImageView>(R.id.dir_thumbnail) ?: return@forEach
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

    private fun checkInvalidDirectories(dirs: ArrayList<Directory>) {
        val invalidDirs = ArrayList<Directory>()
        val OTGPath = config.OTGPath
        dirs.filter { !it.areFavorites() && !it.isRecycleBin() }.forEach {
            if (!getDoesFilePathExist(it.path, OTGPath)) {
                invalidDirs.add(it)
            } else if (it.mediaCnt <= 0 && it.path != config.tempFolderPath && (!isRPlus() || isExternalStorageManager())) {
                // Pasta com midia (mediaCnt > 0) nunca e invalida, entao nao precisa listar os arquivos
                // dela: antes isto listava TODOS os nomes de TODAS as pastas a cada varredura (muito
                // lento em pastas grandes). O resultado e o mesmo: so e invalida com mediaCnt <= 0.
                // avoid calling file.list() or listfiles() on Android 11+, it became way too slow
                val children = if (isPathOnOTG(it.path)) {
                    getOTGFolderChildrenNames(it.path)
                } else {
                    File(it.path).list()?.asList()
                }

                val hasMediaFile = children?.any {
                    it != null && (
                        it.isMediaFile()
                            || (it.startsWith("img_", true)
                            && File(it).isDirectory)
                        )
                } == true

                if (!hasMediaFile && it.mediaCnt <= 0) {
                    invalidDirs.add(it)
                }
            }
        }

        if (getFavoritePaths().isEmpty()) {
            val favoritesFolder = dirs.firstOrNull { it.areFavorites() }
            if (favoritesFolder != null) {
                invalidDirs.add(favoritesFolder)
            }
        }

        if (config.useRecycleBin) {
            try {
                val binFolder = dirs.firstOrNull { it.path == RECYCLE_BIN }
                // Lixeira so sai da lista se o banco E o disco estiverem vazios. Uma leitura
                // momentanea vazia (registros sendo recuperados do disco) nao pode tirar a pasta.
                if (binFolder != null && mediaDB.getDeletedMedia().isEmpty() && !lixeiraTemArquivoNoDisco()) {
                    invalidDirs.add(binFolder)
                }
            } catch (_: Exception) {
            }
        }

        if (invalidDirs.isNotEmpty()) {
            dirs.removeAll(invalidDirs)
            runOnUiThread { setupAdapterAgrupado(dirs) }
            invalidDirs.forEach {
                try {
                    directoryDB.deleteDirPath(it.path)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun getCurrentlyDisplayedDirs() = getRecyclerAdapter()?.dirs ?: ArrayList()

    private fun setupLatestMediaId() {
        ensureBackgroundThread { captureBaseline() }
    }

    // Antes so recontava as pastas quando o id OU a data do arquivo MAIS RECENTE
    // do dispositivo mudavam. Editar uma foto, ou trocar a capa de uma pasta, nao
    // muda nenhum dos dois - entao a pasta nunca era recontada e o numero na lista
    // ficava congelado. O total de itens no MediaStore e barato e muda sempre que
    // qualquer arquivo e adicionado ou removido.
    @Volatile private var mLastTotalMediaItems = -1L

    private fun curTotalMediaItems(): Long {
        return try {
            // Usa applicationContext: neste arquivo `context` e a funcao Context.get()
            // da lib commons, nao um Context - por isso dava "Unresolved reference
            // contentResolver". A Activity pode ser destruida; o applicationContext nao.
            //
            // PERFORMANCE: antes contava TODAS as linhas de MediaStore.Files (todo arquivo do
            // aparelho: documentos, caches, miniaturas...) a cada 3 segundos. Agora conta so
            // imagens (media_type=1) e videos (media_type=3), que sao o que o app exibe.
            applicationContext.contentResolver.query(
                android.provider.MediaStore.Files.getContentUri("external"),
                arrayOf("_id"),
                "media_type IN (1,3)",
                null,
                null
            )?.use { c -> c.count.toLong() } ?: -1L
        } catch (e: Exception) {
            -1L
        }
    }

    // ---------------------------------------------------------------------------------------
    // ATUALIZACAO INSTANTANEA DAS PASTAS
    // Qualquer app que mova, apague, edite ou crie midia dispara dois avisos: o MediaStore
    // (ContentObserver, traz o item alterado) e o sistema de arquivos (FileObserver, traz a
    // pasta). Em vez de reescanear TODAS as pastas (segundos), so a pasta afetada e
    // reescaneada (centesimos de segundo). A varredura completa fica como reserva para avisos
    // sem item, muitas pastas ao mesmo tempo, ou sem acesso total a arquivos.
    // ---------------------------------------------------------------------------------------
    @Volatile private var mLatestDirs: ArrayList<Directory> = ArrayList()
    private val mWatchHandler = Handler(Looper.getMainLooper())
    private val mFolderObservers = HashMap<String, android.os.FileObserver>()
    private val mChangedFolders = LinkedHashSet<String>()
    private var mNeedFullRefresh = false
    private var mFlushScheduled = false
    private val mPartialExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var mPartialLastModifieds: HashMap<String, Long>? = null
    private var mPartialDateTakens: HashMap<String, Long>? = null
    private val mFlushChangesRunnable = Runnable { flushFolderChanges() }
    private val mFolderEventsMask = android.os.FileObserver.CREATE or
        android.os.FileObserver.DELETE or
        android.os.FileObserver.MOVED_FROM or
        android.os.FileObserver.MOVED_TO or
        android.os.FileObserver.CLOSE_WRITE or
        android.os.FileObserver.DELETE_SELF or
        android.os.FileObserver.MOVE_SELF

    private fun canRefreshPartially(): Boolean {
        // A atualizacao de uma pasta so lista essa pasta (MediaStore ou armazenamento), com ou sem
        // acesso total a arquivos.
        return mLoadedInitialPhotos && !config.groupDirectSubfolders && mLatestDirs.isNotEmpty()
    }

    private fun requestFullRefresh(delayMs: Long) {
        mMediaStoreDirty = true
        mRefreshHandler.removeCallbacks(mDirtyRefreshRunnable)
        mRefreshHandler.postDelayed(mDirtyRefreshRunnable, delayMs)
    }

    private fun scheduleFolderFlush() {
        if (mFlushScheduled) return
        mFlushScheduled = true
        mWatchHandler.postDelayed(mFlushChangesRunnable, 120L)
    }

    private fun handleMediaStoreChange(uri: android.net.Uri?) {
        if (isFinishing || isDestroyed) return
        com.goodwy.gallery.extensions.Right100Diag.add("principal: aviso do MediaStore uri=" + uri + " parcial=" + canRefreshPartially())
        val id = uri?.lastPathSegment?.toLongOrNull()
        if (uri == null || id == null || !canRefreshPartially()) {
            // Aviso generico (sem item): so a varredura completa resolve.
            requestFullRefresh(150L)
            return
        }
        mPartialExecutor.execute {
            val folder = try {
                applicationContext.contentResolver.query(
                    uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { java.io.File(it).parent } else null
                }
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                // Item que nao existe mais no MediaStore (apagado): sem pasta, varredura completa
                // (o FileObserver costuma avisar a pasta antes, de forma instantanea).
                if (folder != null) mChangedFolders.add(folder) else mNeedFullRefresh = true
                scheduleFolderFlush()
            }
        }
    }

    private fun onFolderEvent(path: String) {
        com.goodwy.gallery.extensions.Right100Diag.add("principal: vigia de pasta avisou " + path)
        mWatchHandler.post {
            if (isFinishing || isDestroyed) return@post
            mChangedFolders.add(path)
            scheduleFolderFlush()
        }
    }

    private fun flushFolderChanges() {
        mFlushScheduled = false
        if (isFinishing || isDestroyed || mIsThirdPartyIntent) {
            mChangedFolders.clear()
            mNeedFullRefresh = false
            return
        }
        if (mChangedFolders.isEmpty() && !mNeedFullRefresh) return
        // Sem foco: guarda e retoma em onWindowFocusChanged.
        if (!hasWindowFocus()) return

        val paths = ArrayList(mChangedFolders)
        val needFull = mNeedFullRefresh
        mChangedFolders.clear()
        mNeedFullRefresh = false

        com.goodwy.gallery.extensions.Right100Diag.add("principal: processando mudancas pastas=" + paths.size + " completa=" + needFull + " ocupado=" + isScanBusy())
        if (isScanBusy()) {
            // Varredura completa em andamento: ela pode ter lido estas pastas antes da mudanca.
            // Roda uma nova (rapida, pelas datas das pastas) quando terminar.
            mRescanPending = true
            return
        }
        if (needFull || paths.size > 8 || !canRefreshPartially()) {
            requestFullRefresh(0L)
            return
        }

        mPartialExecutor.execute {
            var allOk = true
            for (p in paths) {
                if (!refreshDirectoryNow(p)) {
                    allOk = false
                    break
                }
            }
            if (allOk) {
                refreshMediaBaseline()
            } else {
                runOnUiThread { requestFullRefresh(0L) }
            }
        }
    }

    // Linha base da checagem periodica: sem isto, depois de uma atualizacao parcial a checagem
    // periodica acharia "mudanca" e faria uma varredura completa desnecessaria.
    private fun refreshMediaBaseline() {
        captureBaseline()
    }

    // Tira a linha base da checagem periodica. NAO depende de hasPermission(READ_EXTERNAL_STORAGE):
    // no Android 13+ essa permissao antiga vem negada mesmo com acesso total, a linha base nunca
    // era tirada e a checagem via "mudou" a cada 3 s, refazendo a varredura sem parar.
    private fun captureBaseline() {
        try {
            val id = getLatestMediaId()
            val dateId = getLatestMediaByDateId()
            val total = curTotalMediaItems()
            mLatestMediaId = id
            mLatestMediaDateId = dateId
            mLastTotalMediaItems = total
            mBaselineReady = true
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun updateFolderWatchers(dirs: List<Directory>) {
        if (isFinishing || isDestroyed) return
        // Com subpastas agrupadas a atualizacao parcial nao vale (a contagem do pai depende dos
        // filhos): so a varredura completa, sem vigias.
        if (config.groupDirectSubfolders) {
            stopFolderWatchers()
            return
        }
        val temp = config.tempFolderPath
        val folders = dirs.asSequence()
            .map { it.path }
            .filter { it.startsWith("/") && it != FAVORITES && it != RECYCLE_BIN && it != temp }
            .take(400)
            .toSet()
        // Pastas-pai: avisam quando uma pasta e criada, apagada ou movida dentro delas.
        val parents = folders.asSequence()
            .mapNotNull { java.io.File(it).parent }
            .filter { it.length > 1 }
            .take(60)
            .toSet()

        val wanted = HashMap<String, String>()
        folders.forEach { wanted[it] = it }
        parents.forEach { wanted["P:$it"] = it }

        val iterator = mFolderObservers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!wanted.containsKey(entry.key)) {
                try {
                    entry.value.stopWatching()
                } catch (_: Throwable) {
                }
                iterator.remove()
            }
        }

        for ((key, path) in wanted) {
            if (mFolderObservers.containsKey(key)) continue
            if (!java.io.File(path).isDirectory) continue
            val isParent = key.startsWith("P:")
            try {
                val observer = object : android.os.FileObserver(path, mFolderEventsMask) {
                    override fun onEvent(event: Int, name: String?) {
                        // Alem das mudancas pedidas, o sistema envia "vigia removida" (IN_IGNORED) e
                        // "fila cheia" a cada stopWatching: antes cada uma contava como mudanca e
                        // disparava uma varredura completa, que recriava as vigias, e assim por diante.
                        if ((event and mFolderEventsMask) == 0) return
                        if (isParent && name != null) {
                            // Subpasta nova: reescaneia ela. Arquivo solto: reescaneia a propria pasta-pai.
                            val child = "$path/$name"
                            onFolderEvent(if (java.io.File(child).isDirectory) child else path)
                        } else {
                            onFolderEvent(path)
                        }
                    }
                }
                observer.startWatching()
                mFolderObservers[key] = observer
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopFolderWatchers() {
        mFolderObservers.values.forEach {
            try {
                it.stopWatching()
            } catch (_: Throwable) {
            }
        }
        mFolderObservers.clear()
        mChangedFolders.clear()
        mNeedFullRefresh = false
        mFlushScheduled = false
        mWatchHandler.removeCallbacks(mFlushChangesRunnable)
    }

    // Reescaneia UMA pasta e atualiza so ela na lista e no banco. Mesma logica da varredura
    // completa (gotDirectories), restrita a esta pasta. Devolve false se nao deu para tratar
    // aqui (o chamador faz a varredura completa).
    private fun refreshDirectoryNow(path: String): Boolean {
        try {
            if (isDestroyed || isFinishing) return true
            if (path == FAVORITES || path == RECYCLE_BIN || path == config.tempFolderPath) return false
            val dirFile = java.io.File(path)
            // Nao e pasta e nao esta na lista (arquivo solto, pasta que nunca existiu): nada a fazer.
            if (!dirFile.isDirectory && mLatestDirs.none { it.path == path }) return true

            val getImages = mIsPickImageIntent || mIsGetImageContentIntent
            val getVideos = mIsPickVideoIntent || mIsGetVideoContentIntent
            val getImagesOnly = getImages && !getVideos
            val getVideosOnly = getVideos && !getImages
            val sorting = config.getFolderSorting(path)
            val grouping = config.getFolderGrouping(path)
            val getProperDateTaken = config.directorySorting and SORT_BY_DATE_TAKEN != 0
                || sorting and SORT_BY_DATE_TAKEN != 0
                || grouping and GROUP_BY_DATE_TAKEN_DAILY != 0
                || grouping and GROUP_BY_DATE_TAKEN_MONTHLY != 0
                || grouping and GROUP_BY_DATE_TAKEN_YEARLY != 0
            val getProperLastModified = config.directorySorting and SORT_BY_DATE_MODIFIED != 0
                || sorting and SORT_BY_DATE_MODIFIED != 0
                || grouping and GROUP_BY_LAST_MODIFIED_DAILY != 0
                || grouping and GROUP_BY_LAST_MODIFIED_MONTHLY != 0
                || grouping and GROUP_BY_LAST_MODIFIED_YEARLY != 0
            // Antes dependia da ordenacao/exibicao estar ligada. Se o usuario nao estava
            // ordenando por tamanho, getProperFileSize era false e o size vinha 0 - a pasta
            // mostrava tamanho errado ou vazio. Aqui sempre calcula no caminho parcial.
            val getProperFileSize = true

            val fetcher = MediaFetcher(applicationContext)
            // Mapas do banco so quando o criterio de ordenacao precisa deles (carrega uma vez).
            val lastModifieds: HashMap<String, Long> = if (getProperLastModified) {
                mPartialLastModifieds ?: fetcher.getLastModifieds().also { mPartialLastModifieds = it }
            } else HashMap()
            val dateTakens: HashMap<String, Long> = if (getProperDateTaken) {
                mPartialDateTakens ?: fetcher.getDateTakens().also { mPartialDateTakens = it }
            } else HashMap()
            val favoritePaths = getFavoritePaths()

            fun listFolder(): ArrayList<Medium> = fetcher.getFilesFrom(
                curPath = path,
                isPickImage = getImagesOnly,
                isPickVideo = getVideosOnly,
                getProperDateTaken = getProperDateTaken,
                getProperLastModified = getProperLastModified,
                getProperFileSize = getProperFileSize,
                favoritePaths = favoritePaths,
                getVideoDurations = false,
                lastModifieds = lastModifieds,
                dateTakens = dateTakens,
                android11Files = null
            )

            val existing = mLatestDirs.firstOrNull { it.path == path }
            var curMedia = listFolder()
            var tentativasVazias = 0
            val maxTentativasVazias = if (existing == null) 5 else 1
            while (
                curMedia.isEmpty() &&
                dirFile.isDirectory &&
                tentativasVazias < maxTentativasVazias
            ) {
                // Pasta nova pode aparecer antes de o MediaStore terminar a indexacao.
                Thread.sleep(if (existing == null) 500L else 400L)
                curMedia = listFolder()
                tentativasVazias++
            }
            // A mudanca desta pasta e aplicada, na thread da tela, sobre a lista MAIS RECENTE. Antes
            // partia de uma copia tirada aqui: se uma varredura completa terminasse enquanto isto
            // rodava, esta copia velha sobrescrevia o resultado dela e pastas saiam e voltavam.
            var removeIt = false
            var changedDir: Directory? = null

            if (curMedia.isEmpty()) {
                if (existing == null) return true
                directoryDB.deleteDirPath(path)
                removeIt = true
            } else {
                val noMediaFolders = getNoMediaFoldersSync()
                if (existing == null) {
                    // Pasta nova: mesmas regras de visibilidade da varredura completa (ocultas,
                    // .nomedia, excluidas). So pastas ja visiveis chegam a este ponto atualizando.
                    val excluded: MutableSet<String> = if (config.temporarilyShowExcluded) HashSet() else config.excludedFolders
                    val noMediaStatuses = HashMap<String, Boolean>()
                    noMediaFolders.forEach { noMediaStatuses["$it/$NOMEDIA"] = true }
                    val visible = path.shouldFolderBeVisible(
                        excluded, config.includedFolders, config.shouldShowHidden, noMediaStatuses
                    ) { p, hasNoMedia -> noMediaStatuses[p] = hasNoMedia }
                    if (!visible) return true
                }
                val newDir = createDirectoryFromMedia(
                    path = path,
                    curMedia = curMedia,
                    albumCovers = config.parseAlbumCovers(),
                    hiddenString = getString(R.string.hidden),
                    includedFolders = config.includedFolders,
                    getProperFileSize = getProperFileSize,
                    noMediaFolders = noMediaFolders
                )

                if (existing == null) {
                    changedDir = newDir
                    Thread {
                        try {
                            directoryDB.insert(newDir)
                        } catch (_: Exception) {
                        }
                    }.start()
                } else {
                    existing.apply {
                        tmb = newDir.tmb
                        name = newDir.name
                        mediaCnt = newDir.mediaCnt
                        modified = newDir.modified
                        taken = newDir.taken
                        this@apply.size = newDir.size
                        types = newDir.types
                        sortValue = getDirectorySortingValue(curMedia, path, name, size, mediaCnt)
                        // A TELA le subfoldersMediaCount, nao mediaCnt (DirectoryAdapter.kt:1036).
                        // Sem esta linha o refresh por arrastar atualizava o valor no banco mas o
                        // numero na lista continuava o antigo - era o "puxar nao muda nada".
                        subfoldersMediaCount = newDir.mediaCnt
                    }
                    updateDBDirectory(existing)
                    changedDir = existing
                }

                val mediaForDb = curMedia
                Thread {
                    try {
                        mediaDB.insertAll(mediaForDb.filterNot {
                            com.goodwy.gallery.extensions.RecentlyDeletedPaths.isGone(it.path)
                        })
                    } catch (_: Exception) {
                    }
                }.start()

                val curMediaSet = HashSet<Any>(curMedia)
                getCachedMedia(path, getVideosOnly, getImagesOnly) {
                    val mediaToDelete = ArrayList<Medium>()
                    it.forEach { item ->
                        if (!curMediaSet.contains(item)) {
                            val medium = item as? Medium
                            if (medium?.path != null) mediaToDelete.add(medium)
                        }
                    }
                    mediaToDelete.forEach { mediaDB.deleteMediumPath(it.path) }
                }
            }

            mFolderMtimes[path] = resumoDaPasta(curMedia)
            com.goodwy.gallery.extensions.Right100Diag.add("principal: atualizacao parcial " + path + " midias=" + curMedia.size + " acao=" +
                (if (curMedia.isEmpty()) "remover" else if (existing == null) "adicionar" else "atualizar"))
            val toApply = changedDir
            val remove = removeIt
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val latest = ArrayList(mLatestDirs)
                val idx = latest.indexOfFirst { it.path == path }
                if (remove) {
                    if (idx >= 0) latest.removeAt(idx)
                } else if (toApply != null) {
                    if (idx < 0) latest.add(toApply) else if (latest[idx] !== toApply) latest[idx] = toApply
                }
                checkPlaceholderVisibility(latest)
                setupAdapter(latest)
            }
            return true
        } catch (e: Throwable) {
            com.goodwy.gallery.App.logGesture("DIRDIAG atualizacao parcial falhou path=" + path + " erro=" + e)
            return false
        }
    }

    private fun logSearchTyped(text: String) {
        com.goodwy.gallery.extensions.Right100Diag.add("principal: digitou na pesquisa '" + text + "' (pastas na lista base=" + mDirsIgnoringSearch.size + ")")
    }

    private fun checkLastMediaChanged(first: Boolean = false) {
        if (isDestroyed) {
            return
        }

        mLastMediaHandler.postDelayed({
            ensureBackgroundThread {
                if (!mBaselineReady) {
                    captureBaseline()
                    com.goodwy.gallery.extensions.Right100Diag.add("principal: checagem periodica tirou a linha base (pronta=" + mBaselineReady + ")")
                    mLastMediaHandler.removeCallbacksAndMessages(null)
                    checkLastMediaChanged()
                    return@ensureBackgroundThread
                }
                val mediaId = getLatestMediaId()
                val mediaDateId = getLatestMediaByDateId()
                val totalNow = curTotalMediaItems()
                // So compara o total quando a linha base ja foi tirada (>= 0).
                val totalChanged = totalNow >= 0 && mLastTotalMediaItems >= 0 && totalNow != mLastTotalMediaItems
                if (mLatestMediaId != mediaId || mLatestMediaDateId != mediaDateId || totalChanged) {
                    com.goodwy.gallery.extensions.Right100Diag.add("principal: checagem periodica viu mudanca (id/data/total)")
                    // Nao atualiza a linha base aqui: getDirectories() tira uma nova ao iniciar.
                    // Se ja ha varredura em andamento, tenta de novo no proximo ciclo em vez de
                    // perder a mudanca (antes a checagem parava de rodar nesse caso).
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        if (isScanBusy()) {
                            mRescanPending = true
                            mLastMediaHandler.removeCallbacksAndMessages(null)
                            checkLastMediaChanged()
                        } else {
                            getDirectories()
                        }
                    }
                } else {
                    if (mLastTotalMediaItems < 0 && totalNow >= 0) mLastTotalMediaItems = totalNow
                    mLastMediaHandler.removeCallbacksAndMessages(null)
                    checkLastMediaChanged()
                }
            }
        }, LAST_MEDIA_CHECK_PERIOD)
    }

    private fun checkRecycleBinItems() {
        if (System.currentTimeMillis() < 0L) {
            // LIMPEZA AUTOMATICA DESATIVADA de proposito: este bloco apagava da lixeira
            // tudo com mais de MONTH_MILLISECONDS (1 mes). A lixeira nao tem prazo; so o
            // botao "Esvaziar Lixeira" remove itens. O codigo antigo fica aqui, inativo.
            // Para reativar: troque a linha acima pela condicao original do git.
            config.lastBinCheck = System.currentTimeMillis()
            Handler().postDelayed({
                ensureBackgroundThread {
                    try {
                        val filesToDelete = mediaDB.getOldRecycleBinItems(
                            System.currentTimeMillis() - MONTH_MILLISECONDS
                        )
                        filesToDelete.forEach {
                            if (File(it.path.replaceFirst(RECYCLE_BIN, trashRootPath)).delete()) {
                                mediaDB.deleteMediumPath(it.path)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }, 3000L)
        }
    }

    // exclude probably unwanted folders, for example facebook stickers are split between hundreds of separate folders like
    // /storage/emulated/0/Android/data/com.facebook.orca/files/stickers/175139712676531/209575122566323
    // /storage/emulated/0/Android/data/com.facebook.orca/files/stickers/497837993632037/499671223448714
    private fun excludeSpamFolders() {
        ensureBackgroundThread {
            try {
                val internalPath = internalStoragePath
                val checkedPaths = ArrayList<String>()
                val oftenRepeatedPaths = ArrayList<String>()
                val paths = mDirs
                    .map { it.path.removePrefix(internalPath) }
                    .toMutableList() as ArrayList<String>
                paths.forEach {
                    val parts = it.split("/")
                    var currentString = ""
                    for (i in 0 until parts.size) {
                        currentString += "${parts[i]}/"

                        if (!checkedPaths.contains(currentString)) {
                            val cnt = paths.count { it.startsWith(currentString) }
                            if (cnt > 50 && currentString.startsWith("/Android/data", true)) {
                                oftenRepeatedPaths.add(currentString)
                            }
                        }

                        checkedPaths.add(currentString)
                    }
                }

                val substringToRemove = oftenRepeatedPaths.filter {
                    val path = it
                    it == "/" || oftenRepeatedPaths.any { it != path && it.startsWith(path) }
                }

                oftenRepeatedPaths.removeAll(substringToRemove)
                val OTGPath = config.OTGPath
                oftenRepeatedPaths.forEach {
                    val file = File("$internalPath/$it")
                    if (getDoesFilePathExist(file.absolutePath, OTGPath)) {
                        config.addExcludedFolder(file.absolutePath)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun getFoldersWithMedia(path: String): HashSet<String> {
        val folders = HashSet<String>()
        try {
            val files = File(path).listFiles()
            if (files != null) {
                files.sortBy { !it.isDirectory }
                for (file in files) {
                    if (file.isDirectory && !file.startsWith("${config.internalStoragePath}/Android")) {
                        folders.addAll(getFoldersWithMedia(file.absolutePath))
                    } else if (file.isFile && file.isMediaFile()) {
                        folders.add(file.parent ?: "")
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }

        return folders
    }

    override fun refreshItems() {
        getDirectories()
    }

    override fun recheckPinnedFolders() {
        ensureBackgroundThread {
            gotDirectories(movePinnedDirectoriesToFront(getCurrentlyDisplayedDirs()))
        }
    }

    override fun updateDirectories(directories: ArrayList<Directory>) {
        ensureBackgroundThread {
            storeDirectoryItems(directories)
            removeInvalidDBDirectories()
        }
    }

    private fun checkWhatsNewDialog() {
        val preferences = getSharedPreferences(WHATS_NEW_PREFS, MODE_PRIVATE)
        if (mWhatsNewShownForSession || preferences.getBoolean(WHATS_NEW_ROUND_KEY, false)
            || isFinishing || isDestroyed || !hasWindowFocus()
        ) return

        mWhatsNewShownForSession = true
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dpToPx(this@MainActivity), 0, 24.dpToPx(this@MainActivity), 0)
        }
        val message = TextView(this).apply {
            text = getString(R.string.round11_whats_new_message)
            setTextColor(getProperTextColor())
            textSize = 16f
            setPadding(0, 8.dpToPx(this@MainActivity), 0, 8.dpToPx(this@MainActivity))
        }
        val dontShowAgain = CheckBox(this).apply {
            text = getString(R.string.round11_whats_new_dont_show)
            setTextColor(getProperTextColor())
            isChecked = false
        }
        content.addView(message, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        content.addView(dontShowAgain, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

        AlertDialog.Builder(this)
            .setTitle(R.string.round11_whats_new_title)
            .setView(content)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (dontShowAgain.isChecked) {
                    preferences.edit().putBoolean(WHATS_NEW_ROUND_KEY, true).apply()
                }
            }
            .show()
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
            val oldAdapter = binding.directoriesGrid.adapter
            val scrollPosition = (binding.directoriesGrid.layoutManager as? GridLayoutManager)?.findFirstVisibleItemPosition() ?: 0

            // Save the adapter
            binding.directoriesGrid.adapter = null

            // Creating a new layoutManager
            val newLayoutManager = MyGridLayoutManager(this, config.dirColumnCnt).apply {
                orientation = RecyclerView.HORIZONTAL
                spanCount = config.dirColumnCnt
            }

            binding.directoriesGrid.layoutManager = newLayoutManager
            binding.directoriesGrid.adapter = oldAdapter
            binding.directoriesGrid.scrollToPosition(scrollPosition)
        }
    }
}
