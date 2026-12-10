package cl.srplex.fotos

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation
import com.bumptech.glide.load.resource.bitmap.TransformationUtils
import java.security.MessageDigest

/** Recorta la imagen en un óvalo del tamaño del cuadro (un poco más alto que ancho para las caras). */
class Ovalado : BitmapTransformation() {
    override fun transform(pool: BitmapPool, original: Bitmap, ancho: Int, alto: Int): Bitmap {
        val recortada = TransformationUtils.centerCrop(pool, original, ancho, alto)
        val salida = pool.get(ancho, alto, Bitmap.Config.ARGB_8888)
        salida.setHasAlpha(true)
        salida.eraseColor(0)
        val pincel = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(recortada, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        Canvas(salida).drawOval(RectF(0f, 0f, ancho.toFloat(), alto.toFloat()), pincel)
        return salida
    }

    override fun updateDiskCacheKey(md: MessageDigest) { md.update(ID.toByteArray()) }
    override fun equals(other: Any?) = other is Ovalado
    override fun hashCode() = ID.hashCode()

    companion object { private const val ID = "cl.srplex.fotos.Ovalado.v1" }
}
