package io.github.frankgrobbelaar.tansu.ui.viewer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import io.github.frankgrobbelaar.tansu.R
import io.github.frankgrobbelaar.tansu.files.Entry
import io.github.frankgrobbelaar.tansu.files.open
import io.github.frankgrobbelaar.tansu.jobs.Job
import io.github.frankgrobbelaar.tansu.ui.NoticeEffect
import io.github.frankgrobbelaar.tansu.ui.fetch.FetchedEffect
import io.github.frankgrobbelaar.tansu.ui.fetch.FetchingDialog
import io.github.frankgrobbelaar.tansu.ui.fetch.Purpose
import io.github.frankgrobbelaar.tansu.ui.format.Human
import io.github.frankgrobbelaar.tansu.ui.kit.JobCard
import io.github.frankgrobbelaar.tansu.ui.kit.rememberTakesAWhile
import io.github.frankgrobbelaar.tansu.ui.rememberNotificationAsk
import io.github.frankgrobbelaar.tansu.ui.rememberOutside
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.delay

/**
 * The viewer, wired to its ViewModel. Once every picture has been deleted there's nothing to stay
 * for.
 */
@Composable
fun PictureRoute(
    key: Viewer.Picture,
    onBack: () -> Unit,
    onOpenTransfers: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: PicturesViewModel = viewModel(factory = PicturesViewModel.factory(key)),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var dialog by retain { mutableStateOf<PictureDialog?>(null) }
    val outside = rememberOutside(snackbar)
    val askNotifications = rememberNotificationAsk()
    val back by rememberUpdatedState(onBack)
    LaunchedEffect(state.emptied) { if (state.emptied) back() }
    FetchedEffect(state.fetches.fetched, outside, onHandle = viewModel::fetchedHandled)
    NoticeEffect(state.notice, snackbar, onShow = viewModel::noticeShown)
    // Another app can't read a server: the picture comes to the phone first.
    val handOver = { picture: Entry, purpose: Purpose ->
        when {
            state.onServer -> viewModel.fetch(picture, purpose)
            purpose == Purpose.Share -> outside.share(listOf(File(picture.path)))
            else -> outside.open(File(picture.path))
        }
    }
    Box(modifier = modifier) {
        PictureScreen(
            state = state,
            drawerId = key.drawerId,
            actions =
                PictureActions(
                    onShare = { handOver(it, Purpose.Share) },
                    onDownload = { askNotifications { viewModel.download(it) } },
                    onOpenOutside = { handOver(it, Purpose.Open) },
                    onRename = { dialog = PictureDialog.Rename(it) },
                    onDetails = { dialog = PictureDialog.Details(it) },
                    onDelete = { dialog = PictureDialog.Delete(it) },
                    onOpenTransfers = onOpenTransfers,
                ),
            onBack = onBack,
        )
        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding(),
        )
    }
    state.fetches.fetching?.let { FetchingDialog(it, onCancel = viewModel::cancelFetch) }
    PictureDialogHost(
        dialog = dialog,
        state = state,
        onRename = viewModel::rename,
        onDelete = { askNotifications { viewModel.delete(it) } },
        onClose = { dialog = null },
    )
}

/** Full screen on a dark backdrop: swipe for the next, pinch or double-tap to zoom. */
@Composable
fun PictureScreen(
    state: PicturesUiState,
    drawerId: String,
    actions: PictureActions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DarkBars()
    Box(modifier = modifier.fillMaxSize().background(Backdrop)) {
        when {
            state.loading ->
                if (rememberTakesAWhile(true, drawerId))
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
            // On its way back to Browse.
            state.emptied -> Unit
            state.failed || state.pictures.isEmpty() ->
                ViewerMessage(
                    text = stringResource(R.string.viewer_unreadable),
                    modifier = Modifier.align(Alignment.Center),
                )
            else -> Pictures(state, drawerId, actions, onBack)
        }
    }
}

/**
 * The pictures to swipe through, with the bar and the foot of the one on show, which a tap hides.
 */
@Composable
private fun Pictures(
    state: PicturesUiState,
    drawerId: String,
    actions: PictureActions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var chrome by rememberSaveable { mutableStateOf(true) }
    val pictures by rememberUpdatedState(state.pictures)
    // The one on show, for when Android ended tansu behind it: by then there may be more of them.
    val start = state.start.coerceIn(pictures.indices)
    var shown by rememberSaveable { mutableStateOf(pictures[start].path) }
    val pager = remember {
        val place = pictures.indexOfFirst { it.path == shown }
        PagerState(currentPage = if (place < 0) start else place) { pictures.size }
    }
    val picture = pictures[pager.currentPage.coerceIn(pictures.indices)]
    LaunchedEffect(picture.path) { shown = picture.path }
    // One that's deleted while zoomed doesn't leave the next one stuck.
    var zoomed by remember(picture.path) { mutableStateOf(false) }
    // Those that are there, or can't be had.
    val through = remember { mutableStateSetOf<String>() }
    Box(modifier = modifier.fillMaxSize()) {
        HorizontalPager(
            state = pager,
            // The pictures on either side get ready too, so a swipe finds them there.
            beyondViewportPageCount = 1,
            userScrollEnabled = !zoomed,
            key = { pictures[it].path },
        ) { page ->
            val path = pictures[page].path
            val away = abs(page - pager.currentPage)
            Zoomable(onZoom = { zoomed = it }, onTap = { chrome = !chrome }) { zoom ->
                ArrivingPicture(
                    image = DrawerImage(drawerId, pictures[page]),
                    current = away == 0,
                    // The one on show has the way to itself till it's through.
                    whole = away == 0 || path in through || (away == 1 && picture.path in through),
                    onThrough = { through += path },
                    pictureModifier = zoom,
                )
            }
        }
        Chrome(visible = chrome, modifier = Modifier.align(Alignment.TopCenter)) {
            PictureBar(picture, state, actions, onBack)
        }
        Chrome(visible = chrome, modifier = Modifier.align(Alignment.BottomCenter)) {
            Column {
                state.job?.let {
                    UnderWay(it, actions.onOpenTransfers, Modifier.windowInsetsPadding(Sides))
                }
                PictureFoot(picture, place = pager.currentPage + 1, of = pictures.size)
            }
        }
    }
}

@Composable
private fun Chrome(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        content()
    }
}

/** The download or delete under way, once it's taken a moment: most are through before that. */
@Composable
private fun UnderWay(job: Job, onClick: () -> Unit, modifier: Modifier = Modifier) {
    if (rememberTakesAWhile(true, job.id.toString())) JobCard(job, onClick, modifier)
}

/** What the phone keeps on either side when it's turned: its camera, or the navigation bar. */
private val Sides: WindowInsets
    @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)

/** Which picture this is, its size and when it was taken or last changed. */
@Composable
private fun PictureFoot(picture: Entry, place: Int, of: Int, modifier: Modifier = Modifier) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, FootShade)))
                .navigationBarsPadding()
                .windowInsetsPadding(Sides)
                .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 16.dp)
    ) {
        Text(
            text = stringResource(R.string.viewer_place, place, of),
            style = MaterialTheme.typography.titleSmall,
            color = Light,
        )
        Text(
            text = Human.meta(picture),
            style = MaterialTheme.typography.labelMedium,
            color = Light.copy(alpha = 0.72f),
        )
    }
}

/** How far a picture is zoomed and panned, never past its edges. */
@Stable
private class Zoom {
    var scale by mutableFloatStateOf(1f)
        private set

    var offset by mutableStateOf(Offset.Zero)
        private set

    var size = IntSize.Zero

    val zoomed: Boolean
        get() = scale > 1f

    /** In on the point tapped, or back out. */
    fun toggle(at: Offset) {
        if (zoomed) {
            scale = 1f
            offset = Offset.Zero
        } else {
            scale = DOUBLE_TAP_ZOOM
            val middle = Offset(size.width / 2f, size.height / 2f)
            offset = inBounds((middle - at) * (scale - 1))
        }
    }

    fun change(zoomBy: Float, panBy: Offset) {
        scale = (scale * zoomBy).coerceIn(1f, MAX_ZOOM)
        offset = if (zoomed) inBounds(offset + panBy) else Offset.Zero
    }

    private fun inBounds(wanted: Offset): Offset {
        val x = size.width * (scale - 1) / 2
        val y = size.height * (scale - 1) / 2
        return Offset(wanted.x.coerceIn(-x, x), wanted.y.coerceIn(-y, y))
    }
}

/**
 * A [picture] that zooms with two fingers or a double tap, and pans while zoomed. At its own size
 * it leaves one-finger swipes to the pager.
 */
@Composable
private fun Zoomable(
    onZoom: (Boolean) -> Unit,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
    picture: @Composable (Modifier) -> Unit,
) {
    val zoom = remember { Zoom() }
    val zoomed by rememberUpdatedState(onZoom)
    val tapped by rememberUpdatedState(onTap)
    Box(
        modifier =
            modifier
                .fillMaxSize()
                .onSizeChanged { zoom.size = it }
                .pointerInput(zoom) {
                    detectTapGestures(
                        onTap = { tapped() },
                        onDoubleTap = { at ->
                            zoom.toggle(at)
                            zoomed(zoom.zoomed)
                        },
                    )
                }
                .pointerInput(zoom) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.size > 1 || zoom.zoomed) {
                                zoom.change(event.calculateZoom(), event.calculatePan())
                                zoomed(zoom.zoomed)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }
    ) {
        picture(
            Modifier.graphicsLayer {
                scaleX = zoom.scale
                scaleY = zoom.scale
                translationX = zoom.offset.x
                translationY = zoom.offset.y
            }
        )
    }
}

/** Whether a picture is there. */
private enum class Arrival {
    OnItsWay,
    Here,
    Failed,
}

/**
 * A picture as it comes: until the [whole] of it is wanted, and then until that's here, its
 * thumbnail stands in for it, if there's one ready. [pictureModifier] is put on either.
 */
@Composable
private fun ArrivingPicture(
    image: DrawerImage,
    current: Boolean,
    whole: Boolean,
    onThrough: () -> Unit,
    modifier: Modifier = Modifier,
    pictureModifier: Modifier = Modifier,
) {
    var arrival by remember(image) { mutableStateOf(Arrival.OnItsWay) }
    var attempt by remember(image) { mutableIntStateOf(0) }
    // Asked for along with the picture, the thumbnail in its start would come little sooner than
    // it.
    var stoodIn by remember(image) { mutableStateOf(false) }
    LaunchedEffect(image) {
        delay(HEAD_START_MILLIS)
        stoodIn = true
    }
    LaunchedEffect(current) {
        // What couldn't be had ahead of time may be there now that it's wanted.
        if (current && arrival == Arrival.Failed) {
            arrival = Arrival.OnItsWay
            attempt++
        }
    }
    Box(modifier = modifier.fillMaxSize()) {
        if (arrival == Arrival.OnItsWay) {
            Fitted(
                model = DrawerThumbnail(image, ready = true),
                modifier = pictureModifier,
                onArrive = { stoodIn = true },
            )
        }
        if (whole && stoodIn) {
            key(attempt) {
                Fitted(
                    model = image,
                    modifier = pictureModifier,
                    onArrive = { here ->
                        arrival = if (here) Arrival.Here else Arrival.Failed
                        onThrough()
                    },
                )
            }
        }
        if (arrival == Arrival.Failed) {
            ViewerMessage(
                text = stringResource(R.string.picture_unreadable),
                modifier = Modifier.align(Alignment.Center),
            )
        } else if (rememberTakesAWhile(arrival == Arrival.OnItsWay, image.path)) {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
}

/** The picture [model] stands for, as big as fits. It says whether it could be had. */
@Composable
private fun Fitted(
    model: Any,
    modifier: Modifier = Modifier,
    onArrive: (Boolean) -> Unit = {},
) {
    AsyncImage(
        model = model,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        onSuccess = { onArrive(true) },
        onError = { onArrive(false) },
        modifier = modifier.fillMaxSize(),
    )
}

/** How long a thumbnail has before the picture it stands in for is asked for too. */
private const val HEAD_START_MILLIS = 500L

private const val DOUBLE_TAP_ZOOM = 2.5f
private const val MAX_ZOOM = 5f
private val FootShade = Color(0x99000000)
