@file:androidx.annotation.OptIn(markerClass = [UnstableApi::class])

package com.goodwy.gallery.fragments

import com.goodwy.gallery.helpers.MiniaturaPermanente
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.os.Handler
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.provider.MediaStore
import android.widget.ImageView
import android.widget.RelativeLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.core.view.updateLayoutParams
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.bumptech.glide.Glide
import com.goodwy.commons.extensions.*
import com.goodwy.commons.helpers.DEFAULT_ANIMATION_DURATION
import com.goodwy.commons.helpers.ensureBackgroundThread
import com.goodwy.commons.views.MySeekBar
import com.goodwy.gallery.R
import com.goodwy.gallery.activities.BaseViewerActivity
import com.goodwy.gallery.activities.VideoActivity
import com.goodwy.gallery.databinding.PagerVideoItemBinding
import com.goodwy.gallery.extensions.config
import com.goodwy.gallery.extensions.getActionBarHeight
import com.goodwy.gallery.extensions.getBottomActionsHeight
import com.goodwy.gallery.extensions.getFormattedDuration
import com.goodwy.gallery.extensions.getFriendlyMessage
import com.goodwy.gallery.extensions.launchGesturePlayer
import com.goodwy.gallery.helpers.*
import com.goodwy.gallery.interfaces.PlaybackSpeedListener
import com.goodwy.gallery.models.Medium
import com.goodwy.gallery.views.MediaSideScroll
import java.io.File
import java.text.DecimalFormat
import androidx.core.net.toUri
import kotlin.math.max
import kotlin.math.abs
import com.alexvasilkov.gestures.GestureController
import com.alexvasilkov.gestures.State

class VideoFragment : ViewPagerFragment(), TextureView.SurfaceTextureListener,
    SeekBar.OnSeekBarChangeListener, PlaybackSpeedListener {
    companion object {
        private const val PROGRESS = "progress"
        private const val UPDATE_INTERVAL_MS = 16L
        private const val TOUCH_HOLD_DURATION_MS = 500L
        private const val TOUCH_HOLD_SPEED_MULTIPLIER = 2.0f
        private const val TOUCH_SLOP_DIVIDER = 3
        // Quanto tempo entre previas de seek durante o arrasto da barra. 200 ms = 5 por
        // segundo, em vez de um por pixel. Com um seek EXATO por movimento o player
        // cancelava cada um antes de terminar e NENHUM chegava ao fim: ao soltar o dedo
        // todo o trabalho ainda estava por fazer, e a imagem demorava a aparecer.
        private const val ARRASTO_PREVIA_MS = 200L
        // false = o video continua tocando enquanto o dedo arrasta e mostra o quadro do
        // ponto escolhido na hora. true = pausa durante o arrasto, como era antes.
        private const val ARRASTO_PAUSA = false
    }

    private var mIsFullscreen = false
    private var mHasVideoInitialZoom = false
    private var mVideoInitialZoom = 1f
    private var mCurrentVideoZoom = 1f
    private var mDoubleTapDragActive = false
    private var mDoubleTapDragMoved = false
    private var mDoubleTapDragStartY = 0f
    private var mDoubleTapDragLastY = 0f
    private var mDoubleTapDragX = 0f
    private var mDoubleTapDragPivotY = 0f
    private var mWasFragmentInit = false
    private var mIsPanorama = false
    private var mIsFragmentVisible = false
    private var mIsDragged = false
    private var mWasVideoStarted = false
    private var mWasPlayerInited = false
    private var mWasLastPositionRestored = false
    private var mIsPlayerPrepared = false
    private var mPlayOnPrepared = false
    private var mCurrTime = 0L
    private var mDuration = 0L
    private var mUltimoSegundo = -1L
    private var mPositionWhenInit = 0L
    private var mPositionAtPause = 0L
    var mIsPlaying = false

    private var mExoPlayer: ExoPlayer? = null
    private var mVideoSize = Point(1, 1)
    private var mLastPlayerVideoWidth = 0
    private var mLastPlayerVideoHeight = 0
    // Thread dedicada para o timer do seekbar: evita 60 callbacks/s no main thread
    // enquanto o decoder de vídeo está rodando na mesma prioridade.
    private var mTimerHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val mMainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var mTimerRunnable: Runnable? = null  // referencia para poder cancelar o loop
    private var mPendingInstantTap: Runnable? = null
    private val mPendingPlayRunnable = Runnable {
        if (mIsFragmentVisible && !mIsPlaying && isAdded && !mUsuarioPausou) playVideo()
    }
    private var mSurfaceTexture: SurfaceTexture? = null
    private var mSurface: Surface? = null

    private var mStoredShowExtendedDetails = false
    private var mStoredHideExtendedDetails = false
    private var mStoredBottomActions = true
    private var mStoredExtendedDetails = 0
    private var mStoredRememberLastVideoPosition = false
    private var mOriginalPlaybackSpeed = 1f
    private var mIsLongPressActive = false
    // Verdadeiro quando a pausa foi pedida pelo usuario (botao ou duplo toque).
    // Sem isso, dialogo/menu fechando com autoplay ligado chamava playVideo() e o
    // video voltava a tocar sozinho por cima da pausa.
    private var mUsuarioPausou = false
    private var mHasAudio = true
    private var mBecameVisibleAt = 0L

    private val mTouchHoldRunnable = Runnable {
        // Pausado nao acelera: era daqui que vinha a sensacao de "ativou sozinho".
        if (!mIsPlaying) return@Runnable
        mView.parent.requestDisallowInterceptTouchEvent(true)
        mIsLongPressActive = true
        com.goodwy.gallery.extensions.Right100Diag.add("viddiag 2x ON")
        mOriginalPlaybackSpeed = mExoPlayer?.playbackParameters?.speed ?: mConfig.playbackSpeed
        mView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        updatePlaybackSpeed(TOUCH_HOLD_SPEED_MULTIPLIER)
        mPlaybackSpeedPill.fadeIn()
    }

    private lateinit var mTimeHolder: View
    private lateinit var mBrightnessSideScroll: MediaSideScroll
    private lateinit var mVolumeSideScroll: MediaSideScroll
    private lateinit var binding: PagerVideoItemBinding
    private lateinit var mView: View
    private lateinit var mMedium: Medium
    private lateinit var mConfig: Config
    private lateinit var mTextureView: TextureView
    private lateinit var mCurrTimeView: TextView
    private lateinit var mPlayPauseButton: ImageView
    private lateinit var mSeekBar: SeekBar
    private lateinit var mPlaybackSpeedPill: TextView
    private var mTouchSlop = 0
    private var mInitialX = 0f
    private var mInitialY = 0f

    private var mVolumeController: VolumeController? = null
    private var mMuteInit: Boolean = false

    private fun getMediaUri(): Uri {
        if (mMedium.path.startsWith("content://")) return mMedium.path.toUri()
        return if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            mMedium.mediaStoreId > 0L &&
            !Environment.isExternalStorageManager()
        ) {
            ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), mMedium.mediaStoreId)
        } else {
            Uri.fromFile(File(mMedium.path))
        }
    }


    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val context = requireContext()
        val activity = requireActivity()
        val arguments = requireArguments()

        mMedium = arguments.getSerializable(MEDIUM) as Medium
        mConfig = context.config
        mTouchSlop = ViewConfiguration.get(context).scaledTouchSlop / TOUCH_SLOP_DIVIDER

        binding = PagerVideoItemBinding.inflate(inflater, container, false).apply {
            panoramaOutline.setOnClickListener { openPanorama() }
            bottomVideoTimeHolder.videoCurrTime.setOnClickListener { skip(false) }
            bottomVideoTimeHolder.videoDuration.setOnClickListener { skip(true) }
            videoHolder.setOnClickListener { toggleFullscreen() }
            videoPreview.setOnClickListener { toggleFullscreen() }
            bottomVideoTimeHolder.videoPlaybackSpeed.setOnClickListener { showPlaybackSpeedPicker() }
            bottomVideoTimeHolder.videoToggleMute.setOnClickListener {
                mConfig.muteVideos = !mConfig.muteVideos
                updatePlayerMuteState(showToast = true)
            }

            videoSurfaceFrame.controller.settings.swallowDoubleTaps = true
            videoSurfaceFrame.controller.settings.setDoubleTapEnabled(false)
            videoSurfaceFrame.controller.addOnStateChangeListener(object : GestureController.OnStateChangeListener {
                override fun onStateChanged(state: State) {
                    if (!mHasVideoInitialZoom) {
                        mVideoInitialZoom = state.zoom
                        mHasVideoInitialZoom = true
                    }
                    mCurrentVideoZoom = state.zoom
                }
            })

            videoPlayOutline.setOnClickListener {
                if (mConfig.gestureVideoPlayer) activity.launchGesturePlayer(mMedium.path)
                else togglePlayPause()
            }

            mPlayPauseButton = bottomVideoTimeHolder.videoTogglePlayPause
            mPlayPauseButton.beGoneIf(mConfig.visibleBottomActions and BOTTOM_ACTION_PLAY_PAUSE != 0)
            mPlayPauseButton.setOnClickListener { togglePlayPause() }

            bottomVideoTimeHolder.videoToggleMute.beGoneIf(mConfig.visibleBottomActions and BOTTOM_ACTION_MUTE != 0)

            mSeekBar = bottomVideoTimeHolder.videoSeekbar
            mPlaybackSpeedPill = playbackSpeedPill
            mSeekBar.setOnSeekBarChangeListener(this@VideoFragment)
            mSeekBar.setOnClickListener { }

            mTimeHolder = bottomVideoTimeHolder.videoTimeHolder
            mCurrTimeView = bottomVideoTimeHolder.videoCurrTime
            mBrightnessSideScroll = videoBrightnessController
            mVolumeSideScroll = videoVolumeController
            mBrightnessSideScroll.onVerticalScroll = { mMainHandler.removeCallbacks(mTouchHoldRunnable); encerrarAceleracao() }
            mVolumeSideScroll.onVerticalScroll = { mMainHandler.removeCallbacks(mTouchHoldRunnable); encerrarAceleracao() }
            mTextureView = videoSurface
            mTextureView.surfaceTextureListener = this@VideoFragment

            val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    mPendingInstantTap?.let { mMainHandler.removeCallbacks(it) }
                    val x = e.rawX
                    val y = e.rawY
                    val pending = Runnable {
                        mPendingInstantTap = null
                        if (!isAdded || !mIsFragmentVisible) return@Runnable
                        // Toque em cima da barra de tempo/botoes nao esconde a interface:
                        // era isto que fazia o botao de pause "sumir" logo depois de usado.
                        if (::mTimeHolder.isInitialized && isTouchInside(mTimeHolder, x, y)) return@Runnable
                        if (!mConfig.allowInstantChange) {
                            toggleFullscreen()
                        } else {
                            val instantWidth = mView.width / 7
                            when {
                                x <= instantWidth -> listener?.goToPrevItem()
                                x >= mView.width - instantWidth -> listener?.goToNextItem()
                                else -> toggleFullscreen()
                            }
                        }
                    }
                    mPendingInstantTap = pending
                    // Era doubleTapTimeout / 2 (150 ms). Duplo toque humano leva 200-300 ms,
                    // entao o primeiro toque executava a acao antes do segundo chegar e o
                    // duplo toque fazia duas coisas. Com o tempo cheio do sistema, o segundo
                    // toque cancela o pendente como deveria.
                    mMainHandler.postDelayed(pending, ViewConfiguration.getDoubleTapTimeout().toLong())
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean = true

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    mPendingInstantTap?.let {
                        mMainHandler.removeCallbacks(it)
                        mPendingInstantTap = null
                    }
                    mDoubleTapDragActive = true
                    mDoubleTapDragMoved = false
                    mDoubleTapDragStartY = e.y
                    mDoubleTapDragLastY = e.y
                    mDoubleTapDragX = e.x
                    mDoubleTapDragPivotY = e.y
                    return true
                }
            })

            videoPreview.setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    com.goodwy.gallery.App.logGesture("videoPreview gate (no gating - always calls handleEvent)")
                }
                handleEvent(event)
                // O preview tambem precisa fechar o ciclo do long-press. Antes so o
                // videoSurfaceFrame chamava handleTouchHoldEvent: toque iniciado na
                // miniatura deixava o runnable de 500 ms vivo e o 2x disparava sozinho.
                handleTouchHoldEvent(event)
                updateVerticalGestureInterception(v, event)
                false
            }

            videoSurfaceFrame.setOnTouchListener { v, event ->
                // Antes exigia mHasVideoInitialZoom == true, que so fica true apos o
                // GestureController disparar um primeiro onStateChanged. Abrir o video e
                // puxar pra fechar ANTES de qualquer zoom (o caso comum) deixava isso
                // sempre false, bloqueando o fechamento sempre. Se ainda nao sabemos a
                // posicao de encaixe real, assume que esta nela (nada mudou ainda).
                val zoomedOut = !mHasVideoInitialZoom || abs(mCurrentVideoZoom - mVideoInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    com.goodwy.gallery.App.logGesture("videoSurfaceFrame gate hasInitialZoom=%b zoomedOut=%b currentZoom=%.3f initialZoom=%.3f isLongPress=%b".format(mHasVideoInitialZoom, zoomedOut, mCurrentVideoZoom, mVideoInitialZoom, mIsLongPressActive))
                }
                // O segundo toque só controla o zoom se houver arrasto vertical.
                if (mDoubleTapDragActive) {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_MOVE -> {
                            val deltaY = event.y - mDoubleTapDragLastY
                            if (abs(event.y - mDoubleTapDragStartY) > mTouchSlop) {
                                mDoubleTapDragMoved = true
                            }
                            if (mDoubleTapDragMoved && abs(deltaY) >= 1f) {
                                val controller = videoSurfaceFrame.controller
                                val state = controller.state
                                val zoomInicial = if (mHasVideoInitialZoom) mVideoInitialZoom else state.zoom
                                val zoomMaximo = maxOf(zoomInicial * 3f, zoomInicial + 1f)
                                val altura = videoSurfaceFrame.height.coerceAtLeast(1)
                                val fator = kotlin.math.exp((-deltaY / altura) * 2.5f).toFloat()
                                val novoZoom = (state.zoom * fator).coerceIn(zoomInicial, zoomMaximo)
                                state.zoomTo(novoZoom, mDoubleTapDragX, mDoubleTapDragPivotY)
                                controller.updateState()
                                mDoubleTapDragLastY = event.y
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            val arrastou = mDoubleTapDragMoved
                            mDoubleTapDragActive = false
                            mDoubleTapDragMoved = false
                            mPendingInstantTap?.let { mMainHandler.removeCallbacks(it) }
                            mPendingInstantTap = null
                            if (!arrastou && event.actionMasked == MotionEvent.ACTION_UP) {
                                handleDoubleTap(event.rawX)
                            }
                        }
                    }
                }

                // handleEvent precisa receber o ciclo inteiro do toque.
                // O zoom e validado dentro da decisao de fechamento, evitando
                // perder ACTION_DOWN/UP/CANCEL enquanto o zoom assenta.
                handleEvent(event) { zoomedOut }
                handleTouchHoldEvent(event)
                if (mIsLongPressActive) return@setOnTouchListener true
                // Bloquear ViewPager de interceptar quando detectar puxão vertical
                updateVerticalGestureInterception(v, event)
                // Uma unica chamada: com duas, o onSingleTapUp disparava em duplicidade
                // e o Runnable que abre os controles era cancelado e reagendado.
                gestureDetector.onTouchEvent(event)
                false
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.videoHolder) { _, insets ->
            val system = insets.getInsetsIgnoringVisibility(Type.systemBars())
            val pillTopMargin = system.top + resources.getActionBarHeight(context) +
                resources.getDimension(com.goodwy.commons.R.dimen.normal_margin).toInt()
            (mPlaybackSpeedPill.layoutParams as? RelativeLayout.LayoutParams)?.apply { setMargins(0, pillTopMargin, 0, 0) }
            binding.bottomActionsDummy.updateLayoutParams<ViewGroup.LayoutParams> {
                height = resources.getBottomActionsHeight() + system.bottom
            }
            insets
        }

        mView = binding.root


        if (!arguments.getBoolean(SHOULD_INIT_FRAGMENT, true)) return mView

        updatePlaybackSpeed(mConfig.playbackSpeed)
        storeStateVariables()
        // O poster vinha do URI do proprio video: o Glide abria o arquivo e decodificava
        // um frame inteiro - e fazia o mesmo no fragmento vizinho, que o pager cria a cada
        // troca, durante a reproducao do video atual. Para um lugar-placeholder de tela
        // cheia, a miniatura de 320 px do disco basta e custa uma fracao disso.
        val poster = try {
            MiniaturaPermanente.existente(context ?: requireContext(), mMedium.path)
        } catch (_: Exception) {
            null
        }
        Glide.with(context).load(poster ?: getMediaUri()).into(binding.videoPreview)

        if (!mIsFragmentVisible && activity is VideoActivity) mIsFragmentVisible = true
        mIsFullscreen = listener?.isFullScreen() == true
        initTimeHolder()

        ensureBackgroundThread {
            activity.getVideoResolution(mMedium.path)?.apply { mVideoSize.x = x; mVideoSize.y = y }
        }

        if (mIsPanorama) {
            binding.apply {
                panoramaOutline.beVisible(); videoPlayOutline.beGone()
                mVolumeSideScroll.beGone(); mBrightnessSideScroll.beGone()
                Glide.with(context).load(mMedium.path).into(videoPreview)
            }
        }

        if (!mIsPanorama) {
            if (savedInstanceState != null) mCurrTime = savedInstanceState.getLong(PROGRESS, 0L)
            mWasFragmentInit = true
            setVideoSize()
            binding.apply {
                mBrightnessSideScroll.initialize(activity, slideInfo, true, container,
                    singleTap = { _, _ -> if (mConfig.allowInstantChange) listener?.goToPrevItem() else toggleFullscreen() },
                    doubleTap = { _, _ -> doSkip(false) }
                )
                mVolumeSideScroll.initialize(activity, slideInfo, false, container,
                    singleTap = { _, _ -> if (mConfig.allowInstantChange) listener?.goToNextItem() else toggleFullscreen() },
                    doubleTap = { _, _ -> doSkip(true) }
                )
                videoSurface.onGlobalLayout {
                    if (mIsFragmentVisible && mConfig.autoplayVideos && !mConfig.gestureVideoPlayer) playVideo()
                }
            }
        }

        setupVideoDuration()
        if (mStoredRememberLastVideoPosition) restoreLastVideoSavedPosition()

        mVolumeController = VolumeController(context) { _ ->
            updatePlayerMuteState()
        }

        return mView
    }

    override fun onResume() {
        super.onResume()
        mConfig = requireContext().config
        requireActivity().updateTextColors(binding.videoHolder)
        val allowVideoGestures = mConfig.allowVideoGestures
        mTextureView.beGoneIf(mConfig.gestureVideoPlayer || mIsPanorama)
        binding.videoSurfaceFrame.beGoneIf(mTextureView.isGone())
        mVolumeSideScroll.beVisibleIf(allowVideoGestures && !mIsPanorama)
        mBrightnessSideScroll.beVisibleIf(allowVideoGestures && !mIsPanorama)
        checkExtendedDetails()
        initTimeHolder()
        storeStateVariables()
        context?.let {
            (mSeekBar as MySeekBar?)!!.setColors(it.getProperTextColor(), it.getProperPrimaryColor(),
                if (!mConfig.blackBackground) it.getProperTextColor() else resources.getColor(com.goodwy.commons.R.color.white))
        }
    }

    override fun onPause() {
        super.onPause()
        storeStateVariables()
        encerrarAceleracao()
        pauseVideo(updateActivityControls = false)
        if (mStoredRememberLastVideoPosition && mIsFragmentVisible && mWasVideoStarted) saveVideoProgress()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activity?.isChangingConfigurations == false) cleanup()
        if (::mVolumeSideScroll.isInitialized) mVolumeSideScroll.cleanup()
        mVolumeController?.destroy()
        mVolumeController = null
    }

    override fun setMenuVisibility(menuVisible: Boolean) {
        super.setMenuVisibility(menuVisible)
        if (mIsFragmentVisible && !menuVisible) {
            pauseVideo(updateActivityControls = false)
            mTimerRunnable?.let { mMainHandler.removeCallbacks(it) }
            mTimerRunnable = null
        }
        mIsFragmentVisible = menuVisible
        if (mWasFragmentInit && menuVisible && mConfig.autoplayVideos && !mConfig.gestureVideoPlayer && !mUsuarioPausou) playVideo()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        setVideoSize()
        binding.videoSurfaceFrame.onGlobalLayout {
            mHasVideoInitialZoom = false
            binding.videoSurfaceFrame.controller.resetState()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(PROGRESS, mCurrTime)
    }

    private fun storeStateVariables() {
        mConfig.apply {
            mStoredShowExtendedDetails = showExtendedDetails
            mStoredHideExtendedDetails = hideExtendedDetails
            mStoredExtendedDetails = extendedDetails
            mStoredBottomActions = bottomActions
            mStoredRememberLastVideoPosition = rememberLastVideoPosition
        }
    }

    private fun saveVideoProgress() {
        if (!videoEnded()) {
            mConfig.saveLastVideoPosition(mMedium.path, (mExoPlayer?.currentPosition ?: mPositionAtPause).toInt() / 1000)
        }
    }

    private fun restoreLastVideoSavedPosition() {
        val seconds = mConfig.getLastVideoPosition(mMedium.path)
        if (seconds > 0) { mPositionAtPause = seconds * 1000L; setPosition(seconds * 1000L) }
    }

    private fun setupTimeHolder() {
        mSeekBar.max = mDuration.toInt()
        binding.bottomVideoTimeHolder.videoDuration.text = mDuration.getFormattedDuration()
        setupTimer()
    }

    private fun setupTimer() {
        // Cancela qualquer loop anterior antes de criar um novo;
        // sem isso cada chamada acumula um Runnable no mMainHandler
        // => multiplos updates de UI e multiplos audios simultaneos.
        mTimerRunnable?.let { mMainHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                if (mExoPlayer != null && !mIsDragged && mIsPlaying) {
                    mCurrTime = mExoPlayer!!.currentPosition
                    mSeekBar.progress = mCurrTime.toInt()
                    // A barra continua a 60 Hz: setProgress e' barato. O que saia caro era
                    // reescrever o texto e formatar a string 60 vezes por segundo - medida,
                    // layout e uma alocacao por quadro, alimentando o GC no meio do video.
                    // O numero mostrado e' em segundos, entao 1 atualizacao por segundo
                    // exibe exatamente a mesma coisa.
                    val segundos = mCurrTime / 1000L
                    if (segundos != mUltimoSegundo) {
                        mUltimoSegundo = segundos
                        mCurrTimeView.text = mCurrTime.getFormattedDuration()
                    }
                }
                if (mIsPlaying) {
                    mMainHandler.postDelayed(this, UPDATE_INTERVAL_MS)
                }
            }
        }
        mTimerRunnable = runnable
        mMainHandler.post(runnable)
    }

    private fun initExoPlayer() {
        if (activity == null || mConfig.gestureVideoPlayer || mIsPanorama || mExoPlayer != null) return
        val uri = getMediaUri()
        // Não abra o arquivo manualmente na UI e não reutilize um DataSource já fechado.
        // O Media3 abre o URI de forma assíncrona; o caminho anterior podia bloquear o
        // primeiro toque e ainda deixar a fonte inválida depois de uma troca animada.
        val loadControl = DefaultLoadControl.Builder()
            // 3o E 4o ARGUMENTOS EM ZERO. Eram EXOPLAYER_MIN_BUFFER_MS (500 ms): significam
            // "so comece a tocar com 500 ms ja no buffer" e sao cobrados depois de CADA seek.
            // Mesmo com o ponto pronto, o player esperava meio segundo de proposito.
            .setBufferDurationsMs(EXOPLAYER_MIN_BUFFER_MS, EXOPLAYER_MAX_BUFFER_MS, 0, 0)
            .setPrioritizeTimeOverSizeThresholds(true).build()
        mExoPlayer = ExoPlayer.Builder(requireContext())
            .setMediaSourceFactory(DefaultMediaSourceFactory(requireContext()))
            // CLOSEST_SYNC = PULA PARA O KEYFRAME MAIS PROXIMO, SEM DECODIFICAR ATE O PONTO.
            // Era PREVIOUS_SYNC (keyframe anterior, errava sempre para tras).
            .setSeekParameters(SeekParameters.CLOSEST_SYNC).setLoadControl(loadControl).build().apply {
                if (mConfig.loopVideos && listener?.isSlideShowActive() == false) repeatMode = Player.REPEAT_MODE_ONE
                setPlaybackSpeed(mConfig.playbackSpeed)
                setMediaItem(MediaItem.fromUri(uri))
                setAudioAttributes(AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
                // A reprodução real só começa por playVideo(), que também consome um
                // toque ocorrido antes de STATE_READY.
                playWhenReady = false
                prepare()
                mSurface?.let { setVideoSurface(it) }
                initListeners()
            }
        updatePlayerMuteState()
    }

    private fun ExoPlayer.initListeners() {
        addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, @Player.DiscontinuityReason reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) { mSeekBar.progress = 0; mCurrTimeView.text = 0.getFormattedDuration() }
            }
            override fun onPlaybackStateChanged(@Player.State state: Int) {
                when (state) { Player.STATE_READY -> videoPrepared(); Player.STATE_ENDED -> videoCompleted() }
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val width = videoSize.width
                val height = (videoSize.height / videoSize.pixelWidthHeightRatio).toInt()
                if (width == mLastPlayerVideoWidth && height == mLastPlayerVideoHeight) return
                mLastPlayerVideoWidth = width
                mLastPlayerVideoHeight = height
                mVideoSize.x = width
                mVideoSize.y = height
                setVideoSize()
            }
            override fun onPlayerErrorChanged(error: PlaybackException?) {
                binding.errorMessageHolder.errorMessage.apply {
                    if (error != null) {
                        binding.videoPreview.beGone(); binding.videoPlayOutline.beGone()
                        text = error.getFriendlyMessage(context)
                        setTextColor(if (context.config.blackBackground) Color.WHITE else context.getProperTextColor()); fadeIn()
                    } else { beGone(); binding.videoPlayOutline.beVisible() }
                }
            }
            override fun onTracksChanged(tracks: Tracks) {
                mHasAudio = tracks.containsType(C.TRACK_TYPE_AUDIO); updatePlayerMuteState()
            }
            override fun onRenderedFirstFrame() {
                com.goodwy.gallery.App.logGesture("VIDDIAG primeiro quadro " + (android.os.SystemClock.uptimeMillis() - mBecameVisibleAt) + "ms apos ficar visivel")
            }
        })
    }

    private fun toggleFullscreen() = listener?.fragmentClicked()

    private fun handleDoubleTap(x: Float) {
        val viewWidth = mView.width; val instantWidth = viewWidth / 7
        when { x <= instantWidth -> doSkip(false); x >= viewWidth - instantWidth -> doSkip(true); else -> togglePlayPause() }
    }

    private fun checkExtendedDetails() {
        if (mConfig.showExtendedDetails) {
            binding.videoDetails.apply {
                text = getMediumExtendedDetails(mMedium); beVisibleIf(text.isNotEmpty())
                alpha = if (!mConfig.hideExtendedDetails || !mIsFullscreen) 1f else 0f
                (activity as? BaseViewerActivity)?.applyProperHorizontalInsets(this)
            }
        } else binding.videoDetails.beGone()
    }

    private fun initTimeHolder() {
        mTimeHolder.beGoneIf(mIsFullscreen); mTimeHolder.alpha = if (mIsFullscreen) 0f else 1f
        (activity as? BaseViewerActivity)?.applyProperHorizontalInsets(mTimeHolder)
        if (mConfig.gestureVideoPlayer) return
        binding.bottomVideoTimeHolder.videoFillScreen.beGone()
        binding.bottomVideoTimeHolder.videoStretch.apply {
            beVisible()
            fun updateIcon() {
                setImageResource(when {
                    mConfig.videoFillMode == 2 -> R.drawable.ic_maximize_vector
                    else -> R.drawable.ic_crop_free
                })
            }
            // Garante que um fill residual de versao anterior seja resetado
            // Antes rodava a CADA onResume, zerando a preferencia do usuario.
            if (mConfig.videoFillScreen && mConfig.videoFillMode != 2) { mConfig.videoFillScreen = false }
            updateIcon()
            setOnClickListener {
                if (mConfig.videoFillMode != 2) {
                    mConfig.videoFillMode = 2; mConfig.videoFillScreen = false
                } else {
                    mConfig.videoFillMode = 0; mConfig.videoFillScreen = false
                }
                setVideoSize(); updateIcon()
            }
        }
    }

    // Antes era TODO(...), que derrubava o app (NotImplementedError). Sem visualizador, apenas avisa.
    private fun openPanorama() {
        activity?.let { android.widget.Toast.makeText(it, "Visualizador de panorama indisponível", android.widget.Toast.LENGTH_SHORT).show() }
    }

    // Usado por BaseViewerActivity para decidir se o arrasto pode fechar o visualizador.
    override fun isZoomedOutForDismiss(): Boolean =
        !mHasVideoInitialZoom || abs(mCurrentVideoZoom - mVideoInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE

    override fun getDismissAreaMode(rawX: Float, rawY: Float): Int {
        if (!::mTimeHolder.isInitialized) return DISMISS_AREA_FREE
        return when {
            // Seekbar e botoes: arrastar ali nunca deve fechar.
            isTouchInside(mTimeHolder, rawX, rawY) -> DISMISS_AREA_BLOCKED
            ::mBrightnessSideScroll.isInitialized && isTouchInside(mBrightnessSideScroll, rawX, rawY) -> DISMISS_AREA_STRIP
            ::mVolumeSideScroll.isInitialized && isTouchInside(mVolumeSideScroll, rawX, rawY) -> DISMISS_AREA_STRIP
            else -> DISMISS_AREA_FREE
        }
    }

    override fun fullscreenToggled(isFullscreen: Boolean) {
        mIsFullscreen = isFullscreen
        // Os botoes de controle do video (play, seekbar, etc.) permanecem
        // sempre visiveis e clicaveis. O hide system UI e controlado pela
        // activity (barras superior e inferior).
        if (isFullscreen) {
            mTimeHolder.fadeOut()
            binding.bottomActionsDummy.fadeOut()
        } else {
            binding.bottomActionsDummy.beVisible()
            mTimeHolder.fadeIn()
        }
    }

    private fun showPlaybackSpeedPicker() {
        val fragment = PlaybackSpeedFragment()
        childFragmentManager.beginTransaction().add(fragment, fragment::class.java.simpleName).commit()
        fragment.setListener(this)
    }

    override fun updatePlaybackSpeed(speed: Float) {
        @SuppressLint("SetTextI18n")
        binding.bottomVideoTimeHolder.videoPlaybackSpeed.text = "${DecimalFormat("#.##").format(speed)}x"
        mExoPlayer?.setPlaybackSpeed(speed)
    }

    private fun skip(forward: Boolean) {
        if (mIsPanorama) return
        if (mExoPlayer == null) { playVideo(); return }
        mPositionAtPause = 0L; doSkip(forward)
    }

    private fun doSkip(forward: Boolean) {
        if (mExoPlayer == null) return
        // LIMITE SEGURO. Enquanto o container nao foi lido, duration devolve C.TIME_UNSET
        // (negativo); maxOf(duration, 0) virava 0 e coerceIn(0, 0) devolvia 0 nas DUAS
        // direcoes - avancar e retroceder 10 s jogavam o video para o inicio. Agora cai no
        // maximo da barra, que ja tem a duracao lida do arquivo.
        val dur = mExoPlayer!!.duration
        val limite = if (dur > 0L) dur else mSeekBar.max.toLong()
        if (limite <= 0L) return
        val curr = mExoPlayer!!.currentPosition
        val destino = if (forward) curr + FAST_FORWARD_VIDEO_MS else curr - FAST_FORWARD_VIDEO_MS
        setPosition(destino.coerceIn(0L, limite))
    }

    private var mLastSeekMs = 0L
    private val mSeekThrottleMs = 60L

    override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
        if (!fromUser) return
        val newPosition = progress.toLong()
        // A BARRA E O TEMPO ACOMPANHAM O DEDO NA HORA - e so isso que acontece em cada
        // movimento. O seek aqui era EXACT e disparado por pixel: o decoder voltava ao
        // keyframe anterior e decodificava ate o ponto, o player cancelava o seek seguinte
        // antes do fim e, ao soltar, nada tinha chegado. Era essa a demora.
        mSeekBar.progress = progress
        mCurrTimeView.text = newPosition.getFormattedDuration()
        if (mExoPlayer == null) {
            mPositionAtPause = newPosition
            playVideo()
            return
        }
        if (!mWasPlayerInited) {
            mPositionWhenInit = newPosition
            return
        }
        if (!mIsPlaying) mPositionAtPause = newPosition
        // PREVIA BARATA, NO MAXIMO A CADA ARRASTO_PREVIA_MS. CLOSEST_SYNC mostra o
        // keyframe mais proximo sem decodificar ate o ponto exato - custa uma fracao.
        val agora = android.os.SystemClock.elapsedRealtime()
        if (agora - mLastSeekMs < ARRASTO_PREVIA_MS) return
        mLastSeekMs = agora
        mExoPlayer!!.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        mExoPlayer!!.seekTo(newPosition)
    }

    override fun onStartTrackingTouch(seekBar: SeekBar) {
        if (mExoPlayer == null) return
        // O ARRASTO NAO DESLIGA MAIS O PLAYER. Antes daqui vinha
        // setSeekParameters(PREVIOUS_SYNC) + playWhenReady = false, e nada religava antes
        // de soltar: a barra andava e a imagem ficava parada. Se ARRASTO_PAUSA for true,
        // a pausa volta - mas ela nao era a causa da demora, e sim o seek EXACT por pixel.
        mExoPlayer!!.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        mIsDragged = true
        mLastSeekMs = 0L
        if (ARRASTO_PAUSA) mExoPlayer!!.playWhenReady = false
    }

    override fun onStopTrackingTouch(seekBar: SeekBar) {
        if (mIsPanorama) { openPanorama(); return }
        if (mExoPlayer == null) return
        // UM UNICO SEEK AO SOLTAR, EM EXACT: o quadro mostrado e o do ponto da barra.
        mExoPlayer!!.setSeekParameters(SeekParameters.EXACT)
        mExoPlayer!!.seekTo(mSeekBar.progress.toLong())
        mCurrTime = mSeekBar.progress.toLong()
        mUltimoSegundo = -1L
        mLastSeekMs = 0L
        if (mIsPlaying) mExoPlayer!!.playWhenReady = true
        mIsDragged = false
    }

    fun getMediumPath(): String = mMedium.path

    fun getCurrentVideoPositionMs(): Long = mExoPlayer?.currentPosition ?: mCurrTime

    fun captureCurrentFrame(): android.graphics.Bitmap? =
        try { mTextureView.getBitmap() } catch (_: Exception) { null }

    fun togglePlayPause() {
        if (activity == null || !isAdded) return
        if (mIsPlaying) {
            mUsuarioPausou = true
            com.goodwy.gallery.extensions.Right100Diag.add("viddiag pausa pedida pelo usuario")
            pauseVideo()
        } else {
            mUsuarioPausou = false
            playVideo()
        }
    }

    fun toggleMuteFromActivity() {
        if (!isAdded) return
        mConfig.muteVideos = !mConfig.muteVideos
        updatePlayerMuteState()
    }

    private fun updatePlayerMuteState(showToast: Boolean = false) {
        val isMuted = mConfig.muteVideos
        if (mHasAudio) { if (isMuted) mExoPlayer?.mute() else mExoPlayer?.unmute() }
        else if (showToast && mWasVideoStarted) activity?.toast(R.string.video_no_sound)
        binding.bottomVideoTimeHolder.videoToggleMute.setImageResource(when {
            !mHasAudio -> R.drawable.ic_vector_no_sound; isMuted -> R.drawable.ic_vector_speaker_off; else -> R.drawable.ic_vector_speaker_on
        })
        mMuteInit = true
    }

    fun playVideo() {
        if (mExoPlayer == null) {
            // A troca lateral pode deixar o click chegar antes de onSurfaceTextureAvailable.
            // Inicialize agora e consuma a intenção assim que o callback READY ocorrer.
            mPlayOnPrepared = true
            initExoPlayer()
            return
        }
        if (!mIsPlayerPrepared) {
            mPlayOnPrepared = true
            return
        }
        listener?.updatePlayPause(false)
        if (binding.videoPreview.isVisible()) { binding.videoPreview.beGone() }
        val wasEnded = videoEnded()
        if (wasEnded) setPosition(0)
        if (mStoredRememberLastVideoPosition && !mWasLastPositionRestored) { mWasLastPositionRestored = true; restoreLastVideoSavedPosition() }
        if (!wasEnded || !mConfig.loopVideos) mPlayPauseButton.setImageResource(R.drawable.ic_pause_vector)
        if (!mWasVideoStarted) binding.bottomVideoTimeHolder.videoPlaybackSpeed.text = "${DecimalFormat("#.##").format(mConfig.playbackSpeed)}x"
        mWasVideoStarted = true
        if (mIsPlayerPrepared) mIsPlaying = true
        if (mSurface != null) { mExoPlayer?.setVideoSurface(mSurface) }
        else if (mTextureView.surfaceTexture != null) {
            mSurface = Surface(mTextureView.surfaceTexture)
            mExoPlayer?.setVideoSurface(mSurface)
        }
        // Enquanto o video toca, a fila de miniaturas fica parada. Cada quadro de video dela
        // abre um decoder de video, e o aparelho tem UM decoder de hardware - o mesmo que o
        // player precisa para responder ao seek. Volta em pauseVideo() e em cleanup().
        FilaMiniaturas.pausar()
        mExoPlayer?.playWhenReady = true
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setupTimer()
    }

    private fun pauseVideo(updateActivityControls: Boolean = true) {
        if (mExoPlayer == null) return
        if (updateActivityControls) listener?.updatePlayPause(true)
        mIsPlaying = false
        FilaMiniaturas.retomar()
        if (!videoEnded()) mExoPlayer?.playWhenReady = false
        mPlayPauseButton.setImageResource(R.drawable.ic_play_vector)
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mPositionAtPause = mExoPlayer?.currentPosition ?: 0L
    }

    private fun videoEnded(): Boolean {
        val currentPos = mExoPlayer?.currentPosition ?: 0
        val duration = mExoPlayer?.duration ?: 0
        return currentPos != 0L && currentPos >= duration
    }

    private fun setPosition(milliseconds: Long) {
        // EXACT: o quadro mostrado e o do ponto escolhido (pular 10 s, restaurar posicao e
        // soltar a barra). Custa o tempo de decodificar desde o keyframe anterior.
        mExoPlayer?.setSeekParameters(SeekParameters.EXACT)
        mExoPlayer?.seekTo(milliseconds); mSeekBar.progress = milliseconds.toInt()
        mCurrTimeView.text = milliseconds.getFormattedDuration()
        if (!mIsPlaying) mPositionAtPause = milliseconds
    }

    private fun setupVideoDuration() {
        ensureBackgroundThread {
            mDuration = context?.getDuration(mMedium.path)?.times(1000L)?.coerceAtLeast(0L) ?: 0L
            activity?.runOnUiThread { setupTimeHolder(); setPosition(0) }
        }
    }

    private fun videoPrepared() {
        if (mDuration == 0L) {
            mDuration = mExoPlayer!!.duration
            setupTimeHolder()
            setPosition(mCurrTime)
        }
        if (mPositionWhenInit != 0L && !mWasPlayerInited) {
            setPosition(mPositionWhenInit)
            mPositionWhenInit = 0L
        }
        mIsPlayerPrepared = true
        mWasPlayerInited = true

        // Consome tanto um toque que chegou antes do READY quanto o autoplay configurado,
        // mas nunca inicia um player que já ficou escondido por uma troca de página.
        if (mIsFragmentVisible && (mPlayOnPrepared || mConfig.autoplayVideos) && !mIsPlaying && !mUsuarioPausou) {
            if (mPositionAtPause != 0L) {
                mExoPlayer?.seekTo(mPositionAtPause)
                mPositionAtPause = 0L
            }
            mPlayOnPrepared = false
            playVideo()
            updatePlaybackSpeed(mConfig.playbackSpeed)
        }
    }

    private fun videoCompleted() = listener?.videoEnded()

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        mSurfaceTexture = surface
        mSurface = Surface(surface)
        if (mExoPlayer != null) mExoPlayer!!.setVideoSurface(mSurface) else initExoPlayer()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        mSurfaceTexture = null
        mSurface = null
        // Retorna false (não true) - igual ao original. true diz ao Android "pode liberar essa
        // superfície agora"; se isso acontecer enquanto o player ainda está tocando (ex: durante
        // um detach/relayout temporário da view), o vídeo perde onde renderizar pra sempre,
        // mesmo depois de uma nova superfície ficar disponível - o áudio não é afetado por isso
        // e continua tocando normalmente, explicando a tela preta com áudio.
        return false
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}

    private fun setVideoSize() {
        val videoHeight = mVideoSize.y; val videoWidth = mVideoSize.x
        if (videoHeight == 0 || videoWidth == 0) return
        val view = mTextureView
        val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels

        when {
            mConfig.videoFillMode == 2 -> {
                // Esticado: MATCH_PARENT usa o tamanho real do frame (displayMetrics ignora barras de sistema)
                view.layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
                view.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
            }
            mConfig.videoFillScreen -> {
                // Fill: FitMethod.NONE impede o GestureFrameLayout de encolher o filho
                // (padrao INSIDE anulava o modo fill tornando-o identico ao normal)
                val screenRatio = screenWidth.toFloat() / screenHeight.toFloat()
                if (videoRatio > screenRatio) {
                    view.layoutParams.height = screenHeight
                    view.layoutParams.width = (screenHeight * videoRatio).toInt()
                } else {
                    view.layoutParams.width = screenWidth
                    view.layoutParams.height = (screenWidth / videoRatio).toInt()
                }
            }
            else -> {
                // Normal: encaixa com margem, sem recorte
                val margin = resources.getDimension(com.goodwy.commons.R.dimen.activity_margin).toInt()
                val viewHeight = screenHeight - margin
                val viewWidth = screenWidth - margin
                val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
                if (videoRatio > viewRatio) { view.layoutParams.width = viewWidth; view.layoutParams.height = (viewWidth / videoRatio).toInt() }
                else { view.layoutParams.width = (viewHeight * videoRatio).toInt(); view.layoutParams.height = viewHeight }
            }
        }
        view.requestLayout()
        // Aplica o novo FitMethod apos o layout medir o filho no novo tamanho
        binding.videoSurfaceFrame.onGlobalLayout {
            // resetState() muda o zoom de encaixe; sem isto a referencia ficava presa no valor antigo
            // e o puxao para fechar era sempre recusado depois de trocar o modo de tela do video.
            mHasVideoInitialZoom = false
            binding.videoSurfaceFrame.controller.resetState()
            if (mConfig.videoFillScreen) {
                // INSIDE fit encaixa o vídeo dentro do frame (letterbox/pillarbox).
                // scaleX/Y aplicam uma escala adicional ao TextureView para cobrir o frame.
                // As transformadas compõem: GestureFrameLayout translada o canvas,
                // scaleX/Y do filho escala sobre isso — resultado: fill com bordas recortadas. ✓
                val frameW = binding.videoSurfaceFrame.width.toFloat()
                val frameH = binding.videoSurfaceFrame.height.toFloat()
                if (view.width > 0 && view.height > 0) {
                    val scale = maxOf(frameW / view.width, frameH / view.height)
                    view.scaleX = scale
                    view.scaleY = scale
                }
            } else {
                view.scaleX = 1f
                view.scaleY = 1f
            }
        }
    }

    
fun onBecameVisible() {
    mIsFragmentVisible = true
    mBecameVisibleAt = android.os.SystemClock.uptimeMillis()
    if (!::mConfig.isInitialized) return
    updatePlayerMuteState()
    // O item pode virar primário antes do callback da TextureView. Se a superfície
    // já estiver disponível, prepare o player agora para que o primeiro toque não
    // seja perdido durante o efeito de transição.
    if (!mConfig.gestureVideoPlayer && !mIsPanorama) {
        if (mExoPlayer == null && ::mTextureView.isInitialized && mTextureView.isAvailable) {
            initExoPlayer()
        }
        // Se o player já existe mas parou, retoma a reprodução se autoplay estiver ativo
        if (mExoPlayer != null && !mIsPlaying && mConfig.autoplayVideos && !mUsuarioPausou) {
            mMainHandler.removeCallbacks(mPendingPlayRunnable)
            mMainHandler.postDelayed(mPendingPlayRunnable, 150L)
        }
    }
}


fun onBecameHidden() {
    mIsFragmentVisible = false
    mPlayOnPrepared = false
    mPendingInstantTap?.let { mMainHandler.removeCallbacks(it) }
    mMainHandler.removeCallbacks(mPendingPlayRunnable)
    mPendingInstantTap = null
    encerrarAceleracao()
    pauseVideo(updateActivityControls = false)
}

fun releasePlayerForFileOp() = cleanup()


    private fun cleanup() {
        FilaMiniaturas.retomar()
        mTimerRunnable?.let { mMainHandler.removeCallbacks(it) }
        mMainHandler.removeCallbacks(mPendingPlayRunnable)
        mPendingInstantTap?.let { mMainHandler.removeCallbacks(it) }
        mPendingInstantTap = null
        mTimerRunnable = null
        mExoPlayer?.release(); mExoPlayer = null
        mTimerHandler.removeCallbacksAndMessages(null)
    }

    /**
     * Devolve a velocidade normal e esconde a pilula do 2x. Idempotente: pode ser chamada
     * varias vezes sem efeito colateral. Centraliza o desligamento que antes existia so no
     * ACTION_UP - e por isso ficava preso quando o UP nao chegava.
     */
    private fun encerrarAceleracao() {
        if (!mIsLongPressActive) return
        mIsLongPressActive = false
        com.goodwy.gallery.extensions.Right100Diag.add("viddiag 2x OFF")
        updatePlaybackSpeed(mOriginalPlaybackSpeed)
        if (::mPlaybackSpeedPill.isInitialized) mPlaybackSpeedPill.fadeOut()
    }

    protected fun handleTouchHoldEvent(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mInitialX = event.rawX; mInitialY = event.rawY
                // Um 2x que sobrou do toque anterior nao pode continuar valendo.
                encerrarAceleracao()
                mMainHandler.removeCallbacks(mTouchHoldRunnable)
                mMainHandler.postDelayed(mTouchHoldRunnable, TOUCH_HOLD_DURATION_MS.toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                val distX = abs(event.rawX - mInitialX); val distY = abs(event.rawY - mInitialY)
                if (distX > mTouchSlop || distY > mTouchSlop) {
                    // Antes isto so zerava a flag: mover o dedo com o 2x ligado deixava o
                    // video travado em 2x ate trocar de midia, porque no ACTION_UP a
                    // condicao ja era falsa e a velocidade nunca voltava.
                    encerrarAceleracao()
                    mMainHandler.removeCallbacks(mTouchHoldRunnable)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                encerrarAceleracao()
                mMainHandler.removeCallbacks(mTouchHoldRunnable)
            }
        }
    }
}
