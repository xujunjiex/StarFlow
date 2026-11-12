package com.moe.starflow.manga.render

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLegacyCanvas

/** Records renderer output while preserving the real Robolectric bitmap implementation. */
@Implements(Canvas::class)
class RecordingCanvasFixture:ShadowLegacyCanvas() {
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
    companion object {
        val texts=mutableListOf<String>()
        val textPaints=mutableListOf<TextPaint>()
        val textPositions=mutableListOf<TextPosition>()
        val operations=mutableListOf<String>()
        val backgrounds=mutableListOf<Background>()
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
}
