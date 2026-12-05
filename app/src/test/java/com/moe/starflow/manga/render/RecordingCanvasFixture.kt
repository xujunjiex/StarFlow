package com.moe.starflow.manga.render

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLegacyCanvas

/** Records renderer output while preserving the real Robolectric bitmap implementation. */
@Implements(Canvas::class)
class RecordingCanvasFixture:ShadowLegacyCanvas() {
    private var saveDepth=0
    private var restoring=false
    data class TextPaint(val color:Int,val textSize:Float)
    data class TextPosition(val text:String,val x:Float,val baseline:Float)
    data class Background(val path:Path,val color:Int) {
        // Legacy graphics does not implement Region.setPath. Inspect its retained Path2D,
        // without pretending that drawPath rasterizes Android pixels on this JVM.
        fun covers(x:Int,y:Int):Boolean {
            val shape=org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(
                org.robolectric.shadow.api.Shadow.extract<Any>(path),"getJavaShape")
            return shape.javaClass.getMethod("contains",java.lang.Double.TYPE,java.lang.Double.TYPE)
                .invoke(shape,x+.5,y+.5) as Boolean
        }
    }
    data class RoundRectDraw(val rect: RectF, val rx: Float, val ry: Float, val color: Int, val hasBlurMask: Boolean)
    companion object {
        val texts=mutableListOf<String>()
        val textPaints=mutableListOf<TextPaint>()
        val textPositions=mutableListOf<TextPosition>()
        val translations=mutableListOf<Pair<Float,Float>>()
        val operations=mutableListOf<String>()
        val backgrounds=mutableListOf<Background>()
        val roundRects=mutableListOf<RoundRectDraw>()
        val clipOutPaths=mutableListOf<Path>()

        fun clear() {
            texts.clear()
            textPaints.clear()
            textPositions.clear()
            translations.clear()
            operations.clear()
            backgrounds.clear()
            roundRects.clear()
            clipOutPaths.clear()
        }
    }

    @Implementation public override fun translate(dx:Float,dy:Float) {
        if(saveDepth==1 && !restoring && translations.isNotEmpty()) {
            val previous=translations.last()
            translations[translations.lastIndex]=(previous.first+dx) to (previous.second+dy)
        }
        super.translate(dx,dy)
    }
    @Implementation public override fun save():Int {
        if(saveDepth==0)translations+=0f to 0f
        saveDepth++
        return super.save()
    }
    @Implementation public override fun restore() {
        saveDepth--
        super.restore()
    }
    @Implementation public override fun restoreToCount(count:Int) {
        restoring=true
        try { super.restoreToCount(count) } finally { saveDepth=count-1;restoring=false }
    }

    @Implementation public override fun drawText(text:String,x:Float,y:Float,paint:Paint) {
        texts+=text
        textPaints+=TextPaint(paint.color,paint.textSize)
        textPositions+=TextPosition(text,x,y)
        operations+="text"
        super.drawText(text,x,y,paint)
    }

    @Implementation public override fun drawRect(rect:Rect,paint:Paint) {
        operations+="background"
        backgrounds+=Background(Path().apply { addRect(rect.left.toFloat(),rect.top.toFloat(),rect.right.toFloat(),rect.bottom.toFloat(),Path.Direction.CW) },paint.color)
        super.drawRect(rect,paint)
    }

    @Implementation public override fun drawPath(path:Path,paint:Paint) {
        operations+="background"
        backgrounds+=Background(Path(path),paint.color)
        super.drawPath(path,paint)
    }

    @Implementation public override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) {
        operations += "halo"
        roundRects += RoundRectDraw(RectF(rect), rx, ry, paint.color, paint.maskFilter is BlurMaskFilter)
        super.drawRoundRect(rect, rx, ry, paint)
    }

    @Implementation fun clipOutPath(path: Path): Boolean {
        operations += "clipOutPath"
        clipOutPaths += Path(path)
        return true
    }
}
