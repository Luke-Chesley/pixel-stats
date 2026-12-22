package com.pixelstats.app.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight inline vector icons replacing the ~48 MB material-icons-extended dependency.
 * Keeps only the 13 icons actually used by Pixel Stats.
 */
object PixelIcons {

    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply(block).build()

    private val Fill = SolidColor(Color.Black)

    val Dashboard: ImageVector by lazy {
        icon("Dashboard") {
            path(fill = Fill) {
                moveTo(4f, 13f); lineTo(10f, 13f); curveTo(10.55f, 13f, 11f, 12.55f, 11f, 12f)
                lineTo(11f, 4f); curveTo(11f, 3.45f, 10.55f, 3f, 10f, 3f)
                lineTo(4f, 3f); curveTo(3.45f, 3f, 3f, 3.45f, 3f, 4f)
                lineTo(3f, 12f); curveTo(3f, 12.55f, 3.45f, 13f, 4f, 13f); close()

                moveTo(4f, 21f); lineTo(10f, 21f); curveTo(10.55f, 21f, 11f, 20.55f, 11f, 20f)
                lineTo(11f, 16f); curveTo(11f, 15.45f, 10.55f, 15f, 10f, 15f)
                lineTo(4f, 15f); curveTo(3.45f, 15f, 3f, 15.45f, 3f, 16f)
                lineTo(3f, 20f); curveTo(3f, 20.55f, 3.45f, 21f, 4f, 21f); close()

                moveTo(14f, 21f); lineTo(20f, 21f); curveTo(20.55f, 21f, 21f, 20.55f, 21f, 20f)
                lineTo(21f, 12f); curveTo(21f, 11.45f, 20.55f, 11f, 20f, 11f)
                lineTo(14f, 11f); curveTo(13.45f, 11f, 13f, 11.45f, 13f, 12f)
                lineTo(13f, 20f); curveTo(13f, 20.55f, 13.45f, 21f, 14f, 21f); close()

                moveTo(13f, 4f); lineTo(13f, 8f); curveTo(13f, 8.55f, 13.45f, 9f, 14f, 9f)
                lineTo(20f, 9f); curveTo(20.55f, 9f, 21f, 8.55f, 21f, 8f)
                lineTo(21f, 4f); curveTo(21f, 3.45f, 20.55f, 3f, 20f, 3f)
                lineTo(14f, 3f); curveTo(13.45f, 3f, 13f, 3.45f, 13f, 4f); close()
            }
        }
    }

    val Bolt: ImageVector by lazy {
        icon("Bolt") {
            path(fill = Fill) {
                moveTo(11f, 21f); lineTo(10f, 21f); lineTo(11f, 14f); lineTo(7.5f, 14f)
                curveTo(6.62f, 14f, 6.27f, 12.91f, 6.96f, 12.36f)
                lineTo(13.8f, 3f); lineTo(14.8f, 3f); lineTo(13.8f, 10f); lineTo(17.3f, 10f)
                curveTo(18.18f, 10f, 18.53f, 11.09f, 17.84f, 11.64f)
                lineTo(11f, 21f); close()
            }
        }
    }

    val Memory: ImageVector by lazy {
        icon("Memory") {
            path(
                stroke = Fill,
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(7f, 6f); lineTo(17f, 6f); lineTo(18f, 7f); lineTo(18f, 17f)
                lineTo(17f, 18f); lineTo(7f, 18f); lineTo(6f, 17f); lineTo(6f, 7f); close()
                moveTo(9.5f, 9.5f); lineTo(14.5f, 9.5f); lineTo(14.5f, 14.5f); lineTo(9.5f, 14.5f); close()
                moveTo(9f, 3f); lineTo(9f, 6f)
                moveTo(15f, 3f); lineTo(15f, 6f)
                moveTo(9f, 18f); lineTo(9f, 21f)
                moveTo(15f, 18f); lineTo(15f, 21f)
                moveTo(3f, 9f); lineTo(6f, 9f)
                moveTo(3f, 15f); lineTo(6f, 15f)
                moveTo(18f, 9f); lineTo(21f, 9f)
                moveTo(18f, 15f); lineTo(21f, 15f)
            }
        }
    }

    val Tune: ImageVector by lazy {
        icon("Tune") {
            path(
                stroke = Fill,
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(3f, 7f); lineTo(8f, 7f)
                moveTo(12f, 7f); lineTo(21f, 7f)
                moveTo(10f, 4.5f); lineTo(10f, 9.5f)
                moveTo(3f, 12f); lineTo(14f, 12f)
                moveTo(18f, 12f); lineTo(21f, 12f)
                moveTo(16f, 9.5f); lineTo(16f, 14.5f)
                moveTo(3f, 17f); lineTo(6f, 17f)
                moveTo(10f, 17f); lineTo(21f, 17f)
                moveTo(8f, 14.5f); lineTo(8f, 19.5f)
            }
        }
    }

    val Refresh: ImageVector by lazy {
        icon("Refresh") {
            path(
                stroke = Fill,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(19f, 12f)
                arcTo(7f, 7f, 0f, isMoreThanHalf = true, isPositiveArc = true, 16.95f, 7.05f)
                lineTo(19f, 9f)
                moveTo(19f, 4f); lineTo(19f, 9f); lineTo(14f, 9f)
            }
        }
    }

    val BatteryStd: ImageVector by lazy {
        icon("BatteryStd") {
            path(fill = Fill) {
                moveTo(15.67f, 4f); lineTo(14f, 4f); lineTo(14f, 2f); lineTo(10f, 2f); lineTo(10f, 4f)
                lineTo(8.33f, 4f); curveTo(7.6f, 4f, 7f, 4.6f, 7f, 5.33f)
                lineTo(7f, 20.67f); curveTo(7f, 21.4f, 7.6f, 22f, 8.33f, 22f)
                lineTo(15.67f, 22f); curveTo(16.4f, 22f, 17f, 21.4f, 17f, 20.67f)
                lineTo(17f, 5.33f); curveTo(17f, 4.6f, 16.4f, 4f, 15.67f, 4f); close()
            }
        }
    }

    val BatteryChargingFull: ImageVector by lazy {
        icon("BatteryChargingFull") {
            path(fill = Fill) {
                moveTo(15.67f, 4f); lineTo(14f, 4f); lineTo(14f, 2f); lineTo(10f, 2f); lineTo(10f, 4f)
                lineTo(8.33f, 4f); curveTo(7.6f, 4f, 7f, 4.6f, 7f, 5.33f)
                lineTo(7f, 20.67f); curveTo(7f, 21.4f, 7.6f, 22f, 8.33f, 22f)
                lineTo(15.67f, 22f); curveTo(16.4f, 22f, 17f, 21.4f, 17f, 20.67f)
                lineTo(17f, 5.33f); curveTo(17f, 4.6f, 16.4f, 4f, 15.67f, 4f); close()
                moveTo(11f, 20f); lineTo(11f, 14.5f); lineTo(9f, 14.5f); lineTo(13f, 7f)
                lineTo(13f, 12.5f); lineTo(15f, 12.5f); lineTo(11f, 20f); close()
            }
        }
    }

    val Speed: ImageVector by lazy {
        icon("Speed") {
            path(
                stroke = Fill,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(5.6f, 18.4f)
                arcTo(8.5f, 8.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 18.4f, 18.4f)
                moveTo(12f, 14f); lineTo(16f, 9.5f)
            }
            path(fill = Fill) {
                moveTo(12f, 12.5f)
                arcTo(1.5f, 1.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 11.99f, 12.5f)
                close()
            }
        }
    }

    val DeviceThermostat: ImageVector by lazy {
        icon("DeviceThermostat") {
            path(
                stroke = Fill,
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(14f, 13.76f); lineTo(14f, 5f)
                arcTo(2f, 2f, 0f, isMoreThanHalf = false, isPositiveArc = false, 10f, 5f)
                lineTo(10f, 13.76f)
                arcTo(4f, 4f, 0f, isMoreThanHalf = true, isPositiveArc = false, 14f, 13.76f)
                close()
                moveTo(12f, 9f); lineTo(12f, 16f)
            }
        }
    }

    val NetworkCheck: ImageVector by lazy {
        icon("NetworkCheck") {
            path(
                stroke = Fill,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(3f, 17f); lineTo(7f, 13f); lineTo(10.5f, 15.5f); lineTo(15f, 9f); lineTo(18f, 12f); lineTo(21f, 8f)
                moveTo(3f, 20f); lineTo(21f, 20f)
            }
        }
    }

    val Storage: ImageVector by lazy {
        icon("Storage") {
            path(
                stroke = Fill,
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 10f); lineTo(4f, 10f); close()
                moveTo(4f, 14f); lineTo(20f, 14f); lineTo(20f, 19f); lineTo(4f, 19f); close()
                moveTo(7.5f, 7.5f); lineTo(8.5f, 7.5f)
                moveTo(7.5f, 16.5f); lineTo(8.5f, 16.5f)
            }
        }
    }

    val Bluetooth: ImageVector by lazy {
        icon("Bluetooth") {
            path(
                stroke = Fill,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(7f, 7.5f); lineTo(17f, 16.5f); lineTo(12f, 21f)
                lineTo(12f, 3f); lineTo(17f, 7.5f); lineTo(7f, 16.5f)
            }
        }
    }

    val Shield: ImageVector by lazy {
        icon("Shield") {
            path(
                stroke = Fill,
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 3f); lineTo(19f, 6f); lineTo(19f, 11.5f)
                curveTo(19f, 16f, 15.9f, 19.6f, 12f, 21f)
                curveTo(8.1f, 19.6f, 5f, 16f, 5f, 11.5f)
                lineTo(5f, 6f); close()
                moveTo(9.5f, 12f); lineTo(11.3f, 13.8f); lineTo(14.8f, 10f)
            }
        }
    }
}
