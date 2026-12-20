/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 * Sky Camera AR 3D & Moxon/Yagi Boom Sight contributed by Luis Antonio Cardozo (PU5YHC).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.rtbishop.look4sat.feature.radar

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.rtbishop.look4sat.core.domain.model.SatRadio
import com.rtbishop.look4sat.core.domain.predict.OrbitalPos
import com.rtbishop.look4sat.core.domain.utility.toDegrees
import com.rtbishop.look4sat.core.presentation.R
import com.rtbishop.look4sat.core.presentation.formatFrequency
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

private const val DEG2RAD = Math.PI / 180.0
private const val RAD2DEG_D = 180.0 / Math.PI
private const val MATRIX_EMA = 0.18f
private const val LOCK_THRESHOLD_DEG = 4.5

private data class SkyPose(
    val r0: Float = 1f, val r1: Float = 0f, val r2: Float = 0f,
    val r3: Float = 0f, val r4: Float = 0f, val r5: Float = -1f,
    val r6: Float = 0f, val r7: Float = 1f, val r8: Float = 0f,
    val hasSensor: Boolean = false
) {
    /** Transforms a Magnetic ENU unit vector (e, n, u) into camera view space (right, up, forward). */
    fun enuToView(e: Float, n: Float, u: Float, uprightSight: Boolean): Triple<Float, Float, Float> {
        val xd = r0 * e + r3 * n + r6 * u
        val yd = r1 * e + r4 * n + r7 * u
        val zd = r2 * e + r5 * n + r8 * u
        return if (uprightSight) {
            Triple(xd, yd, -zd)
        } else {
            Triple(xd, zd, yd)
        }
    }

    fun aimAzElRoll(
        uprightSight: Boolean,
        magDecl: Float,
        offsetAz: Float,
        offsetEl: Float
    ): Triple<Float, Float, Int> {
        val fe: Float
        val fn: Float
        val fu: Float
        val uu: Float
        if (uprightSight) {
            fe = -r2; fn = -r5; fu = -r8; uu = r7
        } else {
            fe = r1; fn = r4; fu = r7; uu = r8
        }
        val elDeg = (asin(fu.coerceIn(-1f, 1f).toDouble()) * RAD2DEG_D).toFloat() + offsetEl
        val rawAz = (atan2(fe.toDouble(), fn.toDouble()) * RAD2DEG_D).toFloat()
        val azDeg = ((rawAz + magDecl + offsetAz) % 360f + 360f) % 360f
        val rollDeg = (atan2(r6.toDouble(), uu.toDouble()) * RAD2DEG_D).roundToInt()
        return Triple(azDeg, elDeg.coerceIn(-90f, 90f), rollDeg)
    }
}

@Composable
private fun rememberSkyPose(enabled: Boolean): SkyPose {
    val context = LocalContext.current
    var pose by remember { mutableStateOf(SkyPose()) }

    DisposableEffect(context, enabled) {
        if (!enabled) {
            onDispose { }
        } else {
            val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val rotSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val rawMat = FloatArray(9)
            val remapped = FloatArray(9)
            val smooth = FloatArray(9)
            var initialized = false

            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                override fun onSensorChanged(event: SensorEvent) {
                    if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
                    SensorManager.getRotationMatrixFromVector(rawMat, event.values)
                    val rotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                        ?: Surface.ROTATION_0
                    val didRemap = when (rotation) {
                        Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(
                            rawMat, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remapped
                        )
                        Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(
                            rawMat, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, remapped
                        )
                        Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(
                            rawMat, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remapped
                        )
                        else -> false
                    }
                    val src = if (didRemap) remapped else rawMat
                    if (!initialized) {
                        System.arraycopy(src, 0, smooth, 0, 9)
                        initialized = true
                    } else {
                        for (i in 0..8) smooth[i] += MATRIX_EMA * (src[i] - smooth[i])
                        orthonormalize3x3(smooth)
                    }
                    pose = SkyPose(
                        smooth[0], smooth[1], smooth[2],
                        smooth[3], smooth[4], smooth[5],
                        smooth[6], smooth[7], smooth[8],
                        hasSensor = true
                    )
                }
            }
            if (rotSensor != null) {
                sensorManager.registerListener(listener, rotSensor, 16_000)
            }
            onDispose {
                sensorManager?.unregisterListener(listener)
            }
        }
    }
    return pose
}

private fun orthonormalize3x3(m: FloatArray) {
    var x0 = m[0]; var x1 = m[3]; var x2 = m[6]
    val nx = sqrt(x0 * x0 + x1 * x1 + x2 * x2).coerceAtLeast(1e-5f)
    x0 /= nx; x1 /= nx; x2 /= nx

    var y0 = m[1]; var y1 = m[4]; var y2 = m[7]
    val dot = x0 * y0 + x1 * y1 + x2 * y2
    y0 -= dot * x0; y1 -= dot * x1; y2 -= dot * x2
    val ny = sqrt(y0 * y0 + y1 * y1 + y2 * y2).coerceAtLeast(1e-5f)
    y0 /= ny; y1 /= ny; y2 /= ny

    val z0 = x1 * y2 - x2 * y1
    val z1 = x2 * y0 - x0 * y2
    val z2 = x0 * y1 - x1 * y0

    m[0] = x0; m[3] = x1; m[6] = x2
    m[1] = y0; m[4] = y1; m[7] = y2
    m[2] = z0; m[5] = z1; m[8] = z2
}

@Composable
fun SkyArFullDialog(
    uiState: RadarState,
    onAction: (RadarAction) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .keepScreenOn()
                .background(Color(0xFF060B16))
        ) {
            SkyCameraArContent(
                uiState = uiState,
                isFullScreen = true,
                onAction = onAction,
                onToggleFullScreen = onDismiss,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
fun SkyCameraArContent(
    uiState: RadarState,
    isFullScreen: Boolean,
    onAction: (RadarAction) -> Unit,
    onToggleFullScreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var cameraEnabled by remember { mutableStateOf(hasCameraPerm) }
    var uprightSightMode by remember { mutableStateOf(true) }
    var fovDeg by remember { mutableFloatStateOf(62f) }
    var manualAz by remember {
        mutableFloatStateOf(uiState.orbitalPos?.azimuth?.toDegrees()?.toFloat() ?: 180f)
    }
    var manualEl by remember {
        mutableFloatStateOf(
            uiState.orbitalPos?.elevation?.toDegrees()?.toFloat()?.coerceIn(5f, 75f) ?: 30f
        )
    }

    val camPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPerm = granted
        cameraEnabled = granted
    }

    val pose = rememberSkyPose(enabled = uiState.shouldUseCompass)
    val useLiveSensor = uiState.shouldUseCompass && pose.hasSensor

    val (aimAz, aimEl, aimRoll) = if (useLiveSensor) {
        pose.aimAzElRoll(
            uprightSight = uprightSightMode,
            magDecl = uiState.magDeclination,
            offsetAz = uiState.compassOffsetAz,
            offsetEl = uiState.compassOffsetEl
        )
    } else {
        Triple(manualAz, manualEl, 0)
    }

    val pulseTransition = rememberInfiniteTransition(label = "skyArPulse")
    val pulseRadius by pulseTransition.animateFloat(
        initialValue = 16f,
        targetValue = 38f,
        animationSpec = infiniteRepeatable(tween(950), RepeatMode.Restart),
        label = "pulseR"
    )

    val measurer = rememberTextMeasurer()
    val zenithText = stringResource(R.string.sky_ar_zenith)
    val lockedText = stringResource(R.string.sky_ar_locked)
    val satName = uiState.currentPass?.name ?: "SAT"

    Box(
        modifier = modifier
            .background(Color(0xFF070D19))
            .pointerInput(useLiveSensor) {
                detectTransformGestures { _, pan, zoom, _ ->
                    if (zoom != 1f) {
                        fovDeg = (fovDeg / zoom).coerceIn(35f, 100f)
                    }
                    if (!useLiveSensor && (pan.x != 0f || pan.y != 0f)) {
                        val degPerPx = fovDeg / size.width.coerceAtLeast(1).toFloat()
                        manualAz = ((manualAz - pan.x * degPerPx) % 360f + 360f) % 360f
                        manualEl = (manualEl + pan.y * degPerPx).coerceIn(-35f, 89f)
                    }
                }
            }
    ) {
        if (cameraEnabled && hasCameraPerm && uprightSightMode) {
            Camera2Preview(modifier = Modifier.fillMaxSize())
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.24f))
            )
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val focalPx = (min(size.width, size.height) / 2f) /
                tan((fovDeg.toDouble() * DEG2RAD) / 2.0).toFloat()

            fun projectSky(azTrueDeg: Double, elTrueDeg: Double): Triple<Float, Float, Float> {
                return if (useLiveSensor) {
                    val azMagRad = (azTrueDeg - uiState.magDeclination - uiState.compassOffsetAz) * DEG2RAD
                    val elAdjRad = (elTrueDeg - uiState.compassOffsetEl) * DEG2RAD
                    val cosEl = cos(elAdjRad).toFloat()
                    val e = cosEl * sin(azMagRad).toFloat()
                    val n = cosEl * cos(azMagRad).toFloat()
                    val u = sin(elAdjRad).toFloat()
                    pose.enuToView(e, n, u, uprightSightMode)
                } else {
                    val azR = azTrueDeg * DEG2RAD
                    val elR = elTrueDeg * DEG2RAD
                    val e = cos(elR) * sin(azR)
                    val n = cos(elR) * cos(azR)
                    val u = sin(elR)
                    val camAzR = aimAz.toDouble() * DEG2RAD
                    val camElR = aimEl.toDouble() * DEG2RAD
                    val rx = cos(camAzR) * e - sin(camAzR) * n
                    val horiz = sin(camAzR) * e + cos(camAzR) * n
                    val fwd = cos(camElR) * horiz + sin(camElR) * u
                    val up = -sin(camElR) * horiz + cos(camElR) * u
                    Triple(rx.toFloat(), up.toFloat(), fwd.toFloat())
                }
            }

            fun toScreen(viewVec: Triple<Float, Float, Float>): Offset? {
                val (rx, up, fwd) = viewVec
                if (fwd <= 0.08f) return null
                val sx = center.x + (rx / fwd) * focalPx
                val sy = center.y - (up / fwd) * focalPx
                if (sx < -size.width || sx > size.width * 2f || sy < -size.height || sy > size.height * 2f) {
                    return null
                }
                return Offset(sx, sy)
            }

            drawSkyGrid(
                project = { az, el -> toScreen(projectSky(az, el)) },
                measurer = measurer,
                zenithLabel = zenithText
            )

            // Sun & Moon markers
            uiState.sunPosition?.let { sun ->
                toScreen(projectSky(sun.azimuth, sun.elevation))?.let { pt ->
                    drawCircle(Color(0xFFFACC15).copy(alpha = 0.28f), 20f, pt)
                    drawCircle(Color(0xFFFACC15), 9f, pt)
                    drawText(
                        measurer,
                        "☀ ${sun.elevation.roundToInt()}°",
                        Offset(pt.x + 13f, pt.y - 10f),
                        style = TextStyle(Color(0xFFFEF08A), 11.sp, FontWeight.SemiBold)
                    )
                }
            }
            uiState.moonPosition?.let { moon ->
                toScreen(projectSky(moon.azimuth, moon.elevation))?.let { pt ->
                    drawCircle(Color(0xFFE2E8F0).copy(alpha = 0.25f), 18f, pt)
                    drawCircle(Color(0xFFE2E8F0), 8f, pt)
                    drawText(
                        measurer,
                        "☾ ${moon.elevation.roundToInt()}°",
                        Offset(pt.x + 13f, pt.y - 10f),
                        style = TextStyle(Color(0xFFE2E8F0), 11.sp, FontWeight.SemiBold)
                    )
                }
            }

            // Satellite Orbital Track (solid traversed -> dashed upcoming -> LOS)
            val satPos = uiState.orbitalPos
            if (uiState.satTrack.size >= 2) {
                drawOrbitalTrack3D(
                    track = uiState.satTrack,
                    currentPos = satPos,
                    project = { az, el -> toScreen(projectSky(az, el)) },
                    measurer = measurer
                )
            }

            // Active Satellite Target + Steering Crosshair
            if (satPos != null) {
                val satAzDeg = satPos.azimuth.toDegrees()
                val satElDeg = satPos.elevation.toDegrees()
                val satView = projectSky(satAzDeg, satElDeg)
                val satScreen = toScreen(satView)

                val dAz = shortestAngleDelta(aimAz.toDouble(), satAzDeg)
                val dEl = satElDeg - aimEl.toDouble()
                val angErr = atan2(
                    hypot(satView.first.toDouble(), satView.second.toDouble()),
                    satView.third.toDouble()
                ) * RAD2DEG_D
                val isLocked = angErr <= LOCK_THRESHOLD_DEG

                if (satScreen != null &&
                    satScreen.x in 0f..size.width &&
                    satScreen.y in 0f..size.height
                ) {
                    val satCol = when {
                        isLocked -> Color(0xFF22C55E)
                        satElDeg >= 0.0 -> Color(0xFF38BDF8)
                        else -> Color(0xFF94A3B8)
                    }
                    if (satElDeg >= 0.0) {
                        drawCircle(
                            satCol.copy(alpha = (1f - pulseRadius / 40f).coerceIn(0.1f, 0.7f)),
                            pulseRadius,
                            satScreen
                        )
                        drawCircle(satCol, 11f, satScreen)
                        drawCircle(Color.White, 16f, satScreen, style = Stroke(2.5f))
                    } else {
                        drawCircle(satCol, 12f, satScreen, style = Stroke(2.5f))
                    }
                    drawText(
                        measurer,
                        "$satName ${String.format(Locale.ROOT, "%.1f°", satElDeg)}",
                        Offset(satScreen.x + 20f, satScreen.y - 11f),
                        style = TextStyle(Color.White, 13.sp, FontWeight.Bold)
                    )
                } else {
                    // Off-screen directional pointer arrow on viewport border
                    drawOffScreenArrow(satView.first, satView.second)
                }

                drawCentralReticle(
                    dAz = dAz,
                    dEl = dEl,
                    isLocked = isLocked,
                    lockedLabel = lockedText,
                    measurer = measurer
                )
            }
        }

        // Top & Bottom Tactical HUD Overlays
        val sysInsets = if (isFullScreen) {
            WindowInsets.systemBars.asPaddingValues()
        } else {
            null
        }
        Column(
            verticalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = sysInsets?.calculateTopPadding() ?: 4.dp,
                    bottom = sysInsets?.calculateBottomPadding() ?: 4.dp,
                    start = 6.dp,
                    end = 6.dp
                )
        ) {
            // Top bar: Pointing Az/El/Roll + FullScreen / Close controls
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                HudPill(
                    text = buildString {
                        append("AZ ${aimAz.roundToInt()}° ${cardinalPt(aimAz)} · ")
                        append("EL ${String.format(Locale.ROOT, "%+.0f°", aimEl)}")
                        if (useLiveSensor) {
                            append(" · ")
                            append(stringResource(R.string.sky_ar_pol_roll, aimRoll))
                        }
                    }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    HudChip(
                        label = if (cameraEnabled && hasCameraPerm && uprightSightMode) {
                            stringResource(R.string.sky_ar_camera_on)
                        } else {
                            stringResource(R.string.sky_ar_camera_off)
                        },
                        active = cameraEnabled && hasCameraPerm && uprightSightMode,
                        onClick = {
                            if (!hasCameraPerm) {
                                uprightSightMode = true
                                camPermLauncher.launch(Manifest.permission.CAMERA)
                            } else {
                                uprightSightMode = true
                                cameraEnabled = !cameraEnabled
                            }
                        }
                    )
                    HudChip(
                        label = if (isFullScreen) {
                            stringResource(R.string.sky_ar_close)
                        } else {
                            stringResource(R.string.sky_ar_fullscreen)
                        },
                        active = isFullScreen,
                        onClick = onToggleFullScreen
                    )
                }
            }

            // Bottom HUD: either compact bar (inline) or full live Doppler cockpit (full-screen)
            if (isFullScreen) {
                FullScreenDopplerHud(
                    uiState = uiState,
                    uprightSightMode = uprightSightMode,
                    fovDeg = fovDeg.roundToInt(),
                    onToggleMountMode = {
                        uprightSightMode = !uprightSightMode
                        if (!uprightSightMode) cameraEnabled = false
                    },
                    onSelectRadio = { uuid -> onAction(RadarAction.SelectTransmitter(uuid)) }
                )
            } else {
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    HudChip(
                        label = if (uprightSightMode) {
                            stringResource(R.string.sky_ar_mount_sight)
                        } else {
                            stringResource(R.string.sky_ar_mount_boom)
                        },
                        active = !uprightSightMode,
                        onClick = {
                            uprightSightMode = !uprightSightMode
                            if (!uprightSightMode) cameraEnabled = false
                        }
                    )
                    uiState.orbitalPos?.let { pos ->
                        HudPill(
                            text = "SAT ${pos.azimuth.toDegrees().roundToInt()}° / " +
                                "${String.format(Locale.ROOT, "%.1f°", pos.elevation.toDegrees())} · " +
                                "${pos.distance.roundToInt()} km"
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FullScreenDopplerHud(
    uiState: RadarState,
    uprightSightMode: Boolean,
    fovDeg: Int,
    onToggleMountMode: () -> Unit,
    onSelectRadio: (String) -> Unit
) {
    val radios = uiState.transceivers.transmitters
    val activeRadio: SatRadio? = remember(radios, uiState.transceivers.selectedUuid) {
        radios.firstOrNull { it.uuid == uiState.transceivers.selectedUuid } ?: radios.firstOrNull()
    }
    val pos = uiState.orbitalPos

    Surface(
        color = Color(0xCC0F172A),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Color(0x5538BDF8), RoundedCornerShape(12.dp))
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = uiState.currentPass?.name ?: "---",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = (if (uiState.isTimeAos) "AOS " else "LOS ") + uiState.currentTime,
                    color = Color(0xFF38BDF8),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            if (pos != null) {
                Text(
                    text = "SAT AZ ${String.format(Locale.ROOT, "%.1f°", pos.azimuth.toDegrees())} " +
                        "${cardinalPt(pos.azimuth.toDegrees().toFloat())} · " +
                        "EL ${String.format(Locale.ROOT, "%.1f°", pos.elevation.toDegrees())} · " +
                        "${pos.distance.roundToInt()} km" +
                        if (pos.elevation < 0.0) " · ${stringResource(R.string.sky_ar_below_horizon)}" else "",
                    color = Color(0xFFCBD5E1),
                    fontSize = 12.sp
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            if (activeRadio != null) {
                val nextIdx = (radios.indexOfFirst { it.uuid == activeRadio.uuid } + 1) % radios.size.coerceAtLeast(1)
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF1E293B))
                        .clickable {
                            if (radios.isNotEmpty()) {
                                val nextUuid = radios[nextIdx].uuid
                                if (nextUuid != uiState.transceivers.selectedUuid) {
                                    onSelectRadio(nextUuid)
                                }
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${activeRadio.downlinkMode ?: "RF"} · ${activeRadio.info.ifBlank { "Transceptor" }}" +
                                if (radios.size > 1) " (${radios.indexOf(activeRadio) + 1}/${radios.size})" else "",
                            color = Color(0xFFFACC15),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val upStr = activeRadio.uplinkLow?.let { "↑ ${formatFrequency(it)} MHz" }
                        val dnStr = activeRadio.downlinkLow?.let { "↓ ${formatFrequency(it)} MHz" }
                        Text(
                            text = listOfNotNull(upStr, dnStr).joinToString("   ").ifBlank { "---" },
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                HudChip(
                    label = if (uprightSightMode) {
                        stringResource(R.string.sky_ar_mount_sight)
                    } else {
                        stringResource(R.string.sky_ar_mount_boom)
                    },
                    active = !uprightSightMode,
                    onClick = onToggleMountMode
                )
                Text(
                    text = "FOV $fovDeg° · ${stringResource(R.string.sky_ar_pinch_hint)}",
                    color = Color(0xFF94A3B8),
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun HudPill(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xBF0F172A))
            .border(1.dp, Color(0x4494A3B8), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text = text, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HudChip(label: String, active: Boolean, onClick: () -> Unit) {
    val bg = if (active) Color(0xCC0284C7) else Color(0xBF0F172A)
    val borderCol = if (active) Color(0xFF38BDF8) else Color(0x6694A3B8)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, borderCol, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(text = label, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
    }
}

private fun DrawScope.drawSkyGrid(
    project: (Double, Double) -> Offset?,
    measurer: TextMeasurer,
    zenithLabel: String
) {
    val gridCol = Color(0x4494A3B8)
    val horizonCol = Color(0xCC22C55E)

    // Elevation rings: 0° (green horizon), 30°, 60°
    for (el in listOf(0, 30, 60)) {
        val strokeW = if (el == 0) 3.2f else 1.4f
        val col = if (el == 0) horizonCol else gridCol
        var prev: Offset? = null
        for (az in 0..360 step 5) {
            val pt = project(az.toDouble(), el.toDouble())
            if (pt != null && prev != null && (pt - prev!!).getDistance() < size.maxDimension * 0.45f) {
                drawLine(col, prev!!, pt, strokeWidth = strokeW)
            }
            prev = pt
        }
        if (el > 0) {
            for (azLabel in listOf(0.0, 90.0, 180.0, 270.0)) {
                project(azLabel, el.toDouble())?.let { pt ->
                    drawText(
                        measurer,
                        "${el}°",
                        Offset(pt.x + 4f, pt.y - 8f),
                        style = TextStyle(Color(0x99CBD5E1), 10.sp)
                    )
                }
            }
        }
    }

    // Azimuth spokes every 45°
    for (az in 0 until 360 step 45) {
        var prev: Offset? = null
        for (el in -15..85 step 5) {
            val pt = project(az.toDouble(), el.toDouble())
            if (pt != null && prev != null && (pt - prev!!).getDistance() < size.maxDimension * 0.45f) {
                drawLine(gridCol, prev!!, pt, strokeWidth = 1.2f)
            }
            prev = pt
        }
        project(az.toDouble(), 0.0)?.let { hPt ->
            val card = cardinalPt(az.toFloat())
            drawText(
                measurer,
                card,
                Offset(hPt.x - 10f, hPt.y + 4f),
                style = TextStyle(
                    color = if (az == 0) Color(0xFFF87171) else Color(0xFF4ADE80),
                    fontSize = if (az % 90 == 0) 13.sp else 11.sp,
                    fontWeight = FontWeight.Bold
                )
            )
        }
    }

    // Zenith (+90°) marker
    project(0.0, 90.0)?.let { zPt ->
        drawLine(gridCol, Offset(zPt.x - 10f, zPt.y), Offset(zPt.x + 10f, zPt.y), 2f)
        drawLine(gridCol, Offset(zPt.x, zPt.y - 10f), Offset(zPt.x, zPt.y + 10f), 2f)
        drawText(
            measurer,
            zenithLabel,
            Offset(zPt.x + 12f, zPt.y - 8f),
            style = TextStyle(Color(0xAACBD5E1), 10.5.sp)
        )
    }
}

private fun DrawScope.drawOrbitalTrack3D(
    track: List<OrbitalPos>,
    currentPos: OrbitalPos?,
    project: (Double, Double) -> Offset?,
    measurer: TextMeasurer
) {
    val nowTime = currentPos?.time ?: 0L
    val pastPath = Path()
    val futurePath = Path()
    var hasPast = false
    var hasFuture = false
    var prevPt: Offset? = null
    var prevWasFuture: Boolean? = null

    track.forEach { pos ->
        val pt = project(pos.azimuth.toDegrees(), pos.elevation.toDegrees())
        val isFuture = nowTime > 0L && pos.time >= nowTime
        if (pt != null) {
            val jumpOk = prevPt != null && (pt - prevPt!!).getDistance() < size.maxDimension * 0.45f
            if (isFuture) {
                if (!hasFuture || !jumpOk || prevWasFuture == false) {
                    if (prevWasFuture == false && jumpOk) {
                        futurePath.moveTo(prevPt!!.x, prevPt!!.y)
                        futurePath.lineTo(pt.x, pt.y)
                    } else {
                        futurePath.moveTo(pt.x, pt.y)
                    }
                    hasFuture = true
                } else {
                    futurePath.lineTo(pt.x, pt.y)
                }
            } else {
                if (!hasPast || !jumpOk) {
                    pastPath.moveTo(pt.x, pt.y)
                    hasPast = true
                } else {
                    pastPath.lineTo(pt.x, pt.y)
                }
            }
        }
        prevPt = pt
        prevWasFuture = isFuture
    }

    if (hasPast) {
        drawPath(pastPath, Color(0xCC38BDF8), style = Stroke(width = 3.5f))
    }
    if (hasFuture) {
        drawPath(
            futurePath,
            Color(0xEEFFFFFF),
            style = Stroke(
                width = 3.2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
            )
        )
    }

    track.firstOrNull()?.let { aos ->
        project(aos.azimuth.toDegrees(), aos.elevation.toDegrees())?.let { pt ->
            drawCircle(Color(0xFF22C55E), 6f, pt)
            drawText(
                measurer,
                "AOS",
                Offset(pt.x + 8f, pt.y - 8f),
                style = TextStyle(Color(0xFF4ADE80), 10.5.sp, FontWeight.Bold)
            )
        }
    }
    track.lastOrNull()?.let { los ->
        project(los.azimuth.toDegrees(), los.elevation.toDegrees())?.let { pt ->
            drawCircle(Color(0xFFF97316), 6f, pt)
            drawText(
                measurer,
                "LOS",
                Offset(pt.x + 8f, pt.y - 8f),
                style = TextStyle(Color(0xFFFB923C), 10.5.sp, FontWeight.Bold)
            )
        }
    }
}

private fun DrawScope.drawCentralReticle(
    dAz: Double,
    dEl: Double,
    isLocked: Boolean,
    lockedLabel: String,
    measurer: TextMeasurer
) {
    val col = if (isLocked) Color(0xFF22C55E) else Color(0xEEFFFFFF)
    val arm = 18f
    val gap = 6f
    drawLine(col, Offset(center.x - arm, center.y), Offset(center.x - gap, center.y), 2.6f)
    drawLine(col, Offset(center.x + gap, center.y), Offset(center.x + arm, center.y), 2.6f)
    drawLine(col, Offset(center.x, center.y - arm), Offset(center.x, center.y - gap), 2.6f)
    drawLine(col, Offset(center.x, center.y + gap), Offset(center.x, center.y + arm), 2.6f)
    if (isLocked) {
        drawCircle(col, 24f, center, style = Stroke(2.6f))
    }

    val steerText = if (isLocked) {
        "● $lockedLabel"
    } else {
        val hArrow = if (dAz >= 0) "→" else "←"
        val vArrow = if (dEl >= 0) "↑" else "↓"
        "$hArrow ${abs(dAz).roundToInt()}°   $vArrow ${abs(dEl).roundToInt()}°"
    }
    val layout = measurer.measure(
        steerText,
        style = TextStyle(
            color = if (isLocked) Color(0xFF4ADE80) else Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
    )
    drawText(
        layout,
        topLeft = Offset(center.x - layout.size.width / 2f, center.y + 26f)
    )
}

private fun DrawScope.drawOffScreenArrow(rx: Float, up: Float) {
    val norm = hypot(rx.toDouble(), up.toDouble()).toFloat().coerceAtLeast(1e-4f)
    val dx = rx / norm
    val dy = -up / norm
    val margin = 38f
    val radius = min(size.width, size.height) / 2f - margin
    val tip = Offset(center.x + dx * radius, center.y + dy * radius)
    val px = -dy
    val py = dx
    val baseCenter = Offset(tip.x - dx * 22f, tip.y - dy * 22f)
    val path = Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(baseCenter.x + px * 11f, baseCenter.y + py * 11f)
        lineTo(baseCenter.x - px * 11f, baseCenter.y - py * 11f)
        close()
    }
    drawPath(path, Color(0xFFF59E0B))
}

private fun shortestAngleDelta(fromDeg: Double, toDeg: Double): Double {
    var d = (toDeg - fromDeg) % 360.0
    if (d > 180.0) d -= 360.0
    if (d <= -180.0) d += 360.0
    return d
}

private fun cardinalPt(azDeg: Float): String {
    val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    val idx = (((azDeg % 360f + 360f) % 360f + 22.5f) / 45f).toInt() % 8
    return dirs[idx]
}

@SuppressLint("MissingPermission")
@Composable
private fun Camera2Preview(modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                val controller = Camera2Holder(ctx, this)
                surfaceTextureListener = controller
                tag = controller
            }
        },
        onRelease = { view ->
            (view.tag as? Camera2Holder)?.release()
        }
    )
}

@SuppressLint("MissingPermission")
private class Camera2Holder(
    context: Context,
    private val textureView: TextureView
) : TextureView.SurfaceTextureListener {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private val lock = Any()
    @Volatile
    private var released = false
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewWidth = 1280
    private var previewHeight = 720
    private var sensorOrientation = 90

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        startCamera(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        configureTransform(width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        release()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun startCamera(surfaceTexture: SurfaceTexture, viewW: Int, viewH: Int) {
        val mgr = cameraManager ?: return
        try {
            val camId = mgr.cameraIdList.firstOrNull { id ->
                val chars = mgr.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: mgr.cameraIdList.firstOrNull() ?: return

            val chars = mgr.getCameraCharacteristics(camId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            if (!sizes.isNullOrEmpty()) {
                val chosen = sizes
                    .filter { it.width <= 1920 && it.height <= 1080 }
                    .maxByOrNull { it.width * it.height } ?: sizes.first()
                previewWidth = chosen.width
                previewHeight = chosen.height
            }
            surfaceTexture.setDefaultBufferSize(previewWidth, previewHeight)
            configureTransform(viewW, viewH)

            val bgHandler: Handler
            synchronized(lock) {
                if (released) return
                val bgThread = HandlerThread("SkyArCam2").also { it.start() }
                bgHandler = Handler(bgThread.looper)
                thread = bgThread
                handler = bgHandler
            }

            mgr.openCamera(
                camId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(lock) {
                            if (released) {
                                camera.close()
                                return
                            }
                            cameraDevice = camera
                        }
                        createPreviewSession(camera, surfaceTexture, bgHandler)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        synchronized(lock) {
                            camera.close()
                            if (cameraDevice === camera) cameraDevice = null
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        synchronized(lock) {
                            camera.close()
                            if (cameraDevice === camera) cameraDevice = null
                        }
                    }
                },
                bgHandler
            )
        } catch (_: Exception) {
            release()
        }
    }

    @Suppress("DEPRECATION")
    private fun createPreviewSession(
        camera: CameraDevice,
        surfaceTexture: SurfaceTexture,
        bgHandler: Handler
    ) {
        try {
            val previewSurface = Surface(surfaceTexture)
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
            }
            camera.createCaptureSession(
                listOf(previewSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(lock) {
                            if (released || cameraDevice !== camera) {
                                session.close()
                                return
                            }
                            captureSession = session
                        }
                        try {
                            session.setRepeatingRequest(reqBuilder.build(), null, bgHandler)
                        } catch (_: Exception) {
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                },
                bgHandler
            )
        } catch (_: Exception) {
        }
    }

    private fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        val displayDegrees = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val swapDimensions = ((sensorOrientation + displayDegrees) % 180) != 0
        val orientedW = if (swapDimensions) previewHeight.toFloat() else previewWidth.toFloat()
        val orientedH = if (swapDimensions) previewWidth.toFloat() else previewHeight.toFloat()

        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            val bufferRect = RectF(0f, 0f, orientedH, orientedW)
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(
                viewHeight.toFloat() / orientedH,
                viewWidth.toFloat() / orientedW
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else {
            val scale = maxOf(
                viewWidth.toFloat() / orientedW,
                viewHeight.toFloat() / orientedH
            )
            matrix.setScale(
                (orientedW * scale) / viewWidth.toFloat(),
                (orientedH * scale) / viewHeight.toFloat(),
                centerX,
                centerY
            )
            if (rotation == Surface.ROTATION_180) {
                matrix.postRotate(180f, centerX, centerY)
            }
        }
        textureView.post { textureView.setTransform(matrix) }
    }

    fun release() {
        synchronized(lock) {
            released = true
            try {
                captureSession?.close()
            } catch (_: Exception) {
            }
            captureSession = null
            try {
                cameraDevice?.close()
            } catch (_: Exception) {
            }
            cameraDevice = null
            thread?.quitSafely()
            thread = null
            handler = null
        }
    }
}
