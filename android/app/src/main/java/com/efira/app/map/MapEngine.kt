package com.efira.app.map

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import com.efira.app.R
import com.efira.app.core.FileSite
import com.efira.app.core.SiteNetwork
import com.efira.app.core.MapStyleId
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.constants.MapLibreConstants
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.layers.TransitionOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.TileSet
import org.maplibre.android.style.sources.VectorSource
import org.json.JSONObject

/**
 * The MapLibre Native map: the view, the base style and the app's layers (phone dot, modem track, lines to sites, file
 * sites). Drawn into a TextureView so the glass panels over it can blur it.
 */
class MapEngine(private val context: Context, start: com.efira.app.core.CameraPosition) {
    val view: MapView
    private var map: MapLibreMap? = null
    private var style: Style? = null

    private var styleId = MapStyleId.entries.first()
    private var dark = false
    private var bottomPadding = 0
    private var topPadding = 0
    private var leftPadding = 0
    private var rightPadding = 0

    var onCameraIdle: ((lat: Double, lon: Double, zoom: Double) -> Unit)? = null
    private val frameListeners = LinkedHashSet<() -> Unit>()

    private val idleListeners = LinkedHashSet<() -> Unit>()

    fun addIdleListener(listener: () -> Unit) {
        idleListeners.add(listener)
    }

    fun removeIdleListener(listener: () -> Unit) {
        idleListeners.remove(listener)
    }

    /** Called when a gesture starts panning, zooming or tilting the map. */
    private val gestureListeners = LinkedHashSet<() -> Unit>()

    fun addGestureListener(listener: () -> Unit) {
        gestureListeners.add(listener)
    }

    fun removeGestureListener(listener: () -> Unit) {
        gestureListeners.remove(listener)
    }

    private fun gestureBegan() {
        aimedUntil = 0L
        untie()
        for (listener in gestureListeners.toList()) listener()
    }

    /** Called on every touch-down, before the map handles it. */
    private val touchListeners = LinkedHashSet<() -> Unit>()

    fun addTouchListener(listener: () -> Unit) {
        touchListeners.add(listener)
    }

    fun removeTouchListener(listener: () -> Unit) {
        touchListeners.remove(listener)
    }

    init {
        MapLibre.getInstance(context)
        // Signs map requests for Google imagery via efira.app and answers those for the file sites' tiles; needs MapLibre
        // initialised first.
        GoogleImageryHeaders.install()
        MapOnline.start(context)
        ambientCacheSized(context)
        val options = MapLibreMapOptions.createFromAttributes(context)
            .camera(CameraPosition.Builder().target(LatLng(start.lat, start.lon)).zoom(start.zoom).build())
            .textureMode(true)
            // The app's background, not MapLibre's beige, until the first frame.
            .foregroundLoadColor(android.graphics.Color.TRANSPARENT)
            .compassEnabled(false)
            .logoEnabled(false)
            // The app draws its own credits button (MapCreditsButton).
            .attributionEnabled(false)
            // Up to MapLibre's 60°; CameraSnapshot accounts for tilt when placing the halo.
            .tiltGesturesEnabled(true)
            .minZoomPreference(4.0)
            .maxZoomPreference(19.5)
        MapGlyphs.attach(context)
        view = MapView(context, options)
        view.onCreate(null)
        listenToTouches()
        // Vector sources (OpenFreeMap) bring credits in TileJSON, after the style loads.
        view.addOnSourceChangedListener { refreshCredits() }
        view.getMapAsync { ready ->
            map = ready
            ready.addOnMapClickListener(::handleClick)
            // Overlays follow the drawn frame, not the camera, which runs ahead of it.
            view.addOnDidFinishRenderingFrameListener { fully, _, _ ->
                frame()
                if (fully) onDrawnFully?.invoke()
            }
            ready.addOnMoveListener(object : MapLibreMap.OnMoveListener {
                override fun onMoveBegin(detector: org.maplibre.android.gestures.MoveGestureDetector) = gestureBegan()

                override fun onMove(detector: org.maplibre.android.gestures.MoveGestureDetector) = Unit
                override fun onMoveEnd(detector: org.maplibre.android.gestures.MoveGestureDetector) = Unit
            })
            ready.addOnScaleListener(object : MapLibreMap.OnScaleListener {
                override fun onScaleBegin(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) = gestureBegan()

                override fun onScale(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) = Unit
                override fun onScaleEnd(detector: org.maplibre.android.gestures.StandardScaleGestureDetector) = Unit
            })
            // Tilting counts as moving the map too.
            ready.addOnShoveListener(object : MapLibreMap.OnShoveListener {
                override fun onShoveBegin(detector: org.maplibre.android.gestures.ShoveGestureDetector) = gestureBegan()

                override fun onShove(detector: org.maplibre.android.gestures.ShoveGestureDetector) = Unit
                override fun onShoveEnd(detector: org.maplibre.android.gestures.ShoveGestureDetector) = Unit
            })
            ready.addOnCameraIdleListener {
                frame()
                askGoogleCopyright()
                val position = ready.cameraPosition
                position.target?.let { onCameraIdle?.invoke(it.latitude, it.longitude, position.zoom) }
                for (listener in idleListeners.toList()) listener()
            }
            loadStyle()
        }
    }

    // ───────────────────────────── Camera ─────────────────────────────

    /** Called after every frame the map draws, so overlays can follow it. */
    fun addFrameListener(listener: () -> Unit) = frameListeners.add(listener)

    fun removeFrameListener(listener: () -> Unit) = frameListeners.remove(listener)

    private fun frame() {
        for (listener in frameListeners.toList()) listener()
    }

    val zoom: Double get() = map?.cameraPosition?.zoom ?: 0.0
    val density: Float get() = context.resources.displayMetrics.density
    val bearing: Double get() = map?.cameraPosition?.bearing ?: 0.0
    /** Tilt in degrees; 0 looks straight down. */
    val pitch: Double get() = map?.cameraPosition?.tilt ?: 0.0

    // Observes only: returning false leaves every touch to the map.
    @SuppressLint("ClickableViewAccessibility")
    private fun listenToTouches() {
        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) for (listener in touchListeners.toList()) listener()
            false
        }
    }

    /** The style's [credits], kept while the next style loads. */
    var creditsLines by mutableStateOf<List<String>>(emptyList())
        private set

    /** Px the map's panels move down in the app's own shots (ui/shot), for the credits line over them. */
    var shotDrop: () -> Int = { 0 }

    /** Px of the buttons over the legend, for the credits line above them; not part of the camera's padding. */
    var creditsLift by mutableIntStateOf(0)

    var creditsRoom by mutableStateOf(CreditsRoom(left = false, bottom = 0, side = 0))
        private set

    /** The short credit this style must keep visible at all times ([MapStyles.keptCredit]), or null. */
    var creditsKept by mutableStateOf<String?>(null)
        private set

    /** True while the legend shows the kept credit (LegendCredit); otherwise the credits line shows it. */
    var creditsUnderLegend by mutableStateOf(false)

    /**
     * Source credits as HTML, deduplicated, plus Google's viewport copyright line where it must stay visible, and
     * "Powered by Esri" under Esri's imagery (Esri's attribution rules: on the map or behind a button).
     */
    fun credits(): List<String> =
        map?.style?.sources.orEmpty().mapNotNull { source -> source.attribution?.trim()?.takeIf { it.isNotEmpty() } }.distinct() +
            listOfNotNull(googleCopyright?.takeIf { MapStyles.shown(styleId) == MapStyleId.GOOGLE_SATELLITE && googleImagery.creditKept }) +
            listOfNotNull(MapStyles.ESRI_POWERED.takeIf { MapStyles.shown(styleId) == MapStyleId.SATELLITE })

    /** Refreshes the credits once the style has loaded; while one loads, the old ones stay. */
    private fun refreshCredits() {
        if (map?.style == null) return
        creditsKept = MapStyles.keptCredit(MapStyles.shown(styleId), googleCopyright)
        val now = credits()
        if (now != creditsLines) creditsLines = now
        askGoogleCopyright()
    }

    /** Google's copyright line for the current view, where it must stay visible ([MapStyles.keptCredit]). */
    private var googleCopyright: String? = null

    /** The view [googleCopyright] was last requested for: zoom and edges, as sent. */
    private var googleCopyrightAsked: String? = null

    /** Requests [googleCopyright] for the current view if it changed since the last request. */
    private fun askGoogleCopyright() {
        if (MapStyles.shown(styleId) != MapStyleId.GOOGLE_SATELLITE || !googleImagery.creditKept) return
        val ready = map ?: return
        val edges = visibleBounds() ?: return
        // A 256 px raster tile at map zoom z is a Google tile at z + 1.
        val zoom = (ready.cameraPosition.zoom + 1).toInt().coerceIn(0, googleImagery.maxZoom)
        val asked = String.format(java.util.Locale.US, "%d/%.2f/%.2f/%.2f/%.2f", zoom, edges[3], edges[1], edges[2], edges[0])
        if (asked == googleCopyrightAsked) return
        googleCopyrightAsked = asked
        googleImagery.viewportCopyright(zoom, north = edges[3], south = edges[1], east = edges[2], west = edges[0]) { text ->
            if (asked != googleCopyrightAsked || text == null) return@viewportCopyright
            googleCopyright = text
            refreshCredits()
        }
    }

    /** Visible area as west, south, east, north (all corners, tilted or rotated); null before the map is up. */
    fun visibleBounds(): DoubleArray? {
        val bounds = map?.projection?.visibleRegion?.latLngBounds ?: return null
        return doubleArrayOf(bounds.longitudeWest, bounds.latitudeSouth, bounds.longitudeEast, bounds.latitudeNorth)
    }

    /** MapLibre's camera position: equal while the map hasn't moved (frames also fire for other animations). */
    fun cameraPosition(): CameraPosition? = map?.cameraPosition

    /** The current camera, for overlays (LocationHalo) to project points with later. */
    fun cameraSnapshot(): CameraSnapshot? {
        val current = map ?: return null
        val position = current.cameraPosition
        val target = position.target ?: return null
        val at = current.projection.toScreenLocation(target)
        return CameraSnapshot(target.latitude, target.longitude, position.zoom, position.bearing, at.x, at.y, density, position.tilt, view.height.toFloat(), position.fov)
    }

    // animateCamera is MapLibre's flyTo, which zooms out midway on long moves. A move started during it would take
    // that midway zoom as the current one, so moves restarted every frame drift out further each time. Every animated
    // move records the zoom it ends at and until when (uptime ms); a move started before then builds on that zoom.
    private var aimedZoom = 0.0
    private var aimedUntil = 0L
    private var aimedMs = 0
    private var aimedFrom: CameraPosition? = null
    private var aimedNorth = false

    /** The zoom the running camera move ends at, else the current one. */
    private fun heldZoom(current: MapLibreMap): Double =
        if (SystemClock.uptimeMillis() < aimedUntil) aimedZoom else current.cameraPosition.zoom

    /** Records [zoom], clamped to the map's limits, as the end of a move of [durationMs], [north] up; returns it clamped. */
    private fun aim(current: MapLibreMap, zoom: Double, durationMs: Int, north: Boolean = false): Double {
        aimedZoom = zoom.coerceIn(current.minZoomLevel, current.maxZoomLevel)
        aimedUntil = SystemClock.uptimeMillis() + durationMs
        aimedMs = durationMs
        aimedFrom = current.cameraPosition
        aimedNorth = north
        return aimedZoom
    }

    /**
     * Keeps the camera on a moving point at the zoom it is heading for: a pan (easeTo, the same ease-out curve as
     * flyTo) while the point is near ([far]), a fly beyond.
     */
    fun follow(lat: Double, lon: Double, durationMs: Int, bearing: Double? = null) {
        untie()
        val current = map ?: return
        val position = CameraPosition.Builder()
            .target(LatLng(lat, lon))
            .zoom(aim(current, heldZoom(current), durationMs))
            .padding(leftPadding.toDouble(), topPadding.toDouble(), rightPadding.toDouble(), bottomPadding.toDouble())
            .apply { if (bearing != null) bearing(bearing) }
            .build()
        val update = CameraUpdateFactory.newCameraPosition(position)
        val from = current.cameraPosition.target ?: return
        if (far(doubleArrayOf(from.latitude, from.longitude), doubleArrayOf(lat, lon))) current.animateCamera(update, durationMs)
        else current.easeCamera(update, durationMs)
    }

    /** [a] and [b] are more than [FOLLOW_PAN_SCREENS] of the map's longer side apart: a pan would cross unloaded tiles. */
    private fun far(a: DoubleArray, b: DoubleArray): Boolean = screenDistance(a, b) > FOLLOW_PAN_SCREENS * maxOf(view.width, view.height)

    // The camera keeps the phone's dot centred in every frame of the dot's own move. Moved apart from the dot
    // ([follow]), it starts a frame later, which shows on quick moves: the dot jerks off centre and back.
    private var tied = false
    /** A tied camera is finishing a zoom or a turn north ([aim]), which its own moves would cut short. */
    private var finishing = false

    /** Ties the camera to the phone's dot, until it is moved elsewhere or a gesture begins. */
    fun tie() {
        tied = true
        startMarkers()
    }

    fun untie() {
        tied = false
        finishing = false
    }

    private fun centreOn(place: DoubleArray) {
        val current = map ?: return
        val position = CameraPosition.Builder()
            .target(LatLng(place[0], place[1]))
            .zoom(current.cameraPosition.zoom)
            .padding(leftPadding.toDouble(), topPadding.toDouble(), rightPadding.toDouble(), bottomPadding.toDouble())
        val left = aimedUntil - SystemClock.uptimeMillis()
        val from = aimedFrom
        if (from != null && (left > 0 || finishing)) {
            finishing = left > 0
            val done = if (finishing) moveEase.getInterpolation(1f - left.toFloat() / aimedMs).toDouble() else 1.0
            position.zoom(from.zoom + (aimedZoom - from.zoom) * done)
            if (aimedNorth) position.bearing((if (from.bearing > 180) from.bearing - 360 else from.bearing) * (1 - done)).tilt(from.tilt * (1 - done))
        }
        current.moveCamera(CameraUpdateFactory.newCameraPosition(position.build()))
    }

    /** Moves the camera, timed like GL JS flyTo at [speed]; [animate] false jumps. */
    fun flyTo(
        lat: Double, lon: Double, zoom: Double? = null, minZoom: Double? = null, speed: Double = 1.2, animate: Boolean = true, durationMs: Int? = null,
        /** Degrees from north; null keeps the current one. */
        bearing: Double? = null,
    ) {
        untie()
        val current = map ?: return
        val held = heldZoom(current)
        val nextZoom = zoom ?: minZoom?.let { maxOf(it, held) } ?: held
        val position = CameraPosition.Builder()
            .target(LatLng(lat, lon))
            .zoom(nextZoom)
            .padding(leftPadding.toDouble(), topPadding.toDouble(), rightPadding.toDouble(), bottomPadding.toDouble())
            .apply { if (bearing != null) bearing(bearing) }
            .build()
        if (!animate) {
            aimedUntil = 0L
            current.moveCamera(CameraUpdateFactory.newCameraPosition(position))
            return
        }
        val duration = durationMs ?: flyDuration(lat, lon, nextZoom, speed)
        aim(current, nextZoom, duration)
        current.animateCamera(CameraUpdateFactory.newCameraPosition(position), duration)
    }

    /** GL JS flyTo's duration in ms: the length of its zoom-out-and-in path (curve 1.42) over [speed]. */
    private fun flyDuration(lat: Double, lon: Double, zoom: Double, speed: Double): Int {
        val current = map ?: return 650
        val camera = cameraSnapshot() ?: return 650
        val density = this.density
        val to = camera.toScreen(lat, lon)
        val from = current.projection.toScreenLocation(current.cameraPosition.target ?: return 650)
        val u1 = Math.hypot((to.x - from.x).toDouble(), (to.y - from.y).toDouble()) / density
        val w0 = maxOf(view.width, view.height) / density.toDouble()
        val w1 = w0 / Math.pow(2.0, zoom - current.cameraPosition.zoom)
        val rho = 1.42
        val rho2 = rho * rho
        fun r(descent: Boolean): Double {
            val b = (w1 * w1 - w0 * w0 + (if (descent) -1 else 1) * rho2 * rho2 * u1 * u1) / (2 * (if (descent) w1 else w0) * rho2 * u1)
            return Math.log(Math.sqrt(b * b + 1) - b)
        }
        var path = (r(true) - r(false)) / rho
        if (u1 < 0.000001 || !path.isFinite()) path = Math.abs(Math.log(w1 / w0)) / rho
        return (1000 * path / speed).toInt().coerceIn(1, 4000)
    }

    /** Fits the camera to all [places] (lat, lon), within the part of the map the panels leave free. */
    fun fitTo(places: List<Pair<Double, Double>>, maxZoom: Double = 15.5) {
        untie()
        val current = map ?: return
        if (places.isEmpty()) return
        val minLat = places.minOf { it.first }
        val maxLat = places.maxOf { it.first }
        val minLon = places.minOf { it.second }
        val maxLon = places.maxOf { it.second }
        if (maxLat - minLat < 1e-5 && maxLon - minLon < 1e-5) {
            flyTo(minLat, minLon, minZoom = minOf(maxZoom, 15.0))
            return
        }
        val bounds = LatLngBounds.Builder().include(LatLng(minLat, minLon)).include(LatLng(maxLat, maxLon)).build()
        val margin = (48 * context.resources.displayMetrics.density).toInt()
        val fit = current.getCameraForLatLngBounds(bounds, intArrayOf(leftPadding + margin, topPadding + margin, rightPadding + margin, bottomPadding + margin)) ?: return
        val position = CameraPosition.Builder()
            .target(fit.target)
            .zoom(aim(current, minOf(fit.zoom, maxZoom), 650))
            .padding(leftPadding.toDouble(), topPadding.toDouble(), rightPadding.toDouble(), bottomPadding.toDouble())
            .build()
        current.animateCamera(CameraUpdateFactory.newCameraPosition(position), 650)
    }

    /** From the zoom a running move ends at, so quick taps add up. */
    fun zoomBy(delta: Double) {
        val current = map ?: return
        current.animateCamera(CameraUpdateFactory.zoomTo(aim(current, heldZoom(current) + delta, 300)), 300)
    }

    /** Also resets the tilt. */
    fun resetNorth() {
        val current = map ?: return
        val zoom = aim(current, heldZoom(current), 300, north = true)
        current.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(current.cameraPosition).zoom(zoom).bearing(0.0).tilt(0.0).build()), 300)
    }

    /**
     * Sets the px covered by floating panels; the camera centres in the rest. [attributionLeft] and [attributionBottom]
     * (px from the map's bottom to the 20 dp credits button's bottom) place the credits ([creditsRoom]); [iconSide]: where more
     * is covered level with the button.
     */
    fun setPadding(
        top: Int, bottom: Int, attributionLeft: Boolean = false, attributionBottom: Int? = null, left: Int = 0, right: Int = 0,
        iconSide: Int = if (attributionLeft) left else right,
    ) {
        topPadding = top
        bottomPadding = bottom
        leftPadding = left
        rightPadding = right
        creditsRoom = CreditsRoom(attributionLeft, bottom, if (attributionLeft) left else right, attributionBottom, far = if (attributionLeft) right else left, iconSide = iconSide)
    }

    // ───────────────────────────── My place ─────────────────────────────

    private var me: DoubleArray? = null
    private var meFrom: DoubleArray? = null
    private var meMoveStart = 0L
    private var meMoveNs = 0L
    private var markersRunning = false

    /** easeTo's curve, so the dot and the camera that [follow]s it move together. */
    private val moveEase = android.view.animation.PathInterpolator(0f, 0f, 0.25f, 1f)

    /** Sets the phone's dot (null: none); a new fix glides over [durationMs]. */
    fun setMyLocation(lat: Double?, lon: Double?, durationMs: Int = MOVE_MS) {
        val next = if (lat != null && lon != null) doubleArrayOf(lat, lon) else null
        val target = me
        // The modem repeats the same fix with every reading.
        if (next != null && target != null && next[0] == target[0] && next[1] == target[1]) return
        val from = currentMe()
        // Tiny steps (a still phone's jitter) and off-screen ones jump: each glide frame redraws the whole map. So do
        // far ones with the camera tied to the dot.
        val glide = from != null && next != null && (onScreen(from) || onScreen(next)) &&
            screenDistance(from, next) >= MIN_GLIDE_DP * density && !(tied && far(from, next))
        meFrom = if (glide) from else null
        me = next
        meMoveStart = System.nanoTime()
        meMoveNs = durationMs * 1_000_000L
        startMarkers()
    }

    private fun screenDistance(a: DoubleArray, b: DoubleArray): Float {
        val projection = map?.projection ?: return Float.MAX_VALUE
        val pa = projection.toScreenLocation(LatLng(a[0], a[1]))
        val pb = projection.toScreenLocation(LatLng(b[0], b[1]))
        return kotlin.math.hypot(pa.x - pb.x, pa.y - pb.y)
    }

    private fun currentMe(): DoubleArray? {
        val to = me ?: return null
        val from = meFrom ?: return to
        val eased = moveEase.getInterpolation(((System.nanoTime() - meMoveStart).toFloat() / meMoveNs).coerceIn(0f, 1f))
        return doubleArrayOf(from[0] + (to[0] - from[0]) * eased, from[1] + (to[1] - from[1]) * eased)
    }

    private var markersJson: String? = null

    /**
     * Bumped when the dot or the map's covered state changes; LocationHalo redraws on it. The halo is an overlay
     * because animating a map layer makes MapLibre redraw the whole map hundreds of times a second.
     */
    val markersVersion = androidx.compose.runtime.mutableIntStateOf(0)

    /** Where the halo goes: the phone's dot, mid-glide included. */
    fun haloPlaces(): List<DoubleArray> = listOfNotNull(currentMe())

    val haloShown: Boolean get() = !background && !covered && me != null

    /** Moves the dot each frame while it glides; idle otherwise. */
    private val markersFrame = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val gliding = meFrom != null && System.nanoTime() - meMoveStart < meMoveNs
            // In the background nothing animates: the dot jumps to its fix.
            val place = if (background) me else currentMe()
            if (tied && place != null) centreOn(place)
            val places = listOfNotNull(place)
            style?.let { loaded ->
                val json = places.joinToString(",", prefix = """{"type":"FeatureCollection","features":[""", postfix = "]}") {
                    """{"type":"Feature","geometry":{"type":"Point","coordinates":[${it[1]},${it[0]}]},"properties":{}}"""
                }
                if (json != markersJson) {
                    (loaded.getSource(SOURCE_MARKERS) as? GeoJsonSource)?.setGeoJson(json)
                    markersJson = json
                }
            }
            if ((gliding || finishing) && !background && !covered) {
                android.view.Choreographer.getInstance().postFrameCallback(this)
            } else {
                markersRunning = false
            }
        }
    }

    /** True if [place] is within the view, with room for its halo. */
    fun onScreen(place: DoubleArray): Boolean {
        val at = map?.projection?.toScreenLocation(LatLng(place[0], place[1])) ?: return false
        val margin = 28 * density
        return at.x >= -margin && at.y >= -margin && at.x <= view.width + margin && at.y <= view.height + margin
    }

    private fun startMarkers() {
        markersVersion.intValue++
        if (markersRunning || covered) return
        markersRunning = true
        android.view.Choreographer.getInstance().postFrameCallback(markersFrame)
    }

    private fun addMarkers(style: Style) {
        markersJson = null
        // Synchronous: updated on a worker, the dot comes frames after a camera that jumped with it, so off centre or
        // off screen while moves follow each other.
        style.addSource(GeoJsonSource(SOURCE_MARKERS, EMPTY, org.maplibre.android.style.sources.GeoJsonOptions().withSynchronousUpdate(true)))
        style.addLayer(
            CircleLayer(LAYER_MARKER_DOT, SOURCE_MARKERS).withProperties(
                PropertyFactory.circleColor(MyPlaceColor.toArgb()),
                PropertyFactory.circleRadius(MY_PLACE_RADIUS),
                PropertyFactory.circleStrokeColor("#ffffff"),
                PropertyFactory.circleStrokeWidth(MY_PLACE_RIM),
            ),
        )
        startMarkers()
    }

    // ───────────────────────────── The base map ─────────────────────────────

    private var satelliteLabels = false

    /** [labels] adds the reference labels layer over satellite imagery. */
    fun setStyle(id: MapStyleId, dark: Boolean, labels: Boolean = false) {
        if (id == styleId && dark == this.dark && labels == satelliteLabels && style != null) return
        styleId = id
        this.dark = dark
        satelliteLabels = labels
        googleCopyrightAsked = null
        loadStyle()
    }

    // ───────────────────────────── Cell files ─────────────────────────────

    private var fileSites: FileSiteLayer? = null
    private var fileSelectedJson = EMPTY
    private var fileSelected: FileSite? = null
    private val fileReach = SiteReach()

    /** A file site tapped: its file's index in the list the layer was made of, and the site's in the file. */
    var onFileSiteClick: ((file: Int, site: Int) -> Unit)? = null

    /** A place tapped, whatever is there; while set, nothing else is told of taps. */
    var onPlaceClick: ((lat: Double, lon: Double) -> Unit)? = null

    /** The middle of what the panels leave free, px in [view]: where the camera puts its target. */
    fun middle(): PointF = PointF((leftPadding + view.width - rightPadding) / 2f, (topPadding + view.height - bottomPadding) / 2f)

    /** The place the map has at [point], px in [view]; null before the map is up. */
    fun placeAt(point: PointF): com.efira.app.modem.LatLon? = map?.projection?.fromScreenLocation(point)?.let { com.efira.app.modem.LatLon(it.latitude, it.longitude) }

    /** What [setFileSites] was last given, for [FileSiteLayer.of] to keep of it what stays. */
    val fileLayer: FileSiteLayer? get() = fileSites

    /**
     * Two sets of the marks' source and layer take turns, 0 and 1, so that the next is drawn before the last goes:
     * [fileTurn] is the newest, [fileTurnShown] the one to be seen until the newest is drawn.
     */
    private var fileTurn = 0
    private var fileTurnShown = 0
    private var fileSwitches = 0

    /** Whose marks are seen, and whose names are on the map ([FileSiteLayer.all]). */
    private var fileShown: FileSiteLayer? = null
    private var fileNamed: FileSiteLayer? = null

    /** The sites of the enabled files; null for none. */
    fun setFileSites(layer: FileSiteLayer?) {
        if (layer?.key == fileSites?.key) return
        fileSites = layer
        FileSiteTiles.layers = listOfNotNull(layer, layer?.all, fileShown, fileNamed)
        val loaded = style ?: return
        // Another that was not drawn yet goes unseen.
        val last = fileTurnShown
        fileTurn = 1 - last
        removeFileMarks(loaded, fileTurn)
        addFileMarksLayer(loaded, shown = false)
        addPetals(loaded)
        val switch = ++fileSwitches
        fun later(ms: Long, then: () -> Unit) = view.postDelayed({ if (switch == fileSwitches && style === loaded) then() }, ms)
        // The marks that stay are drawn over themselves, so only those that come or go are seen to fade.
        var swapped = false
        fun swap() {
            if (swapped) return
            swapped = true
            onDrawnFully = null
            fileTurnShown = fileTurn
            fileShown = layer
            fadeFileMarks(loaded, fileTurn, 1f)
            if (layer != null && layer.all.key == fileNamed?.key) leaveHiddenNames(loaded) else addFileNames(loaded)
            paintPetals(loaded, fade = true)
            later(FILE_FADE_MS) { fadeFileMarks(loaded, last, 0f) }
            later(2 * FILE_FADE_MS) {
                removeFileMarks(loaded, last)
                removeLastPetals(loaded)
                FileSiteTiles.layers = listOfNotNull(layer, layer?.all)
            }
        }
        // Once all is drawn; a base map without a network never is. A frame begun before this may still say it is.
        val from = android.os.SystemClock.uptimeMillis() + FILE_SOON_MS
        onDrawnFully = { if (android.os.SystemClock.uptimeMillis() > from) later(0, ::swap) }
        later(FILE_LATE_MS, ::swap)
    }

    private var petalsOn = true

    /** Shows where the sites' antennas look, or not. */
    fun setFileAzimuths(on: Boolean) {
        if (on == petalsOn) return
        petalsOn = on
        style?.let { paintPetals(it, fade = true) }
    }

    /**
     * The petals of the masts of a [FileSiteLayer.all], whose [key] it is. Each of [networks] has layers of its own: a
     * colour read from the petals would be sent to the GPU anew with every frame (MapLibre 13.7, several ms each). Past
     * [PETAL_LAYERS] the small ones share.
     */
    private class PetalSet(val key: String, number: Int, networks: List<SiteNetwork>) {
        val source = "$SOURCE_FILE_PETALS$number"
        val layers = (networks.take(PETAL_LAYERS).map(::listOf) + listOf(networks.drop(PETAL_LAYERS)).filter { it.isNotEmpty() })
            .mapIndexed { index, group -> Petals(group, "$source-$index") }
    }

    private class Petals(val networks: List<SiteNetwork>, val fill: String) {
        val line = "$fill-line"
    }

    /** Those on the map, the newest last; the others are there until it is drawn. */
    private var petals: List<PetalSet> = emptyList()
    private var petalSets = 0

    /** Puts the sites' petals at the bottom, for [paintPetals] to bring in. */
    private fun addPetals(style: Style) {
        val sites = fileSites?.all ?: return
        petals.find { it.key == sites.key }?.let {
            petals = petals - it + it
            return
        }
        val set = PetalSet(sites.key, petalSets++, sites.networks)
        petals += set
        val tiles = TileSet("2.2.0", FileSiteTiles.petalsTemplate(sites)).apply {
            setMinZoom(FileSiteLayer.PETALS_FROM.toFloat())
            setMaxZoom(FileSiteLayer.MAX_ZOOM.toFloat())
        }
        style.addSource(VectorSource(set.source, tiles).apply { setVolatile(true) })
        // Without any opacity their tiles would not be read before they are to be seen.
        val unseen = if (petalsOn) PETALS_UNSEEN else 0f
        for (each in set.layers) {
            val whose = Expression.`in`(Expression.get("c"), Expression.literal(each.networks.map(FileSites::owner).toTypedArray<Any>()))
            style.addLayerBelow(
                FillLayer(each.fill, set.source).withSourceLayer(FileSiteLayer.NAME).withProperties(PropertyFactory.fillOpacity(unseen), PropertyFactory.fillAntialias(false))
                    .also { it.setFilter(whose); it.minZoom = FileSiteLayer.PETALS_FROM.toFloat() },
                LAYER_SECTORS + 0,
            )
            style.addLayerBelow(
                LineLayer(each.line, set.source).withSourceLayer(FileSiteLayer.NAME).withProperties(
                    PropertyFactory.lineOpacity(unseen),
                    PropertyFactory.lineWidth(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(13, 0.6f), Expression.stop(17, 1.2f))),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                    // A sector has one edge, its longest petal's.
                ).also { it.setFilter(Expression.all(whose, Expression.not(Expression.has("s")))); it.minZoom = FileSiteLayer.PETALS_FROM.toFloat() },
                LAYER_SECTORS + 0,
            )
        }
    }

    /** Gives the petals their colours and strength, none to those off the map. */
    private fun paintPetals(style: Style, fade: Boolean) {
        val shown = fileSites?.networks.orEmpty().map(FileSites::owner).toSet()
        val fading = TransitionOptions(if (fade) PETALS_FADE_MS else 0, 0)
        // Stronger over imagery, where a pale petal is lost among roofs and fields.
        val satellite = styleId.isSatellite
        val (far, near) = if (satellite) 0.1f to 0.13f else 0.08f to 0.11f
        val (edgeFar, edgeNear) = if (satellite) 0.45f to 0.7f else 0.25f to 0.5f
        fun byZoom(vararg stops: Pair<Double, Float>) =
            Expression.interpolate(Expression.linear(), Expression.zoom(), *stops.map { Expression.stop(it.first, it.second) }.toTypedArray())
        for (set in petals) for (each in set.layers) {
            val fill = style.getLayer(each.fill) as? FillLayer ?: continue
            val line = style.getLayer(each.line) as? LineLayer ?: continue
            fill.fillOpacityTransition = fading
            fill.fillColorTransition = fading
            line.lineOpacityTransition = fading
            line.lineColorTransition = fading
            val color = { network: SiteNetwork -> android.graphics.Color.BLACK or network.look.rgb }
            val left = each.networks.map(FileSites::owner).filter { it in shown }
            if (each.networks.size == 1) {
                fill.setProperties(PropertyFactory.fillColor(color(each.networks[0])))
                line.setProperties(PropertyFactory.lineColor(color(each.networks[0])))
            } else {
                val colors = Expression.match(Expression.get("c"), Expression.color(0), *each.networks.map { Expression.stop(FileSites.owner(it), Expression.color(color(it))) }.toTypedArray())
                fill.setProperties(PropertyFactory.fillColor(colors))
                line.setProperties(PropertyFactory.lineColor(colors))
                val whose = Expression.`in`(Expression.get("c"), Expression.literal(left.toTypedArray<Any>()))
                fill.setFilter(whose)
                line.setFilter(Expression.all(whose, Expression.not(Expression.has("s"))))
            }
            if (petalsOn && left.isNotEmpty() && set.key == fileSites?.all?.key) {
                fill.setProperties(PropertyFactory.fillOpacity(byZoom(13.0 to far * 0.6f, 15.0 to far, 17.0 to near)))
                line.setProperties(PropertyFactory.lineOpacity(byZoom(13.0 to edgeFar, 15.5 to edgeNear)))
            } else {
                fill.setProperties(PropertyFactory.fillOpacity(0f))
                line.setProperties(PropertyFactory.lineOpacity(0f))
            }
        }
        for (turn in 0..1) fadeSectors(style, turn, fade)
    }

    /** Takes away the petals that are not [fileSites]' any more. */
    private fun removeLastPetals(style: Style) {
        val (stay, go) = petals.partition { it.key == fileSites?.all?.key }
        for (set in go) {
            for (each in set.layers) {
                style.removeLayer(each.fill)
                style.removeLayer(each.line)
            }
            style.removeSource(set.source)
        }
        petals = stay
    }

    /** The lit sectors, and which of their two sets of layers has them: the other fades with the last ones. */
    private var modemSectorsJson = EMPTY
    private var sectorsTurn = 0

    /** The sectors the phone is on ([Sectors.lit]), lit over the petals; EMPTY clears them. */
    fun setModemSectors(geoJson: String) {
        if (modemSectorsJson == geoJson) return
        modemSectorsJson = geoJson
        sectorsTurn = 1 - sectorsTurn
        val loaded = style ?: return
        (loaded.getSource(SOURCE_SECTORS + sectorsTurn) as? GeoJsonSource)?.setGeoJson(geoJson)
        for (turn in 0..1) fadeSectors(loaded, turn, fade = true)
    }

    private fun fadeSectors(style: Style, turn: Int, fade: Boolean) {
        val fading = TransitionOptions(if (fade) PETALS_FADE_MS else 0, 0)
        val opacity = if (petalsOn && turn == sectorsTurn) 1f else 0f
        (style.getLayer(LAYER_SECTORS + turn) as? FillLayer)?.run {
            fillOpacityTransition = fading
            setProperties(PropertyFactory.fillOpacity(opacity))
        }
        (style.getLayer(LAYER_SECTORS_EDGE + turn) as? LineLayer)?.run {
            lineOpacityTransition = fading
            setProperties(PropertyFactory.lineOpacity(opacity))
        }
        (style.getLayer(LAYER_SECTORS_TEXT + turn) as? SymbolLayer)?.run {
            textOpacityTransition = fading
            iconOpacityTransition = fading
            setProperties(PropertyFactory.textOpacity(opacity), PropertyFactory.iconOpacity(opacity))
        }
    }

    /** The lit sectors, at the bottom, and all petals under them. */
    private fun addSectors(style: Style) {
        for (turn in 0..1) {
            val source = SOURCE_SECTORS + turn
            style.addSource(GeoJsonSource(source, if (turn == sectorsTurn) modemSectorsJson else EMPTY))
            style.addLayer(
                FillLayer(LAYER_SECTORS + turn, source).withProperties(PropertyFactory.fillColor(Expression.toColor(Expression.get("f"))))
                    .also { it.setFilter(Expression.has("f")); it.minZoom = SECTORS_FROM },
            )
            style.addLayer(
                LineLayer(LAYER_SECTORS_EDGE + turn, source).withProperties(
                    PropertyFactory.lineColor(Expression.toColor(Expression.get("c"))),
                    PropertyFactory.lineWidth(Expression.get("w")),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                ).also { it.setFilter(Expression.has("f")); it.minZoom = SECTORS_FROM },
            )
        }
        petals = emptyList()
        addPetals(style)
        paintPetals(style, fade = false)
    }

    /** The lit sectors' azimuths, over the lines; the sites' names keep off them. */
    private fun addSectorTexts(style: Style) {
        TrackLabelLayers.addPlate(style, NAME_PLATE, dark, density)
        for (turn in 0..1) {
            style.addLayer(
                SymbolLayer(LAYER_SECTORS_TEXT + turn, SOURCE_SECTORS + turn).withProperties(
                    PropertyFactory.textField(Expression.get("t")),
                    PropertyFactory.textFont(arrayOf(MapGlyphs.NAME)),
                    PropertyFactory.textSize(11f),
                    PropertyFactory.textColor(TrackLabelLayers.ink(dark)),
                    PropertyFactory.textAnchor(Expression.get("an")),
                    PropertyFactory.textAllowOverlap(true),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconImage(NAME_PLATE),
                    PropertyFactory.iconTextFit(Property.ICON_TEXT_FIT_BOTH),
                    PropertyFactory.iconTextFitPadding(arrayOf(0.5f, 5f, 0.5f, 5f)),
                    PropertyFactory.symbolSortKey(Expression.product(Expression.literal(-1), Expression.get("k"))),
                ).also { it.setFilter(Expression.has("t")); it.minZoom = SECTORS_FROM + 1 },
            )
            fadeSectors(style, turn, fade = false)
        }
    }

    /** Called with each frame that has all its tiles. */
    private var onDrawnFully: (() -> Unit)? = null

    private fun fadeFileMarks(style: Style, turn: Int, opacity: Float) {
        val marks = style.getLayer(LAYER_FILE_SITES + turn) as? SymbolLayer ?: return
        marks.iconOpacityTransition = TransitionOptions(FILE_FADE_MS, 0)
        marks.setProperties(PropertyFactory.iconOpacity(opacity))
    }

    private fun removeFileMarks(style: Style, turn: Int) {
        style.removeLayer(LAYER_FILE_SITES + turn)
        style.removeSource(SOURCE_FILE_SITES + turn)
    }

    /** The circle a site may stand in: the selected one's, or one's that is being put in its place; null for none. */
    internal fun showReach(circle: SiteReach.Circle?) = fileReach.show(style, circle)

    /** The selected file site's mast, drawn larger; null clears it. */
    fun setFileSelected(site: FileSite?) {
        fileSelected = site
        showReach(site?.mast?.takeIf { it.approximate }?.let { SiteReach.Circle(it.lat, it.lon, it.accuracyM.toDouble(), it.network.look.hex) })
        val mast = site?.mast
        val json = if (mast == null) EMPTY else {
            val spot = fileSites?.spot(mast)
            "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[${spot?.lon ?: mast.lon},${spot?.lat ?: mast.lat}]}," +
                "\"properties\":{\"i\":\"${FileSites.image(mast.network, mast.hollow, mast.approximate, selected = true)}\",\"o\":${spot?.inRow ?: 0}}}]}"
        }
        if (json == fileSelectedJson) return
        fileSelectedJson = json
        val loaded = style ?: return
        addSelectedMark(loaded)
        (loaded.getSource(SOURCE_FILE_SELECTED) as? GeoJsonSource)?.setGeoJson(json)
    }

    /** Draws the marks of the files' networks anew, as their looks are now. */
    fun redrawFileMarks() {
        val loaded = style ?: return
        addFileMarks(loaded)
        addSelectedMark(loaded)
        paintPetals(loaded, fade = true)
    }

    private fun addSelectedMark(style: Style) {
        val mast = fileSelected?.mast ?: return
        style.addImage(FileSites.image(mast.network, mast.hollow, mast.approximate, selected = true), FileSites.draw(mast.network.look, mast.hollow, mast.approximate, selected = true, density))
    }

    private fun addFileMarks(style: Style) {
        for ((image, mark) in fileSites?.marks.orEmpty()) {
            style.addImage(image, FileSites.draw(mark.network.look, mark.hollow, mark.pale, selected = false, density))
        }
    }

    private fun addFileSites(style: Style) {
        addSelectedMark(style)
        style.addSource(GeoJsonSource(SOURCE_FILE_SELECTED, fileSelectedJson))
        style.addLayer(
            SymbolLayer(LAYER_FILE_SELECTED, SOURCE_FILE_SELECTED).withProperties(
                PropertyFactory.iconImage(Expression.get("i")),
                PropertyFactory.iconOffset(FILE_MARK_ASIDE),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
            ),
        )
        fileTurnShown = fileTurn
        fileShown = fileSites
        addFileMarksLayer(style, shown = true)
        addFileNames(style)
        fileReach.add(style, above = LAYER_SECTORS + 0)
    }

    /** The files' sites, under the selected one; unless [shown], for [fadeFileMarks] to bring in. */
    private fun addFileMarksLayer(style: Style, shown: Boolean) {
        val sites = fileSites ?: return
        addFileMarks(style)
        val tiles = TileSet("2.2.0", FileSiteTiles.template(sites)).apply {
            setMinZoom(0f)
            setMaxZoom(FileSiteLayer.MAX_ZOOM.toFloat())
        }
        // Volatile: made anew as fast as read, so the map's disk cache does not keep them.
        val source = SOURCE_FILE_SITES + fileTurn
        style.addSource(VectorSource(source, tiles).apply { setVolatile(true) })
        style.addLayerBelow(
            SymbolLayer(LAYER_FILE_SITES + fileTurn, source).withSourceLayer(FileSiteLayer.NAME).withProperties(
                PropertyFactory.iconImage(Expression.get("i")),
                PropertyFactory.iconOpacity(if (shown) 1f else 0f),
                PropertyFactory.iconOffset(FILE_MARK_ASIDE),
                // Smaller far out, so a nationwide file doesn't carpet the map.
                PropertyFactory.iconSize(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(5, 0.3f), Expression.stop(9, 0.55f), Expression.stop(13, 1f))),
                PropertyFactory.iconAllowOverlap(true),
                // Where names are shown, they keep off the marks: up to the image's edge, not the 2 dp past it by default.
                PropertyFactory.iconPadding(0f),
                PropertyFactory.iconIgnorePlacement(Expression.step(Expression.zoom(), Expression.literal(true), Expression.stop(FileSiteLayer.NAMES_FROM, Expression.literal(false)))),
            ),
            LAYER_FILE_SELECTED,
        )
    }

    /** The sites' names, under their marks, in place of those there. */
    private fun addFileNames(style: Style) {
        style.removeLayer(LAYER_FILE_NAMES)
        style.removeSource(SOURCE_FILE_NAMES)
        val sites = fileSites
        fileNamed = sites?.all
        if (sites == null) return
        val tiles = TileSet("2.2.0", FileSiteTiles.namesTemplate(sites.all)).apply {
            setMinZoom(FileSiteLayer.NAMES_FROM.toFloat())
            setMaxZoom(FileSiteLayer.MAX_ZOOM.toFloat())
        }
        style.addSource(VectorSource(SOURCE_FILE_NAMES, tiles).apply { setVolatile(true) })
        TrackLabelLayers.addPlate(style, NAME_PLATE, dark, density)
        // A name goes below its mark, else above or beside it (at a row's end beside it first); without room for it clear
        // of all marks and labels, nowhere.
        style.addLayerBelow(
            SymbolLayer(LAYER_FILE_NAMES, SOURCE_FILE_NAMES).withSourceLayer(FileSiteLayer.NAME).withProperties(
                PropertyFactory.textField(
                    Expression.step(
                        Expression.zoom(), fileName(Expression.get("n"), Expression.get("m")),
                        Expression.stop(
                            FileSiteLayer.WHOLE_NAMES_FROM,
                            fileName(Expression.coalesce(Expression.get("l"), Expression.get("n")), Expression.coalesce(Expression.get("w"), Expression.get("m"))),
                        ),
                    ),
                ),
                PropertyFactory.textFont(arrayOf(MapGlyphs.NAME)),
                PropertyFactory.textSize(NAME_SIZE),
                PropertyFactory.textLineHeight(1.15f),
                PropertyFactory.textVariableAnchorOffset(FILE_NAME_PLACES),
                // Fewer names the farther out, or they would cover the map. A name stands off its mark by this as well.
                PropertyFactory.textPadding(Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(13, 4f), Expression.stop(16, 1f))),
                PropertyFactory.iconPadding(0f),
                // SiteLabels breaks the lines itself.
                PropertyFactory.textMaxWidth(60f),
                PropertyFactory.iconImage(NAME_PLATE),
                PropertyFactory.iconTextFit(Property.ICON_TEXT_FIT_BOTH),
                PropertyFactory.iconTextFitPadding(arrayOf(1.5f, 7f, 1.5f, 7f)),
                PropertyFactory.symbolSortKey(Expression.get("p")),
            ).also { it.minZoom = FileSiteLayer.NAMES_FROM.toFloat() },
            // The marks going, if they still are, lie under those that came.
            (LAYER_FILE_SITES + (1 - fileTurn)).takeIf { style.getLayer(it) != null } ?: (LAYER_FILE_SITES + fileTurn),
        )
        leaveHiddenNames(style)
    }

    /**
     * A mast's name: its [first] site's, and the [rest] below it, smaller and fainter; each with its colour, as in
     * [TrackLabelLayers.ink].
     */
    private fun fileName(first: Expression, rest: Expression): Expression = Expression.format(
        Expression.formatEntry(first, Expression.FormatOption.formatTextColor(TrackLabelLayers.ink(dark))),
        Expression.formatEntry(
            Expression.switchCase(Expression.eq(rest, Expression.literal("")), Expression.literal(""), Expression.concat(Expression.literal("\n"), rest)),
            Expression.FormatOption.formatTextFont(arrayOf(MapGlyphs.PLAIN)),
            Expression.FormatOption.formatFontScale(0.9),
            Expression.FormatOption.formatTextColor(if (dark) 0xFFA3ABB3.toInt() else 0xFF59626B.toInt()),
        ),
    )

    /** Leaves the names of the networks off the map out of those there. */
    private fun leaveHiddenNames(style: Style) {
        val sites = fileSites ?: return
        val shown = sites.marks.values.map { FileSites.owner(it.network) }.toSet()
        (style.getLayer(LAYER_FILE_NAMES) as? SymbolLayer)?.setFilter(Expression.`in`(Expression.get("c"), Expression.literal(shown.toTypedArray<Any>())))
    }

    // ───────────────────────────── The modem track ─────────────────────────────

    private var modemHandovers = true
    private var modemTrackJson = EMPTY
    private var modemTrackPoints = TrackPoints.NONE
    private var modemMarksJson = EMPTY

    /** A track dot tapped, with its time. */
    var onModemTrackClick: ((at: Long) -> Unit)? = null

    /** Where the dot of the last [onModemTrackClick] is. */
    var trackDotTapped: com.efira.app.modem.LatLon? = null
        private set
    /** A map tap that hit neither a track dot nor a file site. */
    var onModemMapClick: (() -> Unit)? = null
    private var modemServedJson = EMPTY

    fun setModemHandovers(shown: Boolean) {
        if (modemHandovers == shown) return
        modemHandovers = shown
        style?.let(::applyModemHandovers)
    }

    private fun applyModemHandovers(style: Style) {
        val visibility = PropertyFactory.visibility(if (modemHandovers) Property.VISIBLE else Property.NONE)
        for (id in listOf(LAYER_MODEM_MARKS_AHEAD, LAYER_MODEM_MARKS_EDGE, LAYER_MODEM_MARKS, LAYER_MODEM_MARKS2_EDGE, LAYER_MODEM_MARKS2)) style.getLayer(id)?.setProperties(visibility)
    }

    /** The modem track (ModemTrack): dots coloured by `c`, handovers, and [points] with each dot's time for taps. */
    fun setModemTrack(dots: String, marks: String, points: TrackPoints = TrackPoints.NONE) {
        modemTrackPoints = points
        if (dots != modemTrackJson) {
            modemTrackJson = dots
            (style?.getSource(SOURCE_MODEM_TRACK) as? GeoJsonSource)?.setGeoJson(dots)
        }
        if (marks != modemMarksJson) {
            modemMarksJson = marks
            (style?.getSource(SOURCE_MODEM_MARKS) as? GeoJsonSource)?.setGeoJson(marks)
        }
        cutModemTrack()
    }

    private var modemTrack2Json = EMPTY
    private var modemMarks2Json = EMPTY

    /** A second track (TrackPoints.aside offsets both); drawn whole, without taps. EMPTY clears it. */
    fun setModemTrack2(dots: String, marks: String) {
        if (dots != modemTrack2Json) {
            modemTrack2Json = dots
            (style?.getSource(SOURCE_MODEM_TRACK2) as? GeoJsonSource)?.setGeoJson(dots)
        }
        if (marks != modemMarks2Json) {
            modemMarks2Json = marks
            (style?.getSource(SOURCE_MODEM_MARKS2) as? GeoJsonSource)?.setGeoJson(marks)
        }
    }

    private var carMarksJson = EMPTY

    /** Marked places, a dot each over the track; EMPTY clears them. */
    fun setCarMarks(geoJson: String) {
        if (geoJson == carMarksJson) return
        carMarksJson = geoJson
        (style?.getSource(SOURCE_CAR_MARKS) as? GeoJsonSource)?.setGeoJson(geoJson)
    }

    private var modemMoment: Long? = null
    /** The track is in full colour up to this moment and muted after it; [NO_END] for all of it. */
    private var modemUntil = NO_END
    /** How many track dots that covers. */
    private var modemLeft = 0
    private var modemHeadJson = EMPTY

    /**
     * The past moment shown, or null: the track after it is muted, with its handovers and labels. Called every
     * scrubbing frame, so dots aren't re-sent: layer filters split features by their last dot's time, and the one
     * containing the moment gets its earlier dots redrawn from a small source.
     */
    fun setModemMoment(at: Long?) {
        if (at == modemMoment) return
        modemMoment = at
        cutModemTrack()
    }

    private fun cutModemTrack() {
        val moment = modemMoment
        val points = modemTrackPoints
        modemLeft = if (moment == null) points.size else points.upTo(moment)
        val until = if (moment == null || modemLeft == points.size) NO_END else moment
        val head = points.head(modemLeft)
        if (head != modemHeadJson) {
            modemHeadJson = head
            (style?.getSource(SOURCE_MODEM_HEAD) as? GeoJsonSource)?.setGeoJson(head)
        }
        if (until == modemUntil) return
        modemUntil = until
        style?.let {
            applyModemUntil(it)
            TrackLabelLayers.setUntil(it, modemLabelParts, until)
        }
    }

    private fun applyModemUntil(style: Style) {
        fun left(moment: String) = Expression.lte(Expression.get(moment), moment(modemUntil))
        fun ahead(moment: String) = Expression.gt(Expression.get(moment), moment(modemUntil))
        (style.getLayer(LAYER_MODEM_AHEAD) as? CircleLayer)?.setFilter(ahead("e"))
        (style.getLayer(LAYER_MODEM_TRACK) as? CircleLayer)?.setFilter(left("e"))
        (style.getLayer(LAYER_MODEM_MARKS_AHEAD) as? CircleLayer)?.setFilter(ahead("t"))
        for (id in listOf(LAYER_MODEM_MARKS_EDGE, LAYER_MODEM_MARKS)) (style.getLayer(id) as? CircleLayer)?.setFilter(left("t"))
    }

    /**
     * The grey that muted dots lean towards (ModemTrack.ahead): close to the base map's own, unlike no-data dots, which
     * are lighter on a dark map and darker on a light one.
     */
    private val modemAheadGrey: Int
        get() = when {
            styleId == MapStyleId.SATELLITE || styleId == MapStyleId.GOOGLE_SATELLITE -> 0xFF7B8083.toInt()
            dark -> 0xFF4C5256.toInt()
            else -> 0xFFAEB5B9.toInt()
        }

    /** ModemTrack.ahead of [color] as an expression, evaluated once per feature (up to 64 dots) at layout. */
    private fun modemAheadColor(color: Expression, grey: Int): Expression {
        val mix = ModemTrack.AHEAD_MIX
        val rgba = Expression.`var`("rgba")
        fun channel(index: Int, shift: Int) = Expression.sum(
            Expression.product(Expression.at(Expression.literal(index), rgba), Expression.literal(1 - mix)),
            Expression.literal(((grey shr shift) and 0xFF) * mix),
        )
        return Expression.let(Expression.literal("rgba"), Expression.toRgba(color), Expression.rgb(channel(0, 16), channel(1, 8), channel(2, 0)))
    }

    private var modemTrackOpacity = 1f

    /**
     * Track opacity (dots, handovers, site glow) while ModemMapPage cross-fades to another SIM's track. The dots
     * take a plain number, so their thousands are not laid out again each frame; the few glows take an expression.
     */
    fun setModemTrackOpacity(value: Float) {
        if (value == modemTrackOpacity) return
        modemTrackOpacity = value
        style?.let(::applyModemTrackOpacity)
    }

    private fun applyModemTrackOpacity(style: Style) {
        val shown = modemTrackOpacity
        for (id in listOf(LAYER_MODEM_AHEAD, LAYER_MODEM_TRACK, LAYER_MODEM_HEAD, LAYER_MODEM_TRACK2)) style.getLayer(id)?.setProperties(PropertyFactory.circleOpacity(shown))
        style.getLayer(LAYER_MODEM_MARKS_AHEAD)?.setProperties(PropertyFactory.circleStrokeOpacity(shown))
        for (id in listOf(LAYER_MODEM_MARKS_EDGE, LAYER_MODEM_MARKS2_EDGE)) style.getLayer(id)?.setProperties(PropertyFactory.circleStrokeOpacity(0.55f * shown))
        for (id in listOf(LAYER_MODEM_MARKS, LAYER_MODEM_MARKS2)) style.getLayer(id)?.setProperties(PropertyFactory.circleStrokeOpacity(shown))
        style.getLayer(LAYER_MODEM_SERVED)?.setProperties(PropertyFactory.circleOpacity(modemServedOpacity(shown)))
        TrackLabelLayers.setOpacity(style, shown)
    }

    /** Site glow opacity: brighter under the site serving at the moment shown, scaled by [shown]. */
    private fun modemServedOpacity(shown: Float): Expression {
        val glow = Expression.match(Expression.get("n"), Expression.literal(0.55f), Expression.stop(1, 0.8f))
        return if (shown >= 1f) glow else Expression.product(glow, Expression.literal(shown))
    }

    /** File sites the track's serving cells were on: `c` the colour, `n` 1 for the one serving at the moment shown. */
    fun setModemServed(geoJson: String) {
        if (geoJson == modemServedJson) return
        modemServedJson = geoJson
        (style?.getSource(SOURCE_MODEM_SERVED) as? GeoJsonSource)?.setGeoJson(geoJson)
    }

    // ───────────────────────────── Track labels ─────────────────────────────

    private var modemLabelsJson = EMPTY
    private var modemCellLabelsJson = EMPTY
    private var modemLabelParts = TrackLabelLayers.Parts()

    /** Value labels along the track (TrackLabels.geoJson); EMPTY while they are off. */
    fun setModemLabels(geoJson: String) {
        if (geoJson == modemLabelsJson) return
        modemLabelsJson = geoJson
        style?.let { TrackLabelLayers.setGeoJson(it, geoJson) }
    }

    /** Cell names at the middle of their stretches (TrackLabels.cellsJson); EMPTY while off. */
    fun setModemCellLabels(geoJson: String) {
        if (geoJson == modemCellLabelsJson) return
        modemCellLabelsJson = geoJson
        style?.let { TrackLabelLayers.setCellsJson(it, geoJson) }
    }

    fun setModemLabelParts(parts: TrackLabelLayers.Parts) {
        if (parts == modemLabelParts) return
        modemLabelParts = parts
        style?.let { TrackLabelLayers.apply(it, parts, modemUntil) }
    }

    private var modemLabelFade = false

    /** Labels fade in as they are placed: for an opened log, not while recording (TrackLabelLayers.setFade). */
    fun setModemLabelFade(on: Boolean) {
        if (on == modemLabelFade) return
        modemLabelFade = on
        style?.let { TrackLabelLayers.setFade(it, on) }
    }

    /** Track layers, bottom up: the served sites' glow, then the dots (muted ones under the rest). */
    private fun addModemTrack(style: Style) {
        style.addSource(GeoJsonSource(SOURCE_MODEM_SERVED, modemServedJson))
        style.addSource(GeoJsonSource(SOURCE_MODEM_TRACK, modemTrackJson))
        style.addSource(GeoJsonSource(SOURCE_MODEM_HEAD, modemHeadJson))
        style.addSource(GeoJsonSource(SOURCE_MODEM_MARKS, modemMarksJson))
        val now = Expression.get("n")
        style.addLayer(
            CircleLayer(LAYER_MODEM_SERVED, SOURCE_MODEM_SERVED).withProperties(
                PropertyFactory.circleRadius(Expression.match(now, Expression.literal(20f), Expression.stop(1, 27f))),
                PropertyFactory.circleColor(Expression.toColor(Expression.get("c"))),
                PropertyFactory.circleOpacity(modemServedOpacity(modemTrackOpacity)),
                PropertyFactory.circleBlur(0.65f),
            ),
        )
        // No rim on dots: zoomed out they overlap, and dark rims would turn the track into a black line.
        val radius = { grow: Float ->
            Expression.interpolate(Expression.linear(), Expression.zoom(), Expression.stop(10, 3f + grow), Expression.stop(15, 4.5f + grow), Expression.stop(18, 6.5f + grow))
        }
        // The muted part, after the moment shown.
        val aheadGrey = modemAheadGrey
        style.addLayer(
            CircleLayer(LAYER_MODEM_AHEAD, SOURCE_MODEM_TRACK).withProperties(
                PropertyFactory.circleRadius(radius(-1f)),
                PropertyFactory.circleColor(modemAheadColor(Expression.toColor(Expression.get("c")), aheadGrey)),
                PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
            ),
        )
        style.addLayer(
            CircleLayer(LAYER_MODEM_MARKS_AHEAD, SOURCE_MODEM_MARKS).withProperties(
                PropertyFactory.circleRadius(radius(0.5f)),
                PropertyFactory.circleOpacity(0f),
                PropertyFactory.circleStrokeColor(ModemTrack.ahead(0xFFFFFFFF.toInt(), aheadGrey)),
                PropertyFactory.circleStrokeWidth(1.5f),
                PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
            ),
        )
        for ((id, source) in listOf(LAYER_MODEM_TRACK to SOURCE_MODEM_TRACK, LAYER_MODEM_HEAD to SOURCE_MODEM_HEAD)) style.addLayer(
            CircleLayer(id, source).withProperties(
                PropertyFactory.circleRadius(radius(0f)),
                PropertyFactory.circleColor(Expression.toColor(Expression.get("c"))),
                PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
            ),
        )
        style.addLayer(
            CircleLayer(LAYER_MODEM_MARKS_EDGE, SOURCE_MODEM_MARKS).withProperties(
                PropertyFactory.circleRadius(radius(1f)),
                PropertyFactory.circleOpacity(0f),
                PropertyFactory.circleStrokeColor("#0B0F12"),
                PropertyFactory.circleStrokeWidth(3.5f),
                PropertyFactory.circleStrokeOpacity(0.55f),
                PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
            ),
        )
        style.addLayer(
            CircleLayer(LAYER_MODEM_MARKS, SOURCE_MODEM_MARKS).withProperties(
                PropertyFactory.circleRadius(radius(1.5f)),
                PropertyFactory.circleOpacity(0f),
                PropertyFactory.circleStrokeColor("#FFFFFF"),
                PropertyFactory.circleStrokeWidth(2f),
                PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
            ),
        )
        style.addSource(GeoJsonSource(SOURCE_MODEM_TRACK2, modemTrack2Json))
        style.addSource(GeoJsonSource(SOURCE_MODEM_MARKS2, modemMarks2Json))
        style.addSource(GeoJsonSource(SOURCE_CAR_MARKS, carMarksJson))
        style.addLayer(
            CircleLayer(LAYER_MODEM_TRACK2, SOURCE_MODEM_TRACK2).withProperties(
                PropertyFactory.circleRadius(radius(0f)),
                PropertyFactory.circleColor(Expression.toColor(Expression.get("c"))),
                PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
            ),
        )
        style.addLayer(
            CircleLayer(LAYER_MODEM_MARKS2_EDGE, SOURCE_MODEM_MARKS2).withProperties(
                PropertyFactory.circleRadius(radius(1f)),
                PropertyFactory.circleOpacity(0f),
                PropertyFactory.circleStrokeColor("#0B0F12"),
                PropertyFactory.circleStrokeWidth(3.5f),
                PropertyFactory.circleStrokeOpacity(0.55f),
                PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
            ),
        )
        style.addLayer(
            CircleLayer(LAYER_MODEM_MARKS2, SOURCE_MODEM_MARKS2).withProperties(
                PropertyFactory.circleRadius(radius(1.5f)),
                PropertyFactory.circleOpacity(0f),
                PropertyFactory.circleStrokeColor("#FFFFFF"),
                PropertyFactory.circleStrokeWidth(2f),
                PropertyFactory.circlePitchAlignment(Property.CIRCLE_PITCH_ALIGNMENT_MAP),
            ),
        )
        style.addLayer(
            CircleLayer(LAYER_CAR_MARKS, SOURCE_CAR_MARKS).withProperties(
                PropertyFactory.circleRadius(7f),
                PropertyFactory.circleColor(MyPlaceColor.toArgb()),
                PropertyFactory.circleStrokeColor("#FFFFFF"),
                PropertyFactory.circleStrokeWidth(2.5f),
            ),
        )
        // A new style gets the current state: handover visibility, the moment shown, and any SIM-switch fade under way.
        applyModemHandovers(style)
        applyModemUntil(style)
        if (modemTrackOpacity < 1f) applyModemTrackOpacity(style)
    }

    /**
     * The track dot nearest [screen] within [MODEM_TRACK_REACH] dp: index and squared px distance; of overlapping dots,
     * the one on top. Only dots in the reach's box are projected (a long track has tens of thousands).
     */
    private fun nearestTrackDot(current: MapLibreMap, screen: PointF): Pair<Int, Float>? {
        val points = modemTrackPoints
        if (points.size == 0) return null
        val reach = MODEM_TRACK_REACH * view.resources.displayMetrics.density
        val corners = listOf(-reach to -reach, reach to -reach, -reach to reach, reach to reach)
            .map { (dx, dy) -> current.projection.fromScreenLocation(PointF(screen.x + dx, screen.y + dy)) }
        val south = corners.minOf { it.latitude }
        val north = corners.maxOf { it.latitude }
        val west = corners.minOf { it.longitude }
        val east = corners.maxOf { it.longitude }
        var best = -1
        var bestAway = reach * reach
        for (index in 0 until points.size) {
            val lat = points.lat[index]
            val lon = points.lon[index]
            if (lat < south || lat > north || lon < west || lon > east) continue
            val at = current.projection.toScreenLocation(LatLng(lat, lon))
            val away = (at.x - screen.x) * (at.x - screen.x) + (at.y - screen.y) * (at.y - screen.y)
            if (away < bestAway || (away == bestAway && (best < 0 || index < modemLeft || best >= modemLeft))) {
                best = index
                bestAway = away
            }
        }
        return if (best < 0) null else best to bestAway
    }

    // ───────────────────────────── Log marks ─────────────────────────────

    private val markFlag by lazy { MarkFlagImage(context) }
    private var markFlagsJson = EMPTY
    private var markFlagColor: Int? = null

    /** A mark's flag tapped, with the mark's moment. */
    var onMarkFlagClick: ((at: Long) -> Unit)? = null

    /** Flags of a log's marks: `t` the mark's moment, `a` opacity, `s` size. EMPTY clears them. */
    fun setMarkFlags(geoJson: String) {
        if (geoJson == markFlagsJson) return
        markFlagsJson = geoJson
        (style?.getSource(SOURCE_MARK_FLAGS) as? GeoJsonSource)?.setGeoJson(geoJson)
    }

    /** The flags' colour, ARGB; they are drawn once it is set. */
    fun setMarkFlagColor(color: Int) {
        if (color == markFlagColor) return
        markFlagColor = color
        style?.addImage(IMAGE_MARK_FLAG, markFlag.bitmap(color))
    }

    /** Over the track and its labels at every zoom, without pushing labels aside. */
    private fun addMarkFlags(style: Style) {
        markFlagColor?.let { style.addImage(IMAGE_MARK_FLAG, markFlag.bitmap(it)) }
        style.addSource(GeoJsonSource(SOURCE_MARK_FLAGS, markFlagsJson))
        style.addLayer(
            SymbolLayer(LAYER_MARK_FLAGS, SOURCE_MARK_FLAGS).withProperties(
                PropertyFactory.iconImage(IMAGE_MARK_FLAG),
                PropertyFactory.iconAnchor(Property.ICON_ANCHOR_TOP_LEFT),
                PropertyFactory.iconOffset(markFlag.offset),
                PropertyFactory.iconSize(Expression.get("s")),
                PropertyFactory.iconOpacity(Expression.get("a")),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
            ),
        )
    }

    // ───────────────────────────── Lines to sites ─────────────────────────────

    private var modemLinksJson = EMPTY

    /**
     * Lines from the phone to the file sites of its cells (ModemLinks): `c` the network's colour, `k` 0 for the serving
     * cell, 1 for an aggregated carrier, 2 for a neighbour.
     */
    fun setModemLinks(geoJson: String) {
        if (modemLinksJson == geoJson) return
        modemLinksJson = geoJson
        (style?.getSource(SOURCE_MODEM_LINKS) as? GeoJsonSource)?.setGeoJson(geoJson)
    }

    /** The serving cell's line gets a white edge so it reads on any base map. */
    private fun addModemLinks(style: Style) {
        style.addSource(GeoJsonSource(SOURCE_MODEM_LINKS, modemLinksJson))
        val kind = Expression.get("k")
        val color = Expression.toColor(Expression.get("c"))
        val held = Expression.lt(kind, Expression.literal(2))
        style.addLayer(
            LineLayer(LAYER_MODEM_EDGE, SOURCE_MODEM_LINKS).withProperties(
                PropertyFactory.lineColor(android.graphics.Color.WHITE),
                PropertyFactory.lineWidth(Expression.match(kind, Expression.literal(5.5f), Expression.stop(1, 4f))),
                PropertyFactory.lineOpacity(0.85f),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            ).also { it.setFilter(held) },
        )
        style.addLayer(
            LineLayer(LAYER_MODEM_HELD, SOURCE_MODEM_LINKS).withProperties(
                PropertyFactory.lineColor(color),
                PropertyFactory.lineWidth(Expression.match(kind, Expression.literal(3f), Expression.stop(1, 2f))),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            ).also { it.setFilter(held) },
        )
        style.addLayer(
            LineLayer(LAYER_MODEM_HEARD, SOURCE_MODEM_LINKS).withProperties(
                PropertyFactory.lineColor(color),
                PropertyFactory.lineWidth(1.4f),
                PropertyFactory.lineOpacity(0.6f),
                PropertyFactory.lineDasharray(arrayOf(2f, 2.5f)),
            ).also { it.setFilter(Expression.eq(kind, Expression.literal(2))) },
        )
    }

    // ───────────────────────────── Style and layers ─────────────────────────────

    private fun loadStyle() {
        val current = map ?: return
        style = null
        current.setStyle(MapStyles.builder(styleId, dark, satelliteLabels)) { loaded ->
            style = loaded
            refreshCredits()
            addLayers(loaded)
            frame()
        }
    }

    /** Layers bottom up: petals, the track (glow, handovers), lines to sites, file sites, track labels, marks, the phone's dot. */
    private fun addLayers(style: Style) {
        addSectors(style)
        addModemTrack(style)
        addModemLinks(style)
        addFileSites(style)
        addSectorTexts(style)
        TrackLabelLayers.add(style, modemLabelsJson, modemCellLabelsJson, dark, density, modemLabelParts, modemUntil, modemTrackOpacity, modemLabelFade)
        addMarkFlags(style)
        addMarkers(style)
    }

    private fun handleClick(position: LatLng): Boolean {
        val current = map ?: return false
        onPlaceClick?.let { onPlace ->
            onPlace(position.latitude, position.longitude)
            return true
        }
        val screen = current.projection.toScreenLocation(position)
        val reach = 22f * view.resources.displayMetrics.density
        val box = RectF(screen.x - reach, screen.y - reach, screen.x + reach, screen.y + reach)
        fun away(feature: org.maplibre.geojson.Feature?, aside: Float = 0f): Float {
            val point = feature?.geometry() as? org.maplibre.geojson.Point ?: return Float.MAX_VALUE
            val at = current.projection.toScreenLocation(LatLng(point.latitude(), point.longitude()))
            return (at.x + aside - screen.x) * (at.x + aside - screen.x) + (at.y - screen.y) * (at.y - screen.y)
        }
        // A flag over the track wins; one fading out takes no taps.
        val onMark = onMarkFlagClick
        if (onMark != null) {
            val near = MARK_FLAG_REACH * view.resources.displayMetrics.density
            val flag = current.queryRenderedFeatures(RectF(screen.x - near, screen.y - near, screen.x + near, screen.y + near), LAYER_MARK_FLAGS)
                .filter { (it.getNumberProperty("a")?.toFloat() ?: 0f) >= 0.5f }
                .minByOrNull { away(it) }
            val at = flag?.getNumberProperty("t")?.toLong()
            if (at != null) {
                onMark(at)
                return true
            }
        }
        // A mark in a row is aside of its place, in full only where marks have their full size.
        val step = if (current.cameraPosition.zoom < FileSiteLayer.NAMES_FROM) 0f else MARK_HALF * view.resources.displayMetrics.density
        fun awayFile(feature: org.maplibre.geojson.Feature?): Float = away(feature, step * FileSiteLayer.InRow.ofCode(feature?.getNumberProperty("o")?.toInt() ?: 0).shift)
        val file = current.queryRenderedFeatures(box, LAYER_FILE_SITES + fileTurn).minByOrNull { awayFile(it) }
        // A track dot nearer than any file site wins.
        val onTrack = onModemTrackClick
        val track = if (onTrack != null) nearestTrackDot(current, screen) else null
        if (track != null && onTrack != null && track.second < awayFile(file)) {
            trackDotTapped = com.efira.app.modem.LatLon(modemTrackPoints.lat[track.first], modemTrackPoints.lon[track.first])
            onTrack(modemTrackPoints.at[track.first])
            return true
        }
        val onFile = onFileSiteClick
        if (file != null && onFile != null) {
            val fileIndex = file.getNumberProperty("f")?.toInt()
            val siteIndex = file.getNumberProperty("s")?.toInt()
            if (fileIndex != null && siteIndex != null) {
                onFile(fileIndex, siteIndex)
                return true
            }
        }
        onModemMapClick?.invoke()
        return true
    }

    // ───────────────────────────── Lifecycle ─────────────────────────────

    private var screenStarted = false
    private var covered = false
    private var drawing = false

    fun start() {
        screenStarted = true
        // Cap at the display's refresh rate: MapLibre's texture renderer otherwise draws as fast as asked, far past it.
        view.display?.supportedModes?.maxOfOrNull { it.refreshRate }?.let { view.setMaximumFps(kotlin.math.ceil(it).toInt()) }
        syncDrawing()
    }
    fun resume() = view.onResume()
    fun pause() = view.onPause()
    fun stop() {
        screenStarted = false
        syncDrawing()
    }

    /**
     * An opaque page covers the map: stop drawing until it leaves. Otherwise the halo alone redraws the map every
     * frame, and each map frame redraws the page over it.
     */
    fun setCovered(value: Boolean) {
        if (covered == value) return
        covered = value
        syncDrawing()
        markersVersion.intValue++
        if (!value) startMarkers()
    }

    private var background = false

    /** The map is visible behind a sheet: it still redraws on content changes, but nothing animates (the halo). */
    fun setBackground(value: Boolean) {
        if (background == value) return
        background = value
        val choreographer = android.view.Choreographer.getInstance()
        choreographer.removeFrameCallback(markersFrame)
        markersRunning = false
        // One more pass: stops the halo and settles the dot (background) or restarts the halo (foreground).
        startMarkers()
    }

    private fun syncDrawing() {
        val draw = screenStarted && !covered
        if (draw == drawing) return
        drawing = draw
        if (draw) view.onStart() else view.onStop()
        if (draw) for (listener in drawnListeners.toList()) listener()
    }

    /** Whether the map is drawn: the app is on screen and nothing covers the map. */
    val drawn: Boolean get() = drawing
    private val drawnListeners = LinkedHashSet<() -> Unit>()

    /** [listener] runs each time the map begins to be [drawn] again. */
    fun addDrawnListener(listener: () -> Unit) {
        drawnListeners += listener
    }

    fun removeDrawnListener(listener: () -> Unit) {
        drawnListeners -= listener
    }

    /** Stops the dot's frame loop and drops the style before destroying: a later frame on its style would crash. */
    fun destroy() {
        android.view.Choreographer.getInstance().removeFrameCallback(markersFrame)
        markersRunning = false
        style = null
        view.onDestroy()
    }

    companion object {
        /**
         * MapLibre's ambient tile cache is 50 MB by default: only a few cities of the 512 px base map. 256 MB keeps a
         * good part of a country; MapLibre evicts the oldest tiles past it. Set once per process.
         */
        private var ambientCacheSet = false
        private const val AMBIENT_CACHE_BYTES = 256L * 1024 * 1024

        fun ambientCacheSized(context: android.content.Context) {
            if (ambientCacheSet) return
            ambientCacheSet = true
            org.maplibre.android.offline.OfflineManager.getInstance(context.applicationContext).setMaximumAmbientCacheSize(
                AMBIENT_CACHE_BYTES,
                object : org.maplibre.android.offline.OfflineManager.FileSourceCallback {
                    override fun onSuccess() {}
                    override fun onError(message: String) {}
                },
            )
        }
        private const val SOURCE_MARKERS = "place-markers"
        private const val LAYER_MARKER_DOT = "place-markers-dot"
        /** The dot's move to a new fix (setMyLocation) and the camera's after it (follow), ms; the quick one is for a picked moment. */
        const val MOVE_MS = 600
        const val QUICK_MOVE_MS = 120
        /** The smallest on-screen step (dp) the dot glides over. */
        private const val MIN_GLIDE_DP = 3f
        /** See [far]. */
        private const val FOLLOW_PAN_SCREENS = 2f
        private const val SOURCE_MODEM_LINKS = "modem-links"
        private const val LAYER_MODEM_EDGE = "modem-links-edge"
        private const val LAYER_MODEM_HELD = "modem-links-held"
        private const val LAYER_MODEM_HEARD = "modem-links-heard"
        // The marks' own, each with its turn after it ([fileTurn]).
        private const val SOURCE_FILE_SITES = "file-sites-"
        private const val SOURCE_FILE_NAMES = "file-names"

        // Each with its set's number after it ([petals]).
        private const val SOURCE_FILE_PETALS = "file-petals-"
        private const val PETAL_LAYERS = 16
        private const val PETALS_FADE_MS = 200L
        private const val PETALS_UNSEEN = 0.001f

        // Each with its turn after it ([sectorsTurn]).
        private const val SOURCE_SECTORS = "modem-sectors-"
        private const val LAYER_SECTORS = "modem-sectors-fill-"
        private const val LAYER_SECTORS_EDGE = "modem-sectors-edge-"
        private const val LAYER_SECTORS_TEXT = "modem-sectors-text-"
        private const val SECTORS_FROM = 12f
        private const val SOURCE_FILE_SELECTED = "file-site-selected"
        private const val LAYER_FILE_SITES = "file-sites-marks-"
        private const val LAYER_FILE_NAMES = "file-sites-names"

        /** When new marks may be drawn at the soonest, how long they are waited for, and how long marks fade, ms. */
        private const val FILE_SOON_MS = 34L
        private const val FILE_LATE_MS = 700L
        private const val FILE_FADE_MS = 150L
        private const val NAME_PLATE = "file-name-plate"
        private const val NAME_SIZE = 11.5f

        /** Half the step of marks in a row, dp: their images are 17 wide, most shapes 13. */
        private const val MARK_HALF = 7f

        /** How far a mark stands aside of its mast, by `o` ([FileSiteLayer.InRow]). */
        private val FILE_MARK_ASIDE: Expression = Expression.match(
            Expression.get("o"), Expression.literal(arrayOf<Any>(0f, 0f)),
            *FileSiteLayer.InRow.ALL.map { Expression.stop(it.code, Expression.literal(arrayOf<Any>(it.shift * MARK_HALF, 0f))) }.toTypedArray(),
        )

        /** Where a name may go, the best place first, by its mark's `o`. */
        private val FILE_NAME_PLACES: Expression = Expression.match(
            Expression.get("o"), Expression.literal(namePlaces(FileSiteLayer.InRow.ofCode(0))),
            *FileSiteLayer.InRow.ALL.map { Expression.stop(it.code, Expression.literal(namePlaces(it))) }.toTypedArray(),
        )

        private fun namePlaces(place: FileSiteLayer.InRow): Array<Any> {
            val aside = place.shift * MARK_HALF / NAME_SIZE
            // In em. A line's top comes 0.29 em nearer than this; the plate 9.5 dp from the place, past the mark's image (8.5).
            val off = 1.25f
            val side = 1.5f
            val below = listOf(Property.TEXT_ANCHOR_TOP, arrayOf<Any>(aside, off), Property.TEXT_ANCHOR_BOTTOM, arrayOf<Any>(aside, -off))
            val after = listOf(Property.TEXT_ANCHOR_LEFT, arrayOf<Any>(aside + side, 0f))
            val before = listOf(Property.TEXT_ANCHOR_RIGHT, arrayOf<Any>(aside - side, 0f))
            return when (place.end) {
                FileSiteLayer.InRow.End.ALONE -> below + after + before
                FileSiteLayer.InRow.End.LEFT -> before + below
                FileSiteLayer.InRow.End.MIDDLE -> below
                FileSiteLayer.InRow.End.RIGHT -> after + below
            }.toTypedArray()
        }

        private const val LAYER_FILE_SELECTED = "file-site-selected-diamond"
        /** Tap reach around a track dot, dp. */
        private const val MODEM_TRACK_REACH = 16f
        private const val SOURCE_MODEM_TRACK = "modem-track"
        private const val SOURCE_MODEM_HEAD = "modem-track-head"
        private const val SOURCE_MODEM_MARKS = "modem-track-handovers"
        private const val SOURCE_MODEM_SERVED = "modem-served"
        private const val LAYER_MODEM_SERVED = "modem-served-glow"
        private const val LAYER_MODEM_AHEAD = "modem-track-ahead-dots"
        private const val LAYER_MODEM_TRACK = "modem-track-dots"
        private const val LAYER_MODEM_HEAD = "modem-track-head-dots"
        private const val LAYER_MODEM_MARKS_AHEAD = "modem-track-handover-ahead"
        private const val LAYER_MODEM_MARKS_EDGE = "modem-track-handover-edge"
        private const val LAYER_MODEM_MARKS = "modem-track-handover-dots"
        private const val SOURCE_MODEM_TRACK2 = "modem-track-2"
        private const val SOURCE_MODEM_MARKS2 = "modem-track-2-handovers"
        private const val LAYER_MODEM_TRACK2 = "modem-track-2-dots"
        private const val LAYER_MODEM_MARKS2_EDGE = "modem-track-2-handover-edge"
        private const val LAYER_MODEM_MARKS2 = "modem-track-2-handover-dots"
        private const val SOURCE_CAR_MARKS = "car-marks"
        private const val LAYER_CAR_MARKS = "car-marks-dots"
        private const val SOURCE_MARK_FLAGS = "mark-flags"
        private const val LAYER_MARK_FLAGS = "mark-flags-icons"
        private const val IMAGE_MARK_FLAG = "mark-flag"
        /** Tap reach around a mark's flag, dp. */
        private const val MARK_FLAG_REACH = 6f

        /** A moment later than any real one. */
        private const val NO_END = 1L shl 52

        /**
         * A timestamp (ms) as an expression, in two parts: a single literal reaches the map as a float (24-bit
         * mantissa), rounding today's timestamps to about two minutes. The map sums the parts in doubles.
         */
        fun moment(at: Long): Expression =
            Expression.sum(Expression.product(Expression.literal(at shr 20), Expression.literal(1 shl 20)), Expression.literal(at and 0xFFFFF))

        const val EMPTY = """{"type":"FeatureCollection","features":[]}"""
    }
}

object MapStyles {
    fun builder(style: MapStyleId, dark: Boolean, satelliteLabels: Boolean = false): Style.Builder {
        val id = shown(style)
        return when {
            // Google imagery from GoogleImageryChoice.kt.
            satelliteLabels && id == MapStyleId.GOOGLE_SATELLITE -> layered(
                listOf(googleImagery.satellite() to googleImagery.credit, googleImagery.labels() to googleImagery.labelsCredit),
                googleImagery.labelsMaxZoom,
            )
            satelliteLabels && id == MapStyleId.SATELLITE -> layered(
                listOf(
                    listOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}") to ESRI_CREDIT,
                    listOf("https://server.arcgisonline.com/ArcGIS/rest/services/Reference/World_Transportation/MapServer/tile/{z}/{y}/{x}") to "Transportation © Esri",
                    listOf("https://server.arcgisonline.com/ArcGIS/rest/services/Reference/World_Boundaries_and_Places/MapServer/tile/{z}/{y}/{x}") to "Boundaries and places © Esri",
                ),
                19,
            )
            else -> builderOf(id, dark)
        }
    }

    /** Styles offered; Google imagery only where [googleImagery] is available. */
    fun offered(): List<MapStyleId> = MapStyleId.entries.filter { it != MapStyleId.GOOGLE_SATELLITE || googleImagery.available }

    /** The base map drawn for [id]: Esri imagery stands in for Google's when [googleImagery] is unavailable. */
    fun shown(id: MapStyleId): MapStyleId = if (id == MapStyleId.GOOGLE_SATELLITE && !googleImagery.available) MapStyleId.SATELLITE else id

    private fun builderOf(id: MapStyleId, dark: Boolean): Style.Builder = when (id) {
        MapStyleId.OPENFREEMAP -> Style.Builder().fromUri(if (dark) "https://tiles.openfreemap.org/styles/dark" else "https://tiles.openfreemap.org/styles/bright")
        // Dark: the same OSM tiles darkened on the GPU (OSM_DARK_PAINT).
        MapStyleId.OSM -> raster(listOf("https://tile.openstreetmap.org/{z}/{x}/{y}.png"), 19, "© OpenStreetMap contributors", if (dark) OSM_DARK_PAINT else null)
        MapStyleId.SATELLITE -> raster(listOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"), 18, ESRI_CREDIT)
        MapStyleId.GOOGLE_SATELLITE -> raster(googleImagery.satellite(), googleImagery.maxZoom, googleImagery.credit)
        MapStyleId.TOPO -> raster(listOf("a", "b", "c").map { "https://$it.tile.opentopomap.org/{z}/{x}/{y}.png" }, 17, "© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)")
    }

    /**
     * Thumbnail: the tile URL (a city view, zoom 13), or for OpenFreeMap, which has no raster tiles, a drawable
     * of its dark or bright style rendered over the same tile.
     */
    fun thumbnail(style: MapStyleId, dark: Boolean): Any = when (val id = shown(style)) {
        MapStyleId.OPENFREEMAP -> if (dark) R.drawable.map_preview_openfreemap_dark else R.drawable.map_preview_openfreemap_light
        MapStyleId.OSM -> "https://tile.openstreetmap.org/13/4790/2761.png"
        MapStyleId.SATELLITE -> "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/13/2761/4790"
        MapStyleId.GOOGLE_SATELLITE -> googleImagery.thumbnail()
        MapStyleId.TOPO -> "https://a.tile.opentopomap.org/13/4790/2761.png"
    }

    /** Thumbnail ColorMatrix values: dark OSM gets the dark OSM layer's colour change; else null. */
    fun thumbnailColorMatrix(id: MapStyleId, dark: Boolean): FloatArray? =
        if (dark && id == MapStyleId.OSM) OSM_DARK_THUMBNAIL_MATRIX else null

    /**
     * Dark OpenStreetMap: brightness min above max inverts the tile, the 180° hue rotation restores the colours of
     * water, parks and roads, and lower saturation with a little contrast keeps it muted.
     */
    private const val BRIGHTNESS_MIN = 0.8f
    private const val BRIGHTNESS_MAX = 0.05f
    private const val HUE_ROTATE = 180f
    private const val SATURATION = -0.6f
    private const val CONTRAST = 0.15f
    private const val OSM_DARK_PAINT =
        """{"raster-brightness-min":$BRIGHTNESS_MIN,"raster-brightness-max":$BRIGHTNESS_MAX,"raster-hue-rotate":$HUE_ROTATE,"raster-saturation":$SATURATION,"raster-contrast":$CONTRAST}"""

    private val OSM_DARK_THUMBNAIL_MATRIX = rasterColorMatrix(BRIGHTNESS_MIN, BRIGHTNESS_MAX, HUE_ROTATE, SATURATION, CONTRAST)

    /**
     * MapLibre's raster shader for this paint as one 4×5 colour matrix (offsets in 0..255, as
     * android.graphics.ColorMatrix wants them). Every shader step is linear (hue rotation around the grey axis,
     * saturation towards the channel average, contrast around 0.5, brightness mix), so they fold into one.
     */
    private fun rasterColorMatrix(low: Float, high: Float, hueRotate: Float, saturation: Float, contrast: Float): FloatArray {
        val angle = Math.toRadians(hueRotate.toDouble())
        val sin = Math.sin(angle)
        val cos = Math.cos(angle)
        val w = doubleArrayOf((2 * cos + 1) / 3, (-Math.sqrt(3.0) * sin - cos + 1) / 3, (Math.sqrt(3.0) * sin - cos + 1) / 3)
        val spin = arrayOf(doubleArrayOf(w[0], w[1], w[2]), doubleArrayOf(w[2], w[0], w[1]), doubleArrayOf(w[1], w[2], w[0]))
        val saturationFactor = if (saturation > 0) 1 - 1 / (1.001 - saturation) else -saturation.toDouble()
        val contrastFactor = if (contrast > 0) 1 / (1 - contrast.toDouble()) else 1 + contrast.toDouble()
        val scale = (high - low) * contrastFactor
        val offset = low + (high - low) * 0.5 * (1 - contrastFactor)
        val out = FloatArray(20)
        for (row in 0..2) {
            for (col in 0..2) out[row * 5 + col] = (scale * ((1 - saturationFactor) * spin[row][col] + saturationFactor / 3)).toFloat()
            out[row * 5 + 4] = (offset * 255).toFloat()
        }
        out[18] = 1f
        return out
    }

    /** Imagery styles are dark whatever the app theme. */
    fun isDarkImagery(id: MapStyleId): Boolean = id == MapStyleId.SATELLITE || id == MapStyleId.GOOGLE_SATELLITE

    /**
     * The short credit that must stay visible, or null if credits may fold away. With
     * [com.efira.app.ui.map.CREDITS_KEPT]: OSM's own tile servers forbid hiding it behind a toggle
     * (OSMF Tile Usage Policy), "© OpenStreetMap" being the attribution guideline's short form; Esri's imagery names its
     * data providers, always visible on an interactive map per Esri's attribution rules. Google imagery via efira.app
     * must show "Google" and the view's copyright line ([copyright], from [GoogleImagery.viewportCopyright]) per the
     * Map Tiles API policies.
     */
    fun keptCredit(id: MapStyleId, copyright: String? = null): String? = when {
        id == MapStyleId.OSM && com.efira.app.ui.map.CREDITS_KEPT -> "© OpenStreetMap"
        id == MapStyleId.SATELLITE && com.efira.app.ui.map.CREDITS_KEPT -> ESRI_CREDIT
        id == MapStyleId.GOOGLE_SATELLITE && googleImagery.creditKept -> googleImagery.keptCredit(copyright)
        else -> null
    }

    /** Esri's imagery's data providers, as its tiles' credit names them. */
    private const val ESRI_CREDIT = "© Esri, Maxar, Earthstar Geographics"

    /** Esri's own credit, linked to Esri. */
    const val ESRI_POWERED = """Powered by <a href="https://www.esri.com/">Esri</a>"""

    /** Glyphs for the app's labels on raster styles: OpenFreeMap's fonts, fetched for labels shown, then cached. */
    private const val GLYPHS = "https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf"

    /** Raster layers stacked bottom up (the imagery, then its labels). */
    private fun layered(layers: List<Pair<List<String>, String>>, maxZoom: Int): Style.Builder {
        val sources = layers.withIndex().joinToString(",") { (index, layer) ->
            val list = layer.first.joinToString(",") { JSONObject.quote(it) }
            """"base$index":{"type":"raster","tiles":[$list],"tileSize":256,"maxzoom":$maxZoom,"attribution":${JSONObject.quote(layer.second)}}"""
        }
        val styleLayers = layers.indices.joinToString(",") { """{"id":"base$it","type":"raster","source":"base$it"}""" }
        return Style.Builder().fromJson("""{"version":8,"glyphs":"$GLYPHS","sources":{$sources},"layers":[$styleLayers]}""")
    }

    /** [paint]: the raster layer's paint as JSON, or null. */
    private fun raster(tiles: List<String>, maxZoom: Int, attribution: String, paint: String? = null): Style.Builder {
        val list = tiles.joinToString(",") { JSONObject.quote(it) }
        val paintJson = paint?.let { ""","paint":$it""" }.orEmpty()
        val json = """{"version":8,"glyphs":"$GLYPHS","sources":{"base":{"type":"raster","tiles":[$list],"tileSize":256,"maxzoom":$maxZoom,"attribution":${JSONObject.quote(attribution)}}},"layers":[{"id":"base","type":"raster","source":"base"$paintJson}]}"""
        return Style.Builder().fromJson(json)
    }
}

/**
 * A saved camera for projecting points later, as MapLibre does: Web Mercator around the target at ([x], [y]) on
 * screen, 512 px per world at zoom 0 per density unit, rotated by the bearing, tilted [tilt] degrees. The eye is
 * 0.5 h / tan(fov / 2) from the target (h: view height; 1.5 h at the default [fov], 36.87°), with the vanishing point
 * straight above the target.
 */
class CameraSnapshot(
    private val lat: Double,
    private val lon: Double,
    zoom: Double,
    bearing: Double,
    private val x: Float,
    private val y: Float,
    density: Float,
    tilt: Double = 0.0,
    viewHeight: Float = 0f,
    fov: Double = MapLibreConstants.DEFAULT_FOV,
) {
    private val world = 512.0 * Math.pow(2.0, zoom) * density
    private val cos = Math.cos(Math.toRadians(-bearing))
    private val sin = Math.sin(Math.toRadians(-bearing))
    private val originX = mercatorX(lon)
    private val originY = mercatorY(lat)
    private val flat = tilt < 0.01 || viewHeight <= 0f
    private val tiltSin = Math.sin(Math.toRadians(tilt))
    private val tiltCos = Math.cos(Math.toRadians(tilt))
    // FOV comes in degrees (MapLibreConstants.DEFAULT_FOV); a value under π is taken as radians.
    private val fovRadians = when {
        fov <= 0.0 -> Math.toRadians(MapLibreConstants.DEFAULT_FOV)
        fov < Math.PI -> fov
        else -> Math.toRadians(fov)
    }
    private val distance = 0.5 * viewHeight / Math.tan(fovRadians / 2)

    fun toScreen(lat: Double, lon: Double): androidx.compose.ui.geometry.Offset {
        val dx = (mercatorX(lon) - originX) * world
        val dy = (mercatorY(lat) - originY) * world
        // Offset from the target on the flat map, in screen axes.
        val across = dx * cos - dy * sin
        val down = dx * sin + dy * cos
        if (flat) return androidx.compose.ui.geometry.Offset((x + across).toFloat(), (y + down).toFloat())
        // Tilted: points higher on screen are farther from the eye and smaller; the target keeps its scale.
        val depth = distance - down * tiltSin
        // Behind the eye: put it far below the screen.
        if (depth < distance * 0.01) return androidx.compose.ui.geometry.Offset(x, BEHIND_CAMERA)
        val scale = distance / depth
        return androidx.compose.ui.geometry.Offset((x + across * scale).toFloat(), (y + down * tiltCos * scale).toFloat())
    }

    private companion object {
        const val BEHIND_CAMERA = 1_000_000f
    }

    private fun mercatorX(lon: Double) = (lon + 180.0) / 360.0

    private fun mercatorY(lat: Double): Double {
        val phi = Math.toRadians(lat.coerceIn(-85.05112878, 85.05112878))
        return (1 - Math.log(Math.tan(Math.PI / 4 + phi / 2)) / Math.PI) / 2
    }
}

/** Source credits (HTML) and the anchor's bounds in window px. */
class MapCredits(val lines: List<String>, val anchor: android.graphics.Rect)

/**
 * Room for the map credits: at the [left] or right edge; px covered by panels at the [bottom], that edge ([side]) and
 * the other ([far]). [icon]: px from the map's bottom to the 20 dp credits button's bottom; null: above the panels.
 */
data class CreditsRoom(val left: Boolean, val bottom: Int, val side: Int, val icon: Int? = null, val far: Int = 0, val iconSide: Int = side)
