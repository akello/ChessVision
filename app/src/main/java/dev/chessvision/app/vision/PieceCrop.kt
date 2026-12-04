package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import kotlin.math.roundToInt

object PieceCrop {
    fun create(upright: Bitmap, fit: BoardFit, padding: Double = AutoCrop.PAD): Bitmap? {
        val rect = AutoCrop.padBox(BoardGeometry.boundingBox(fit.corners), pad = padding)
        val left = rect.x.roundToInt(); val top = rect.y.roundToInt()
        val width = (rect.x + rect.width).roundToInt() - left
        val height = (rect.y + rect.height).roundToInt() - top
        if (width !in 32..upright.width * 2 || height !in 32..upright.height * 2) return null
        return Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).also { crop ->
            Canvas(crop).apply { drawColor(Color.BLACK); drawBitmap(upright,-left.toFloat(),-top.toFloat(),null) }
        }
    }
}
