package com.goodwy.gallery.fragments

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.PictureDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.util.DisplayMetrics
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.graphics.drawable.toBitmapOrNull
import androidx.core.graphics.drawable.toDrawable
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.core.view.updateLayoutParams
import androidx.exifinterface.media.ExifInterface.*
import com.alexvasilkov.gestures.GestureController
import com.alexvasilkov.gestures.State
import com.bumptech.glide.Glide
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.DecodeFormat
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.resource.bitmap.Rotate
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.RequestOptions
import com.bumptech.glide.request.target.Target
import com.davemorrissey.labs.subscaleview.DecoderFactory
import com.davemorrissey.labs.subscaleview.ImageDecoder
import com.davemorrissey.labs.subscaleview.ImageRegionDecoder
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.github.penfeizhou.animation.apng.APNGDrawable
import com.github.penfeizhou.animation.avif.AVIFDrawable
import com.github.penfeizhou.animation.webp.WebPDrawable
import com.goodwy.commons.extensions.*
import com.goodwy.commons.helpers.DEFAULT_ANIMATION_DURATION
import com.goodwy.commons.helpers.ensureBackgroundThread
import com.goodwy.commons.helpers.isRPlus
import com.goodwy.gallery.R
import com.goodwy.gallery.activities.BaseViewerActivity
import com.goodwy.gallery.activities.PhotoActivity
import com.goodwy.gallery.activities.PhotoVideoActivity
import com.goodwy.gallery.activities.ViewPagerActivity
import com.goodwy.gallery.adapters.PortraitPhotosAdapter
import com.goodwy.gallery.databinding.PagerPhotoItemBinding
import com.goodwy.gallery.extensions.config
import com.goodwy.gallery.extensions.getBottomActionsHeight
import com.goodwy.gallery.extensions.sendFakeClick
import com.goodwy.gallery.helpers.*
import com.goodwy.gallery.models.Medium
import com.goodwy.gallery.svg.SvgSoftwareLayerSetter
import com.squareup.picasso.Callback
import com.bumptech.glide.load.MultiTransformation
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import jp.wasabeef.glide.transformations.BlurTransformation
import com.squareup.picasso.Picasso
import it.sephiroth.android.library.exif2.ExifInterface
import org.apache.sanselan.common.byteSources.ByteSourceInputStream
import org.apache.sanselan.formats.jpeg.JpegImageParser
import pl.droidsonroids.gif.InputSource
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

class PhotoFragment : ViewPagerFragment() {
    private val DEFAULT_DOUBLE_TAP_ZOOM = 2f
    private val ZOOMABLE_VIEW_LOAD_DELAY = 40L
    private val SAME_ASPECT_RATIO_THRESHOLD = 0.01

    private val WEIRD_DEVICES = arrayListOf(
        "motorola xt1685",
        "google nexus 5x"
    )

    var mCurrentRotationDegrees = 0
    private var mIsFragmentVisible = false
    private var mIsFullscreen = false
    private var mWasInit = false
    private var mIsPanorama = false
    private var mIsSubsamplingVisible = false
    private var mShouldResetImage = false
    private var mCurrentPortraitPhotoPath = ""
    private var mOriginalPath = ""
    private var mImageOrientation = -1
    private var mLoadZoomableViewHandler = Handler()
    private var mScreenWidth = 0
    private var mScreenHeight = 0
    private var mCurrentGestureViewZoom = 1f

    // Zoom em que a foto esta encaixada na tela (fitZoom), calculado no
    // setupGesturesViewStateListener. E o que o gate do puxao para fechar deve comparar:
    // se o usuario esta com a foto ampliada, o puxao nao vale.
    private var mFitZoom = 0f
    private var mInitialZoom = 1f
    private var mHasInitialZoom = false
    private var mGifInitialZoom = 1f
    private var mHasGifInitialZoom = false

    private var mStoredShowExtendedDetails = false
    private var mStoredHideExtendedDetails = false
    private var mStoredAllowDeepZoomableImages = false
    private var mStoredShowHighestQuality = false
    private var mStoredExtendedDetails = 0

    private lateinit var mView: ViewGroup
    private lateinit var binding: PagerPhotoItemBinding
    private lateinit var mMedium: Medium


    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        val activity = requireActivity()
        val arguments = requireArguments()

        binding = PagerPhotoItemBinding.inflate(inflater, container, false)
        mView = binding.root


        if (!arguments.getBoolean(SHOULD_INIT_FRAGMENT, true)) {
            return mView
        }

        val medium = arguments.getSerializable(MEDIUM) as? Medium
        if (medium == null) {
            return mView
        }

        mMedium = medium
        mOriginalPath = mMedium.path

        binding.apply {
            subsamplingView.setOnClickListener { photoClicked() }
            gesturesView.setOnClickListener { photoClicked() }
            gifView.setOnClickListener { photoClicked() }
            animatedImageView.setOnClickListener { photoClicked() }
            gifViewFrame.setOnClickListener { photoClicked() }
            instantPrevItem.setOnClickListener { listener?.goToPrevItem() }
            instantNextItem.setOnClickListener { listener?.goToNextItem() }
            panoramaOutline.setOnClickListener { openPanorama() }

            instantPrevItem.parentView = container
            instantNextItem.parentView = container

            photoBrightnessController.initialize(activity, slideInfo, true, container, singleTap = { x, y ->
                mView.apply {
                    if (subsamplingView.isVisible()) {
                        subsamplingView.sendFakeClick(x, y)
                    } else if (!animatedImageView.isVisible()) {
                        // WebP animado: o clique real ja chega em animatedImageView.
                        // Sem isto a interface era invertida duas vezes (abria e fechava).
                        gesturesView.sendFakeClick(x, y)
                    }
                }
            })

            gifView.setOnTouchListener { v, event ->
                // Comparar com 1f fixo so funciona se o encaixe do GIF for exatamente 1.0. A referencia
                // agora e o zoom no primeiro toque (o GIF ja esta assentado nessa hora).
                if (event.actionMasked == MotionEvent.ACTION_DOWN && !mHasGifInitialZoom) {
                    mGifInitialZoom = gifViewFrame.controller.state.zoom
                    mHasGifInitialZoom = true
                }
                val zoomedOut = !mHasGifInitialZoom || abs(gifViewFrame.controller.state.zoom - mGifInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    com.goodwy.gallery.App.logGesture("gifView gate allowDownGesture=%b zoomedOut=%b zoom=%.3f".format(context.config.allowDownGesture, zoomedOut, gifViewFrame.controller.state.zoom))
                }
                // handleEvent() must always see ACTION_DOWN to capture a fresh touch
                // start point/time - gating the call on zoomedOut meant that, if the
                // view was still settling its fit-zoom exactly when the finger went
                // down, ACTION_DOWN was skipped and ACTION_UP later ran against a
                // stale/never-set mTouchDownTime (0L), computing a bogus multi-year
                // "duration" and always failing the dismiss check. The dismiss
                // decision itself, made inside handleEvent on ACTION_UP, still only
                // fires when both allowDownGesture and isZoomedOut() are true at that
                // moment.
                if (context.config.allowDownGesture) {
                    handleEvent(event) { !mHasGifInitialZoom || abs(gifViewFrame.controller.state.zoom - mGifInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE }
                }
                if (context.config.allowDownGesture) {
                    updateVerticalGestureInterception(v, event)
                }
                false
            }

            setupGesturesViewStateListener()
            gesturesView.setOnTouchListener { v, event ->
                val allowDownGesture = context.config.allowDownGesture
                // O gate comparava o zoom ATUAL com o zoom INICIAL. Em foto grande o
                // zoom inicial e' > 1 (o Subsampling/gestures ja abre ampliado), e se o
                // usuario nao mexesse no zoom mCurrentGestureViewZoom ficava no valor
                // inicial — a comparacao passava. Mas depois de trocar de foto, ou quando
                // o gesto de zoom do fragmento anterior ainda nao assentou, os dois
                // valores divergem e o gate diz "esta ampliado" mesmo com a foto na tela
                // toda: o puxao para fechar era ignorado. Comparar com o ZOOM MINIMO
                // (1f = encaixada) e o que a condicao realmente quer dizer.
                // Compara com mInitialZoom (= state.zoom, o zoom REAL do viewer).
                // Usar mFitZoom aqui quebrava: fitZoom e' um valor CALCULADO
                // (viewportWidth/imageWidth) e o gestureviews pode aplicar zoom
                // proprio, entao os dois divergem e o gate nunca passava — o puxao
                // para fechar era ignorado mesmo com a foto na tela toda.
                val zoomedOut = mInitialZoom == 0f ||
                    abs(mCurrentGestureViewZoom - mInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    com.goodwy.gallery.App.logGesture("gesturesView gate allowDownGesture=%b zoomedOut=%b currentZoom=%.3f initialZoom=%.3f".format(allowDownGesture, zoomedOut, mCurrentGestureViewZoom, mInitialZoom))
                }
                if (allowDownGesture) {
                    handleEvent(event) { mInitialZoom == 0f || abs(mCurrentGestureViewZoom - mInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE }
                }
                if (allowDownGesture) {
                    updateVerticalGestureInterception(v, event)
                }
                false
            }

            subsamplingView.setOnTouchListener { v, event ->
                val zoomedOut = subsamplingView.isZoomedOut()
                val allowDownGesture = context.config.allowDownGesture
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    com.goodwy.gallery.App.logGesture("subsamplingView gate allowDownGesture=%b zoomedOut=%b".format(allowDownGesture, zoomedOut))
                }
                if (allowDownGesture) {
                    handleEvent(event) { subsamplingView.isZoomedOut() }
                }
                if (allowDownGesture) {
                    updateVerticalGestureInterception(v, event)
                }
                false
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.photoHolder) { _, insets ->
            val system = insets.getInsetsIgnoringVisibility(Type.systemBars())
            binding.bottomActionsDummy.updateLayoutParams<ViewGroup.LayoutParams> {
                height = resources.getBottomActionsHeight() + system.bottom
            }
            insets
        }

        checkScreenDimensions()
        storeStateVariables()
        if (!mIsFragmentVisible && activity is PhotoActivity) {
            mIsFragmentVisible = true
        }

        if (mMedium.path.startsWith("content://") && !mMedium.path.startsWith("content://mms/")) {
            mMedium.path = requireContext().getRealPathFromURI(mOriginalPath.toUri()) ?: mMedium.path
            if (isRPlus() && !isExternalStorageManager() && mMedium.path.startsWith("/storage/") && mMedium.isHidden()) {
                mMedium.path = mOriginalPath
            }

            if (mMedium.path.isEmpty()) {
                var out: FileOutputStream? = null
                try {
                    var inputStream = requireContext().contentResolver.openInputStream(mOriginalPath.toUri())
                    val exif = ExifInterface()
                    exif.readExif(inputStream, ExifInterface.Options.OPTION_ALL)
                    val tag = exif.getTag(ExifInterface.TAG_ORIENTATION)
                    val orientation = tag?.getValueAsInt(-1) ?: -1
                    inputStream = requireContext().contentResolver.openInputStream(mOriginalPath.toUri())
                    val original = BitmapFactory.decodeStream(inputStream)
                    val rotated = rotateViaMatrix(original, orientation)
                    exif.setTagValue(ExifInterface.TAG_ORIENTATION, 1)
                    exif.removeCompressedThumbnail()

                    val file = File(requireContext().externalCacheDir, mOriginalPath.toUri().lastPathSegment ?: "")
                    out = FileOutputStream(file)
                    @SuppressLint("WrongThread")
                    rotated.compress(Bitmap.CompressFormat.JPEG, 100, out)
                    mMedium.path = file.absolutePath
                } catch (_: Exception) {
                    requireActivity().toast(com.goodwy.commons.R.string.unknown_error_occurred)
                    mWasInit = true
                    updateInstantSwitchWidths()
                    return mView
                } finally {
                    out?.close()
                }
            }
        }

        mIsFullscreen = listener?.isFullScreen() == true
        if (mIsFullscreen) {
            binding.bottomActionsDummy.beGone()
        }
        loadImage()
        loadBlurBackground()
        initExtendedDetails()
        mWasInit = true
        updateInstantSwitchWidths()

        return mView
    }

    // Usado por BaseViewerActivity para decidir se o arrasto pode fechar o visualizador.
    override fun isZoomedOutForDismiss(): Boolean {
        if (!::binding.isInitialized) return true
        return when {
            binding.subsamplingView.isVisible() -> binding.subsamplingView.isZoomedOut()
            binding.gifViewFrame.isVisible() ->
                !mHasGifInitialZoom || abs(binding.gifViewFrame.controller.state.zoom - mGifInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE
            else -> mInitialZoom == 0f || abs(mCurrentGestureViewZoom - mInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE
        }
    }

    override fun getDismissAreaMode(rawX: Float, rawY: Float): Int {
        if (!::binding.isInitialized) return DISMISS_AREA_FREE
        return if (isTouchInside(binding.photoBrightnessController, rawX, rawY)) DISMISS_AREA_STRIP else DISMISS_AREA_FREE
    }

    override fun onPause() {
        super.onPause()
        activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        storeStateVariables()
    }

    override fun onResume() {
        super.onResume()
        if (!::mMedium.isInitialized) {
            return
        }

        val config = requireContext().config
        if (mWasInit && (config.showExtendedDetails != mStoredShowExtendedDetails || config.extendedDetails != mStoredExtendedDetails)) {
            initExtendedDetails()
        }

        if (mWasInit) {
            if (config.allowZoomingImages != mStoredAllowDeepZoomableImages || config.showHighestQuality != mStoredShowHighestQuality) {
                mIsSubsamplingVisible = false
                binding.subsamplingView.beGone()
                loadImage()
            } else if (mMedium.isGIF()) {
                loadGif()
            } else if (mIsSubsamplingVisible && mShouldResetImage) {
                binding.subsamplingView.onGlobalLayout {
                    binding.subsamplingView.resetView()
                }
            }
            mShouldResetImage = false
            if (!mMedium.isGIF() && (mMedium.isWebP() || mMedium.isApng() || mMedium.isAvif())) {
                restartAnimatedDrawable()
            }
        }

        val keepScreenOn = config.keepScreenOn
        val allowPhotoGestures = config.allowPhotoGestures
        val allowInstantChange = config.allowInstantChange

        binding.apply {
            photoBrightnessController.beVisibleIf(allowPhotoGestures)
            instantPrevItem.beVisibleIf(allowInstantChange)
            instantNextItem.beVisibleIf(allowInstantChange)
        }

        if (keepScreenOn) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        ColorModeHelper.resetColorMode(activity)
        storeStateVariables()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        cancelarNitidez()
        if (activity?.isDestroyed == false) {
            binding.subsamplingView.recycle()

            try {
                if (context != null) {
                    Glide.with(requireContext()).clear(binding.gesturesView)
                }
            } catch (_: Exception) {
            }
        }

        mLoadZoomableViewHandler.removeCallbacksAndMessages(null)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!mWasInit) {
            return
        }

        if (mMedium.isGIF()) {
            mView.onGlobalLayout {
                if (activity != null) {
                    measureScreen()
                    Handler().postDelayed({
                        binding.gifViewFrame.controller.resetState()
                        loadGif()
                    }, 50)
                }
            }
        } else {
            hideZoomableView()
            loadImage()
        }

        measureScreen()
        initExtendedDetails()
        updateInstantSwitchWidths()
        mShouldResetImage = true
    }

    override fun setMenuVisibility(menuVisible: Boolean) {
        super.setMenuVisibility(menuVisible)
        mIsFragmentVisible = menuVisible
        if (mWasInit) {
            val isNotAnimatedContent =
                !mMedium.isGIF() && !mMedium.isApng() && !mMedium.isAvif() && !mMedium.isWebP()
            if (isNotAnimatedContent) {
                photoFragmentVisibilityChanged(menuVisible)
            } else if (menuVisible) {
restartAnimatedDrawable()
            }
        }
    }
    private fun startAnimationIfNeeded(drawable: android.graphics.drawable.Drawable?) {
        if (drawable !is android.graphics.drawable.Animatable || !::binding.isInitialized) return
        binding.animatedImageView.postDelayed({
            try {
                (drawable as android.graphics.drawable.Animatable).stop()
                (drawable as android.graphics.drawable.Animatable).start()
            } catch (_: Exception) {}
        }, 80)
    }

    private fun restartAnimatedDrawable() {
        if (!::binding.isInitialized || !isAdded) return
        try {
            val d = binding.animatedImageView.drawable ?: binding.gesturesView.drawable
            if (d is android.graphics.drawable.Animatable) {
                val target = if (binding.animatedImageView.isVisible()) binding.animatedImageView else binding.gesturesView
                target.postDelayed({
                    try {
                        (d as android.graphics.drawable.Animatable).stop()
                        (d as android.graphics.drawable.Animatable).start()
                    } catch (_: Exception) {}
                }, 80)
            }
        } catch (_: Exception) {}
    }


    

    private fun storeStateVariables() {
        requireContext().config.apply {
            mStoredShowExtendedDetails = showExtendedDetails
            mStoredHideExtendedDetails = hideExtendedDetails
            mStoredAllowDeepZoomableImages = allowZoomingImages
            mStoredShowHighestQuality = showHighestQuality
            mStoredExtendedDetails = extendedDetails
        }
    }

    private fun checkScreenDimensions() {
        if (mScreenWidth == 0 || mScreenHeight == 0) {
            measureScreen()
        }
    }

    private fun measureScreen() {
        val metrics = DisplayMetrics()
        activity?.windowManager?.defaultDisplay?.getRealMetrics(metrics)
        mScreenWidth = metrics.widthPixels
        mScreenHeight = metrics.heightPixels
    }

    private fun photoFragmentVisibilityChanged(isVisible: Boolean) {
        if (isVisible) {
            ColorModeHelper.resetColorMode(activity)
            scheduleZoomableView()
        } else {
            hideZoomableView()
            ColorModeHelper.resetColorMode(activity)
        }
    }

    private fun degreesForRotation(orientation: Int) = when (orientation) {
        ORIENTATION_ROTATE_270, ORIENTATION_TRANSPOSE -> 270
        ORIENTATION_ROTATE_180 -> 180
        ORIENTATION_ROTATE_90, ORIENTATION_TRANSVERSE -> 90
        else -> 0
    }

    private fun rotateViaMatrix(original: Bitmap, orientation: Int): Bitmap {
        val degrees = degreesForRotation(orientation).toFloat()
        return if (degrees == 0f) {
            original
        } else {
            val matrix = Matrix()
            matrix.setRotate(degrees)
            Bitmap.createBitmap(original, 0, 0, original.width, original.height, matrix, true)
        }
    }

    private fun loadBlurBackground() {
        val ctx = context ?: return
        if (mMedium.isSVG() || ctx.config.blackBackground || !ctx.config.blurBackgroundPhoto) {
            binding.photoBlurBg.beGone()
            binding.photoBlurOverlay.beGone()
            return
        }
        binding.photoBlurBg.beVisible()
        binding.photoBlurOverlay.beVisible()
        // ANTES: Glide carregava o ARQUIVO ORIGINAL de novo (segundo decode completo da
        // mesma foto, com chave de cache diferente da imagem principal), sem override de
        // tamanho, e aplicava BlurTransformation(60, 3) - raio 60 em TRES passadas, o
        // desfoque mais caro da biblioteca. Como cada pagina do pager chama este metodo no
        // onCreateView, e com offscreenPageLimit = 1 o pager cria 1 a 2 paginas por troca,
        // cada troca pagava 1 a 2 decodes completos extras + 1 a 2 desfoques triplos, na
        // mesma CPU que decodifica a proxima foto. Era a causa real da troca lenta - e o
        // motivo de desligar o blur nas configuracoes deixar a troca rapida.
        //
        // AGORA: o fundo vem da miniatura permanente (320 px, ja' gravada no disco pelo
        // MiniaturasPermanente), decodificada em 1/8 da tela, com UMA passada de raio 25.
        // O resultado visual e' praticamente o mesmo: raio 60 sobre uma base de ~360 px
        // equivale, proporcionalmente, a raio 25 sobre 135 px - e depois esticado para a
        // tela ninguem distingue. O custo cai de 3 x 288 mil pixels para 1 x 40 mil.
        // 1) Caminho normal: o fundo ja' esta' pronto no disco, gravado pela FilaMiniaturas
        //    ao lado da miniatura (WebP de ~10 KB). Aqui nao ha' desfoque NENHUM - so'
        //    abrir um arquivo pequeno. E' isso que faz a troca de foto nao custar nada.
        val fundo = try {
            MiniaturaPermanente.existenteFundo(ctx, mMedium.path)
        } catch (_: Exception) {
            null
        }

        if (fundo != null) {
            com.goodwy.gallery.extensions.Right100Diag.add("viewer: fundo salvo " + mMedium.path.substringAfterLast('/'))
            Glide.with(ctx)
                .load(fundo)
                .apply(MiniaturaPermanente.opcoesFundoSalvo(ctx))
                .transition(com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions.withCrossFade())
                .into(binding.photoBlurBg)
            return
        }

        // 2) Ainda nao existe (foto nova, ou pasta que nunca foi aberta na grade):
        //    desfoque na hora, como antes.
        com.goodwy.gallery.extensions.Right100Diag.add("viewer: fundo calculado na hora " + mMedium.path.substringAfterLast('/'))
        com.goodwy.gallery.helpers.FilaMiniaturas.garantirFundo(ctx, mMedium.path)
        MiniaturaPermanente.fundoRequisicaoBest(ctx, mMedium.path)
            .transition(com.bumptech.glide.load.resource.bitmap.BitmapTransitionOptions.withCrossFade())
            .into(binding.photoBlurBg)
    }

    private fun loadImage() {
        mHasInitialZoom = false
        checkScreenDimensions()

        if (mMedium.isPortrait() && context != null) {
            showPortraitStripe()
        }

        ensureBackgroundThread {
            mImageOrientation = getImageOrientation()
            activity?.runOnUiThread {
                when {
                    mMedium.isGIF() -> loadGif()
                    mMedium.isSVG() -> loadSVG()
                    mMedium.isApng() -> loadAPNG()
                    mMedium.isAvif() -> loadAVIF()
                    else -> loadBitmap()
                }
            }
        }
    }

    private fun loadGif() {
        // GIF/SVG/APNG nao passam por loadBitmap(), entao mHasInitialZoom e mFitZoom
        // ficavam com o valor da foto vista antes. Era por isso que o puxao para
        // fechar falhava so depois de navegar entre tipos diferentes.
        mHasInitialZoom = false
        mFitZoom = 0f
        mHasGifInitialZoom = false
        mGifInitialZoom = 1f
        try {
            val pathToLoad = getPathToLoad(mMedium)
            val source = if (pathToLoad.startsWith("content://") || pathToLoad.startsWith("file://")) {
                InputSource.UriSource(requireContext().contentResolver, pathToLoad.toUri())
            } else {
                InputSource.FileSource(pathToLoad)
            }

            binding.apply {
                gesturesView.beGone()
                gifViewFrame.beVisible()
binding.subsamplingView.beGone()
                mIsSubsamplingVisible = false
                gifViewFrame.controller.settings.isZoomEnabled = true
                gifView.setInputSource(source)
            }
        } catch (_: Exception) {
            loadBitmap()
        } catch (_: OutOfMemoryError) {
            loadBitmap()
        }
    }

    private fun loadSVG() {
        if (context != null) {
            binding.subsamplingView.beGone()
            mIsSubsamplingVisible = false
            Glide.with(requireContext())
                .`as`(PictureDrawable::class.java)
                .listener(SvgSoftwareLayerSetter())
                .load(mMedium.path)
                .into(binding.gesturesView)
        }
    }

    private fun loadAPNG() {
        if (context != null) {
            val drawable = APNGDrawable.fromFile(mMedium.path)
            mHasGifInitialZoom = false
            mGifInitialZoom = 1f
            binding.gesturesView.beGone()
            binding.subsamplingView.beGone()
            mIsSubsamplingVisible = false
            binding.gifView.beGone()
            binding.animatedImageView.beVisible()
            binding.gifViewFrame.beVisible()
            binding.gifViewFrame.controller.settings.isZoomEnabled = true
            binding.animatedImageView.setImageDrawable(drawable)
            startAnimationIfNeeded(drawable)
        }
    }

    private fun loadAVIF() {
        if (context != null) {
            val drawable = AVIFDrawable.fromFile(mMedium.path)
            if (drawable.intrinsicWidth == 0 || drawable.intrinsicHeight == 0) {
                loadBitmap()
                return
            }
            mHasGifInitialZoom = false
            mGifInitialZoom = 1f
            binding.gesturesView.beGone()
            binding.subsamplingView.beGone()
            mIsSubsamplingVisible = false
            binding.gifView.beGone()
            binding.animatedImageView.beVisible()
            binding.gifViewFrame.beVisible()
            binding.gifViewFrame.controller.settings.isZoomEnabled = true
            binding.animatedImageView.setImageDrawable(drawable)
            startAnimationIfNeeded(drawable)
        }
    }

    private fun loadBitmap(addZoomableView: Boolean = true) {
        mHasInitialZoom = false
        // Precisa zerar junto: mFitZoom so e' preenchido dentro de `if (!mHasInitialZoom)`.
        // Sem zerar aqui, ele guardava o valor da midia anterior e o gate do puxao
        // comparava o zoom da foto nova com o encaixe da antiga -> "ampliado" falso.
        mFitZoom = 0f
        if (context == null) return
        val path = getFilePathToShow()
        if (path.isWebP()) {
            val drawable = WebPDrawable.fromFile(path)
            if (drawable.intrinsicWidth == 0) {
                loadWithGlide(path, addZoomableView)
            } else {
try {
                    mHasGifInitialZoom = false
                    mGifInitialZoom = 1f
                    binding.gesturesView.beGone()
                    binding.subsamplingView.beGone()
                    mIsSubsamplingVisible = false
                    binding.gifView.beGone()
                    binding.animatedImageView.beVisible()
                    binding.gifViewFrame.beVisible()
                    try { binding.gifViewFrame.controller.resetState() } catch (_: Exception) {}
                    binding.gifViewFrame.controller.settings.isZoomEnabled = true
                    binding.animatedImageView.setImageDrawable(drawable)
                    startAnimationIfNeeded(drawable)
} catch (_: Exception) {
                    try { binding.gifViewFrame.beGone(); binding.animatedImageView.beGone() } catch (_: Exception) {}
                    loadWithGlide(path, addZoomableView)
                }
            }
        } else {
            loadWithGlide(path, addZoomableView, larguraLimitada = true)
        }
    }

    // Largura da primeira decodificacao. 1000 px cobre a largura de qualquer tela em modo
    // retrato; a diferenca visual dura so' ate' a versao cheia entrar.
    private val LARGURA_RAPIDA_PX = 1000

    // Atraso para pedir a versao cheia. Cada nova foto cancela o pedido anterior.
    private val NITIDEZ_DELAY_MS = 220L

    private val nitidezHandle = android.os.Handler(android.os.Looper.getMainLooper())
    private var nitidezPedido: Runnable? = null

    private fun cancelarNitidez() {
        nitidezPedido?.let { nitidezHandle.removeCallbacks(it) }
        nitidezPedido = null
    }

    private fun loadWithGlide(path: String, addZoomableView: Boolean, larguraLimitada: Boolean = false) {
        if (!::mMedium.isInitialized) {
            return
        }

        val dmTela = requireContext().resources.displayMetrics
        val priority = if (mIsFragmentVisible) Priority.IMMEDIATE else Priority.NORMAL
        // Resolucao de destino. Na versao rapida ela e' menor E usa RGB_565 (2 bytes/pixel
        // em vez de 4): uma foto 1000x2200 sai de 10 MB para ~1,3 MB.
        val larguraAlvo = if (larguraLimitada) minOf(dmTela.widthPixels, LARGURA_RAPIDA_PX) else dmTela.widthPixels
        val alturaAlvo = if (larguraLimitada) {
            (larguraAlvo.toLong() * dmTela.heightPixels / dmTela.widthPixels.toLong()).toInt().coerceAtLeast(1)
        } else {
            dmTela.heightPixels
        }
        val options = RequestOptions()
            .signature(mMedium.getKey())
            .format(if (larguraLimitada) DecodeFormat.PREFER_RGB_565 else DecodeFormat.PREFER_ARGB_8888)
            .priority(priority)
            .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
            .fitCenter()
            .override(larguraAlvo, alturaAlvo)
            .run {
                if (mCurrentRotationDegrees != 0) {
                    transform(Rotate(mCurrentRotationDegrees))
                        .diskCacheStrategy(DiskCacheStrategy.NONE)
                } else {
                    this
                }
            }

        val thumb = try { com.goodwy.gallery.helpers.MiniaturaPermanente.existente(requireContext(), mMedium.path) } catch (_: Exception) { null }
        val inicioCarga = android.os.SystemClock.elapsedRealtime()
        val req = Glide.with(requireContext())
            .load(path)
            .apply(options)
        if (thumb != null) {
            req.thumbnail(Glide.with(requireContext()).load(thumb).apply(RequestOptions().diskCacheStrategy(DiskCacheStrategy.NONE).priority(Priority.IMMEDIATE)))
        }
        req.listener(object : RequestListener<Drawable> {
                override fun onLoadFailed(e: GlideException?, model: Any?, target: Target<Drawable>, isFirstResource: Boolean): Boolean {
                    ColorModeHelper.resetColorMode(activity)
                    if (activity != null && !activity!!.isDestroyed && !activity!!.isFinishing) {
                        tryLoadingWithPicasso(addZoomableView)
                    }
                    return false
                }

                override fun onResourceReady(
                    resource: Drawable,
                    model: Any,
                    target: Target<Drawable>,
                    dataSource: DataSource,
                    isFirstResource: Boolean
                ): Boolean {
                    com.goodwy.gallery.extensions.Right100Diag.add("viewer: imagem pronta " + mMedium.path.substringAfterLast('/') +
                        " em " + (android.os.SystemClock.elapsedRealtime() - inicioCarga) + " ms fonte=" + dataSource +
                        (if (larguraLimitada) " rapida=${larguraAlvo}px" else " cheia"))
                    if (resource is android.graphics.drawable.BitmapDrawable) ColorModeHelper.setColorModeForImage(requireActivity(), resource.bitmap) else ColorModeHelper.resetColorMode(activity)
                    val allowZoomingImages = context?.config?.allowZoomingImages ?: true
                    binding.gesturesView.controller.settings.isZoomEnabled = mMedium.isRaw() || mCurrentRotationDegrees != 0 || allowZoomingImages == false
                    if (larguraLimitada) {
                        // Nao pede a versao cheia se a foto ja' nao e' a atual. Tocar rapido
                        // cancela este pedido na proxima foto e nada caro entra na fila.
                        agendarNitidez(path, addZoomableView)
                    }
                    if (mIsFragmentVisible && addZoomableView) {
                        scheduleZoomableView()
                    }
                    return false
                }
            }).into(binding.gesturesView)
    }

    private fun agendarNitidez(path: String, addZoomableView: Boolean) {
        cancelarNitidez()
        val pedido = Runnable {
            nitidezPedido = null
            if (!isAdded || !mIsFragmentVisible) return@Runnable
            if (mMedium.path != path) return@Runnable
            // Mesma signature e mesmo cache: so' o que falta e' decodificado.
            loadWithGlide(path, addZoomableView, larguraLimitada = false)
        }
        nitidezPedido = pedido
        nitidezHandle.postDelayed(pedido, NITIDEZ_DELAY_MS)
    }

    private fun tryLoadingWithPicasso(addZoomableView: Boolean) {
        var pathToLoad = if (getFilePathToShow().startsWith("content://")) getFilePathToShow() else "file://${getFilePathToShow()}"
        pathToLoad = pathToLoad.replace("%", "%25").replace("#", "%23")

        try {
            val picasso = Picasso.get()
                .load(pathToLoad)
                .centerInside()
                .stableKey(mMedium.getSignature())
                .resize(mScreenWidth, mScreenHeight)

            if (mCurrentRotationDegrees != 0) {
                picasso.rotate(mCurrentRotationDegrees.toFloat())
            } else {
                picasso.rotate(degreesForRotation(mImageOrientation).toFloat())
            }

            picasso.into(binding.gesturesView, object : Callback {
                override fun onSuccess() {
                    ColorModeHelper.resetColorMode(activity)
                    binding.gesturesView.controller.settings.isZoomEnabled =
                        mMedium.isRaw() || mCurrentRotationDegrees != 0 || context?.config?.allowZoomingImages == false
                    if (mIsFragmentVisible && addZoomableView) {
                        scheduleZoomableView()
                    }
                }

                override fun onError(e: Exception?) {
                    ColorModeHelper.resetColorMode(activity)
                    if (mMedium.path != mOriginalPath) {
                        mMedium.path = mOriginalPath
                        loadImage()
                    } else {
                        // Ultimo recurso antes de mostrar "Falha ao carregar a midia": o decodificador do
                        // proprio Android (cobre WebP/GIF/JPEG que o Glide e o Picasso nao abriram).
                        loadWithSystemDecoder { loaded ->
                            if (!loaded && isAdded && this@PhotoFragment::binding.isInitialized) {
                                binding.errorMessageHolder.errorMessage.apply {
                                    setTextColor(if (context.config.blackBackground) Color.WHITE else context.getProperTextColor())
                                    fadeIn()
                                }
                            }
                        }
                    }
                }
            })
        } catch (_: Exception) {
        }
    }

    private fun loadWithSystemDecoder(onResult: (Boolean) -> Unit) {
        val path = getFilePathToShow()
        val act = activity
        if (act == null || path.startsWith("content://")) {
            onResult(false)
            return
        }
        val screenSide = maxOf(mScreenWidth, mScreenHeight, 1)
        ensureBackgroundThread {
            var result: Drawable? = null
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val source = android.graphics.ImageDecoder.createSource(java.io.File(path))
                    result = android.graphics.ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                        val w = info.size.width
                        val h = info.size.height
                        val big = maxOf(w, h)
                        // Limita a ~2x a tela para nao estourar a memoria com imagens enormes.
                        if (big > screenSide * 2) {
                            val scale = screenSide * 2f / big
                            decoder.setTargetSize(
                                (w * scale).toInt().coerceAtLeast(1),
                                (h * scale).toInt().coerceAtLeast(1)
                            )
                        }
                    }
                } else {
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(path, bounds)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > screenSide * 2) sample *= 2
                    val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    android.graphics.BitmapFactory.decodeFile(path, opts)?.let {
                        result = android.graphics.drawable.BitmapDrawable(act.resources, it)
                    }
                }
            } catch (_: Throwable) {
                result = null
            }
            val decoded = result
            act.runOnUiThread {
                if (decoded != null && isAdded && ::binding.isInitialized) {
                    binding.gesturesView.setImageDrawable(decoded)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && decoded is android.graphics.drawable.AnimatedImageDrawable) {
                        decoded.start()
                    }
                    onResult(true)
                } else {
                    onResult(false)
                }
            }
        }
    }

    private fun setupGesturesViewStateListener() {
        binding.gesturesView.controller.addOnStateChangeListener(object : GestureController.OnStateChangeListener {
            override fun onStateChanged(state: State) {
                val settings = binding.gesturesView.controller.settings
                if (settings.hasImageSize() && settings.hasViewportSize() && !mHasInitialZoom) {
                    val zoomByWidth = settings.viewportWidth.toFloat() / settings.imageWidth
                    val zoomByHeight = settings.viewportHeight.toFloat() / settings.imageHeight
                    val fitZoom = maxOf(zoomByWidth, zoomByHeight)
                    mFitZoom = fitZoom
                    mInitialZoom = state.zoom
                    var target = fitZoom
                    if (abs(target - mInitialZoom) < MAX_ZOOM_EQUALITY_TOLERANCE) {
                        target = mInitialZoom * DEFAULT_DOUBLE_TAP_ZOOM
                    }
                    settings.doubleTapZoom = target.coerceAtMost(settings.maxZoom)
                    mHasInitialZoom = true
                }

                mCurrentGestureViewZoom = state.zoom
            }
        })
    }

    private fun showPortraitStripe() {
        if (!::mMedium.isInitialized) {
            return
        }

        val files = File(mMedium.parentPath).listFiles()?.toMutableList() as? ArrayList<File>
        if (files != null) {
            val screenWidth = requireContext().realScreenSize.x
            val itemWidth =
                resources.getDimension(R.dimen.portrait_photos_stripe_height).toInt() + resources.getDimension(com.goodwy.commons.R.dimen.one_dp)
                    .toInt()
            val sideWidth = screenWidth / 2 - itemWidth / 2
            val fakeItemsCnt = ceil(sideWidth / itemWidth.toDouble()).toInt()

            val paths = fillPhotoPaths(files, fakeItemsCnt)
            var curWidth = itemWidth
            while (curWidth < screenWidth) {
                curWidth += itemWidth
            }

            val sideElementWidth = curWidth - screenWidth
            val adapter = PortraitPhotosAdapter(requireContext(), paths, sideElementWidth) { position, x ->
                if (mIsFullscreen) {
                    return@PortraitPhotosAdapter
                }

                binding.photoPortraitStripe.smoothScrollBy((x + itemWidth / 2) - screenWidth / 2, 0)
                if (paths[position] != mCurrentPortraitPhotoPath) {
                    mCurrentPortraitPhotoPath = paths[position]
                    hideZoomableView()
                    loadBitmap()
                }
            }

            binding.photoPortraitStripe.adapter = adapter

            val coverIndex = getCoverImageIndex(paths)
            if (coverIndex != -1) {
                mCurrentPortraitPhotoPath = paths[coverIndex]
                setupStripeUpListener(adapter, screenWidth, itemWidth)

                binding.photoPortraitStripe.onGlobalLayout {
                    binding.photoPortraitStripe.scrollBy((coverIndex - fakeItemsCnt) * itemWidth, 0)
                    adapter.setCurrentPhoto(coverIndex)
                    binding.photoPortraitStripeWrapper.beVisible()
                    if (mIsFullscreen) {
                        binding.photoPortraitStripeWrapper.alpha = 0f
                    }
                }
            }
        }
    }

    private fun fillPhotoPaths(files: ArrayList<File>, fakeItemsCnt: Int): ArrayList<String> {
        val paths = ArrayList<String>()
        for (i in 0 until fakeItemsCnt) {
            paths.add("")
        }

        files.forEach {
            paths.add(it.absolutePath)
        }

        for (i in 0 until fakeItemsCnt) {
            paths.add("")
        }
        return paths
    }

    private fun getCoverImageIndex(paths: ArrayList<String>): Int {
        var coverIndex = -1
        // Sem break, coverIndex ficava no ULTIMO arquivo.
        paths.indexOfFirst { it.contains("cover", true) }.takeIf { it != -1 }?.let { coverIndex = it }
        if (coverIndex == -1) {
            coverIndex = paths.indexOfFirst { it.isNotEmpty() }
        }
        return coverIndex
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupStripeUpListener(adapter: PortraitPhotosAdapter, screenWidth: Int, itemWidth: Int) {
        binding.photoPortraitStripe.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                var closestIndex = -1
                var closestDistance = Integer.MAX_VALUE
                val center = screenWidth / 2
                for ((key, value) in adapter.views) {
                    val distance = abs(value.x.toInt() + itemWidth / 2 - center)
                    if (distance < closestDistance) {
                        closestDistance = distance
                        closestIndex = key
                    }
                }

                Handler().postDelayed({
                    adapter.performClickOn(closestIndex)
                }, 100)
            }
            false
        }
    }

    private fun getFilePathToShow(): String {
        if (!::mMedium.isInitialized) {
            return ""
        }
        return if (mMedium.isPortrait()) mCurrentPortraitPhotoPath else getPathToLoad(mMedium)
    }

    // Antes era TODO(...), que lanca NotImplementedError e derruba o app ao tocar no icone
    // de panorama. Sem visualizador de panorama, apenas avisa.
    private fun openPanorama() {
        activity?.let { android.widget.Toast.makeText(it, "Visualizador de panorama indisponível", android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun scheduleZoomableView() {
        mLoadZoomableViewHandler.removeCallbacksAndMessages(null)
        mLoadZoomableViewHandler.postDelayed({
            if (mIsFragmentVisible && context?.config?.allowZoomingImages == true && (mMedium.isImage() || mMedium.isPortrait()) && !mIsSubsamplingVisible) {
                addZoomableView()
            }
        }, ZOOMABLE_VIEW_LOAD_DELAY)
    }

    private fun addZoomableView() {
        val rotation = degreesForRotation(mImageOrientation)
        mIsSubsamplingVisible = true
        val config = requireContext().config
        val showHighestQuality = config.showHighestQuality
        val minTileDpi = if (showHighestQuality) -1 else getMinTileDpi()

        val bitmapDecoder = object : DecoderFactory<ImageDecoder> {
            override fun make() = MyGlideImageDecoder(rotation, mMedium.getKey())
        }

        val regionDecoder = object : DecoderFactory<ImageRegionDecoder> {
            override fun make() = PicassoRegionDecoder(showHighestQuality, mScreenWidth, mScreenHeight, minTileDpi)
        }

        var newOrientation = (rotation + mCurrentRotationDegrees) % 360
        if (newOrientation < 0) {
            newOrientation += 360
        }

        binding.subsamplingView.apply {
            setMaxTileSize(if (showHighestQuality) Integer.MAX_VALUE else 4096)
            setMinimumTileDpi(minTileDpi)
            background = Color.TRANSPARENT.toDrawable()
            bitmapDecoderFactory = bitmapDecoder
            regionDecoderFactory = regionDecoder
            maxScale = 10f
            beVisible()
            rotationEnabled = config.allowRotatingWithGestures
            isOneToOneZoomEnabled = config.allowOneToOneZoom
            orientation = newOrientation
            setImage(getFilePathToShow())

            onImageEventListener = object : SubsamplingScaleImageView.OnImageEventListener {
                override fun onReady() {
                    background = when {
                        config.blurBackgroundPhoto && !config.blackBackground -> Color.TRANSPARENT
                        config.blackBackground -> Color.BLACK
                        else -> context.getProperBackgroundColor()
                    }.toDrawable()

                    val useWidth = if (mImageOrientation == ORIENTATION_ROTATE_90 || mImageOrientation == ORIENTATION_ROTATE_270) sHeight else sWidth
                    val useHeight = if (mImageOrientation == ORIENTATION_ROTATE_90 || mImageOrientation == ORIENTATION_ROTATE_270) sWidth else sHeight
                    doubleTapZoomScale = getDoubleTapZoomScale(useWidth, useHeight)
                }

                override fun onImageLoadError(e: Exception) {
                    binding.gesturesView.controller.settings.isZoomEnabled = true
                    background = Color.TRANSPARENT.toDrawable()
                    mIsSubsamplingVisible = false
                    beGone()
                }

                override fun onImageRotation(degrees: Int) {
                    val fullRotation = (rotation + degrees) % 360
                    val useWidth = if (fullRotation == 90 || fullRotation == 270) sHeight else sWidth
                    val useHeight = if (fullRotation == 90 || fullRotation == 270) sWidth else sHeight
                    doubleTapZoomScale = getDoubleTapZoomScale(useWidth, useHeight)
                    mCurrentRotationDegrees = (mCurrentRotationDegrees + degrees) % 360
                    loadBitmap(false)

                    (activity as? ViewPagerActivity)?.refreshMenuItems()
                    (activity as? PhotoVideoActivity)?.refreshMenuItems()
                }

                override fun onUpEvent() {
                    mShouldResetImage = false
                }
            }
        }
    }

    private fun getMinTileDpi(): Int {
        val metrics = resources.displayMetrics
        val averageDpi = (metrics.xdpi + metrics.ydpi) / 2
        val device = "${Build.BRAND} ${Build.MODEL}".lowercase(Locale.getDefault())
        return when {
            WEIRD_DEVICES.contains(device) -> WEIRD_TILE_DPI
            averageDpi > 400 -> HIGH_TILE_DPI
            averageDpi > 300 -> NORMAL_TILE_DPI
            else -> LOW_TILE_DPI
        }
    }

    private fun checkIfPanorama() {
        mIsPanorama = try {
            if (mMedium.path.startsWith("content://")) {
                requireContext().contentResolver.openInputStream(mMedium.path.toUri())
            } else {
                File(mMedium.path).inputStream()
            }.use {
                val imageParser = JpegImageParser().getXmpXml(ByteSourceInputStream(it, mMedium.name), HashMap<String, Any>())
                imageParser.contains("GPano:UsePanoramaViewer=\"True\"", true) ||
                    imageParser.contains("<GPano:UsePanoramaViewer>True</GPano:UsePanoramaViewer>", true) ||
                    imageParser.contains("GPano:FullPanoWidthPixels=") ||
                    imageParser.contains("GPano:ProjectionType>Equirectangular")
            }
        } catch (_: Exception) {
            false
        } catch (_: OutOfMemoryError) {
            false
        }

        activity?.runOnUiThread {
            binding.panoramaOutline.beVisibleIf(mIsPanorama)
            if (mIsFullscreen) {
                binding.panoramaOutline.alpha = 0f
            }
        }
    }

    private fun getImageOrientation(): Int {
        if (!::mMedium.isInitialized) {
            return -1
        }

        val defaultOrientation = -1
        var orient = defaultOrientation

        try {
            val path = getFilePathToShow()
            orient = if (path.startsWith("content://")) {
                requireContext().contentResolver.openInputStream(path.toUri())?.use { inputStream ->
                    val exif = ExifInterface()
                    exif.readExif(inputStream, ExifInterface.Options.OPTION_ALL)
                    val tag = exif.getTag(ExifInterface.TAG_ORIENTATION)
                    tag?.getValueAsInt(defaultOrientation) ?: defaultOrientation
                } ?: defaultOrientation
            } else {
                val exif = androidx.exifinterface.media.ExifInterface(path)
                exif.getAttributeInt(TAG_ORIENTATION, defaultOrientation)
            }

            if (orient == defaultOrientation || requireContext().isPathOnOTG(getFilePathToShow())) {
                val uri = if (path.startsWith("content://")) path.toUri() else Uri.fromFile(File(path))
                requireContext().contentResolver.openInputStream(uri)?.use { inputStream ->
                    val exif2 = ExifInterface()
                    exif2.readExif(inputStream, ExifInterface.Options.OPTION_ALL)
                    orient = exif2.getTag(ExifInterface.TAG_ORIENTATION)?.getValueAsInt(defaultOrientation) ?: defaultOrientation
                }
            }
        } catch (_: Exception) {
        } catch (_: OutOfMemoryError) {
        }
        return orient
    }

    private fun getDoubleTapZoomScale(width: Int, height: Int): Float {
        val bitmapAspectRatio = height / width.toFloat()
        val screenAspectRatio = mScreenHeight / mScreenWidth.toFloat()

        return if (context == null || abs(bitmapAspectRatio - screenAspectRatio) < SAME_ASPECT_RATIO_THRESHOLD) {
            DEFAULT_DOUBLE_TAP_ZOOM
        } else if (requireContext().portrait && bitmapAspectRatio <= screenAspectRatio) {
            mScreenHeight / height.toFloat()
        } else if (requireContext().portrait && bitmapAspectRatio > screenAspectRatio) {
            mScreenWidth / width.toFloat()
        } else if (!requireContext().portrait && bitmapAspectRatio >= screenAspectRatio) {
            mScreenWidth / width.toFloat()
        } else if (!requireContext().portrait && bitmapAspectRatio < screenAspectRatio) {
            mScreenHeight / height.toFloat()
        } else {
            DEFAULT_DOUBLE_TAP_ZOOM
        }
    }

    fun rotateImageViewBy(degrees: Int) {
        if (mIsSubsamplingVisible) {
            binding.subsamplingView.rotateBy(degrees)
        } else {
            mCurrentRotationDegrees = (mCurrentRotationDegrees + degrees) % 360
            mLoadZoomableViewHandler.removeCallbacksAndMessages(null)
            mIsSubsamplingVisible = false
            loadBitmap()
        }
    }

    private fun initExtendedDetails() {
        if (!::mMedium.isInitialized) {
            return
        }

        if (requireContext().config.showExtendedDetails) {
            ensureBackgroundThread {
                val details = getMediumExtendedDetails(mMedium)
                activity?.runOnUiThread {
                    binding.photoDetails.apply {
                        text = details
                        beVisibleIf(text.isNotEmpty())
                        val hideExtendedDetails = context?.config?.hideExtendedDetails == true
                        alpha = if (!hideExtendedDetails || !mIsFullscreen) 1f else 0f
                        (activity as? BaseViewerActivity)?.applyProperHorizontalInsets(this)
                    }
                }
            }
        } else {
            binding.photoDetails.beGone()
        }
    }

    private fun hideZoomableView() {
        if (context?.config?.allowZoomingImages == true) {
            mIsSubsamplingVisible = false
            binding.subsamplingView.recycle()
            binding.subsamplingView.beGone()
            mLoadZoomableViewHandler.removeCallbacksAndMessages(null)
        }
    }

    private fun photoClicked() {
        listener?.fragmentClicked()
    }

    private fun updateInstantSwitchWidths() {
        binding.instantPrevItem.layoutParams.width = mScreenWidth / 7
        binding.instantNextItem.layoutParams.width = mScreenWidth / 7
    }

    override fun fullscreenToggled(isFullscreen: Boolean) {
        this.mIsFullscreen = isFullscreen
        binding.apply {
            photoDetails.apply {
                if (mStoredShowExtendedDetails && isVisible() && context != null && resources != null) {
                    if (mStoredHideExtendedDetails) {
                        animate().alpha(if (isFullscreen) 0f else 1f).start()
                    }
                }
            }

            if (isFullscreen) {
                bottomActionsDummy.fadeOut(DEFAULT_ANIMATION_DURATION)
            } else {
                bottomActionsDummy.beVisible()
            }

            if (mIsPanorama) {
                panoramaOutline.animate().alpha(if (isFullscreen) 0f else 1f).start()
                panoramaOutline.isClickable = !isFullscreen
            }

            if (mWasInit && mMedium.isPortrait()) {
                photoPortraitStripeWrapper.animate().alpha(if (isFullscreen) 0f else 1f).start()
            }
        }
    }
}
