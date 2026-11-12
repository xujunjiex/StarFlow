package com.moe.starflow.manga.render

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLegacyCanvas

/** Records renderer output while preserving the real Robolectric bitmap implementation. */
@Implements(Canvas::class)
class RecordingCanvasFixture:ShadowLegacyCanvas() {
    companion object { val texts=mutableListOf<String>();val operations=mutableListOf<String>() }

    @Implementation public override fun drawText(text:String,x:Float,y:Float,paint:Paint) {
        texts+=text
        operations+="text"
        super.drawText(text,x,y,paint)
    }

    @Implementation public override fun drawRect(rect:Rect,paint:Paint) {
        operations+="background"
        super.drawRect(rect,paint)
    }
}
