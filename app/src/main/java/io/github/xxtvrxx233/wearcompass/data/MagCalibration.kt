package io.github.xxtvrxx233.wearcompass.data

import android.content.Context
import android.util.Log
import kotlin.math.abs
import kotlin.math.sqrt

data class MagCalibrationResult(
    val offsetX: Float,
    val offsetY: Float,
    val offsetZ: Float,
    val strength: Float,
    val coverage: Float,
)

class MagCalibrationStore(context: Context) {

    private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var offsetX: Float = preferences.getFloat(KEY_OFFSET_X, 0f)
        private set

    var offsetY: Float = preferences.getFloat(KEY_OFFSET_Y, 0f)
        private set

    var offsetZ: Float = preferences.getFloat(KEY_OFFSET_Z, 0f)
        private set

    var expectedStrength: Float = preferences.getFloat(KEY_STRENGTH, 0f)
        private set

    val hasCalibration: Boolean
        get() = expectedStrength > 0f

    fun apply(x: Float, y: Float, z: Float): FloatArray =
        floatArrayOf(x - offsetX, y - offsetY, z - offsetZ)

    fun save(result: MagCalibrationResult) {
        offsetX = result.offsetX
        offsetY = result.offsetY
        offsetZ = result.offsetZ
        expectedStrength = result.strength
        preferences.edit()
            .putFloat(KEY_OFFSET_X, result.offsetX)
            .putFloat(KEY_OFFSET_Y, result.offsetY)
            .putFloat(KEY_OFFSET_Z, result.offsetZ)
            .putFloat(KEY_STRENGTH, result.strength)
            .apply()
    }

    fun clear() {
        offsetX = 0f
        offsetY = 0f
        offsetZ = 0f
        expectedStrength = 0f
        preferences.edit()
            .remove(KEY_OFFSET_X)
            .remove(KEY_OFFSET_Y)
            .remove(KEY_OFFSET_Z)
            .remove(KEY_STRENGTH)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "wear_compass"
        const val KEY_OFFSET_X = "mag_offset_x"
        const val KEY_OFFSET_Y = "mag_offset_y"
        const val KEY_OFFSET_Z = "mag_offset_z"
        const val KEY_STRENGTH = "mag_strength"
    }
}

class MagCalibrationSampler {

    private val xs = ArrayList<Float>(MAX_SAMPLES)
    private val ys = ArrayList<Float>(MAX_SAMPLES)
    private val zs = ArrayList<Float>(MAX_SAMPLES)
    private val lastUnit = FloatArray(3)
    private var hasLastUnit = false

    val count: Int
        get() = xs.size

    private val spanX: Float
        get() = (xs.maxOrNull() ?: 0f) - (xs.minOrNull() ?: 0f)

    private val spanY: Float
        get() = (ys.maxOrNull() ?: 0f) - (ys.minOrNull() ?: 0f)

    private val spanZ: Float
        get() = (zs.maxOrNull() ?: 0f) - (zs.minOrNull() ?: 0f)

    private val coverage: Float
        get() {
            if (count < 2) return 0f
            val radius = (maxOf(spanX, spanY, spanZ) / 2f).coerceAtLeast(0f)
            if (radius <= 0f) return 0f
            return (minOf(spanX, spanY, spanZ) / (radius * MIN_SPAN_RATIO)).coerceIn(0f, 1f)
        }

    val ready: Boolean
        get() = count >= MIN_SAMPLES && coverage >= 1f

    val needsFlip: Boolean
        get() = count >= MIN_SAMPLES && coverage < 1f

    val progress: Float
        get() {
            val samplePart = (count.toFloat() / MIN_SAMPLES).coerceIn(0f, 1f)
            return (samplePart * 0.4f + coverage * 0.6f).coerceIn(0f, 1f)
        }

    fun reset() {
        xs.clear()
        ys.clear()
        zs.clear()
        hasLastUnit = false
    }

    fun add(x: Float, y: Float, z: Float) {
        if (count >= MAX_SAMPLES) return
        val strength = sqrt(x * x + y * y + z * z)
        if (strength <= 0f) return

        val ux = x / strength
        val uy = y / strength
        val uz = z / strength
        if (hasLastUnit) {
            val dot = ux * lastUnit[0] + uy * lastUnit[1] + uz * lastUnit[2]
            if (dot > MIN_DIRECTION_DOT) return
        }
        lastUnit[0] = ux
        lastUnit[1] = uy
        lastUnit[2] = uz
        hasLastUnit = true

        xs.add(x)
        ys.add(y)
        zs.add(z)
    }

    fun fit(): MagCalibrationResult? {
        if (!ready) return null
        val n = count.toDouble()
        val matrix = Array(4) { DoubleArray(4) }
        val vector = DoubleArray(4)

        for (i in 0 until count) {
            val x = xs[i].toDouble()
            val y = ys[i].toDouble()
            val z = zs[i].toDouble()
            val row = doubleArrayOf(2.0 * x, 2.0 * y, 2.0 * z, 1.0)
            val rhs = x * x + y * y + z * z
            for (r in 0..3) {
                vector[r] += row[r] * rhs
                for (c in 0..3) matrix[r][c] += row[r] * row[c]
            }
        }

        val solution = solve(matrix, vector) ?: run {
            Log.d(TAG, "fit rejected: singular matrix, n=$count")
            return null
        }
        val cx = solution[0].toFloat()
        val cy = solution[1].toFloat()
        val cz = solution[2].toFloat()
        val radiusSquared = (solution[3] + cx * cx + cy * cy + cz * cz).toFloat()
        if (radiusSquared <= 0f) return null
        val radius = sqrt(radiusSquared)

        if (!cx.isFinite() || !cy.isFinite() || !cz.isFinite() || !radius.isFinite()) {
            Log.d(TAG, "fit rejected: non-finite solution")
            return null
        }
        if (radius < MIN_PLAUSIBLE_STRENGTH || radius > MAX_PLAUSIBLE_STRENGTH) {
            Log.d(TAG, "fit rejected: radius=%.1f centre=(%.1f,%.1f,%.1f)".format(radius, cx, cy, cz))
            return null
        }

        var residualSquared = 0.0
        for (i in 0 until count) {
            val dx = xs[i] - cx
            val dy = ys[i] - cy
            val dz = zs[i] - cz
            val distance = sqrt(dx * dx + dy * dy + dz * dz) - radius
            residualSquared += distance.toDouble() * distance
        }
        val rms = sqrt(residualSquared / count)
        if (rms > radius * MAX_RESIDUAL_RATIO) {
            Log.d(TAG, "fit rejected: rms=%.2f limit=%.2f radius=%.1f".format(rms, radius * MAX_RESIDUAL_RATIO, radius))
            return null
        }

        val spanX = (xs.maxOrNull() ?: 0f) - (xs.minOrNull() ?: 0f)
        val spanY = (ys.maxOrNull() ?: 0f) - (ys.minOrNull() ?: 0f)
        val spanZ = (zs.maxOrNull() ?: 0f) - (zs.minOrNull() ?: 0f)
        val minimumSpan = radius * MIN_SPAN_RATIO
        if (spanX < minimumSpan || spanY < minimumSpan || spanZ < minimumSpan) {
            Log.d(
                TAG,
                "fit rejected: span=(%.1f,%.1f,%.1f) need=%.1f".format(spanX, spanY, spanZ, minimumSpan),
            )
            return null
        }

        return MagCalibrationResult(cx, cy, cz, radius, coverage.coerceIn(0f, 1f))
    }

    private fun solve(matrix: Array<DoubleArray>, vector: DoubleArray): DoubleArray? {
        val n = matrix.size
        val a = Array(n) { i -> DoubleArray(n + 1) { j -> if (j < n) matrix[i][j] else vector[i] } }

        for (col in 0 until n) {
            var pivot = col
            for (row in col + 1 until n) {
                if (abs(a[row][col]) > abs(a[pivot][col])) pivot = row
            }
            if (abs(a[pivot][col]) < 1e-9) return null
            if (pivot != col) {
                val temp = a[col]
                a[col] = a[pivot]
                a[pivot] = temp
            }
            val pivotValue = a[col][col]
            for (j in col..n) a[col][j] /= pivotValue
            for (row in 0 until n) {
                if (row == col) continue
                val factor = a[row][col]
                if (factor == 0.0) continue
                for (j in col..n) a[row][j] -= factor * a[col][j]
            }
        }

        return DoubleArray(n) { a[it][n] }
    }

    private companion object {
        const val MAX_SAMPLES = 600
        const val TAG = "MagCalibration"
        const val MIN_SAMPLES = 150
        const val MIN_DIRECTION_DOT = 0.9994f
        const val MAX_RESIDUAL_RATIO = 0.18f
        const val MIN_SPAN_RATIO = 1.2f
        const val MIN_PLAUSIBLE_STRENGTH = 15f
        const val MAX_PLAUSIBLE_STRENGTH = 200f
    }
}
