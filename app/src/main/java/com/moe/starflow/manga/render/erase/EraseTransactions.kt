package com.moe.starflow.manga.render.erase

import com.moe.starflow.manga.types.TranslatedBubble
import kotlin.math.max
import kotlin.math.min

/** Shared OCR members, actual write overlaps and render merges are indivisible commit units. */
internal object EraseTransactions {
    fun sameInterior(a:ErasePlanEntry,b:ErasePlanEntry):Boolean {
        if(!a.accepted || !b.accepted)return false
        val ar=a.roi ?: return false;val br=b.roi ?: return false
        val ai=a.interior ?: return false;val bi=b.interior ?: return false
        for(y in max(ar.top,br.top) until min(ar.bottom,br.bottom)) for(x in max(ar.left,br.left) until min(ar.right,br.right))
            if(ai[(y-ar.top)*ar.width+x-ar.left].toInt()!=0 && bi[(y-br.top)*br.width+x-br.left].toInt()!=0)return true
        return false
    }
    fun groups(plan:ErasePagePlan,regions:List<TranslatedBubble>,renderGroups:List<List<Int>>,check:()->Unit):List<List<Int>> {
        val parent=IntArray(regions.size) { it }
        fun root(n:Int):Int { var i=n;while(parent[i]!=i){parent[i]=parent[parent[i]];i=parent[i]};return i }
        fun join(a:Int,b:Int){parent[root(a)]=root(b)}
        renderGroups.forEach { ids -> ids.drop(1).forEach { join(ids[0],it) } }
        for(a in plan.entries.indices) for(b in a+1 until plan.entries.size) {
            check()
            // 停用：物理内部/保护带连通不能绑定独立段落。
            // if(overlap(plan.entries[a],plan.entries[b]) || touches(plan.entries[a],regions[b]) || touches(plan.entries[b],regions[a])) join(a,b)
            val ag=regions[a].originalGeometry;val bg=regions[b].originalGeometry
            val shared=ag!=null && bg!=null && ag.source.frameId==bg.source.frameId && ag.memberIds.any { it in bg.memberIds }
            if(shared || overlap(plan.entries[a],plan.entries[b])) join(a,b)
        }
        return regions.indices.groupBy { root(it) }.values.toList()
    }

    /* 停用规则（保留备查）：物理内部、保护带或缺几何的排版框相交不再绑定独立段落。事务仍绑定共享 OCR 成员及实际写入相交。
    private fun overlap(a:ErasePlanEntry,b:ErasePlanEntry):Boolean {
        val ar=a.roi ?: return false;val br=b.roi ?: return false
        val ai=a.interior ?: return false;val bi=b.interior ?: return false
        val ap=a.protection;val bp=b.protection
        for(y in max(ar.top,br.top) until min(ar.bottom,br.bottom)) for(x in max(ar.left,br.left) until min(ar.right,br.right)) {
            val i=(y-ar.top)*ar.width+x-ar.left;val j=(y-br.top)*br.width+x-br.left
            if((ai[i].toInt()!=0 || (ap?.get(i)?.toInt() ?: 0)!=0) && (bi[j].toInt()!=0 || (bp?.get(j)?.toInt() ?: 0)!=0)) return true
        }
        return false
    }
    private fun touches(entry:ErasePlanEntry,region:TranslatedBubble):Boolean {
        val roi=entry.roi ?: return false;val mask=entry.interior ?: return false
        val members=region.originalGeometry?.takeIf { it.isReliable }?.members
        if(members==null) {
            // A layout rectangle may only veto erasure; it can never authorize a mask.
            val r=region.rect
            for(y in max(roi.top,r.top) until min(roi.bottom,r.bottom))
                for(x in max(roi.left,r.left) until min(roi.right,r.right))
                    if(mask[(y-roi.top)*roi.width+x-roi.left].toInt()!=0)return true
            return false
        }
        for(member in members) {
            val p=member.points;if(p.size!=8)continue
            val quad=BoundaryQuad(p.toFloatArray())
            val l=max(roi.left,kotlin.math.floor(p.filterIndexed { i,_ -> i%2==0 }.min()).toInt())
            val r=min(roi.right,kotlin.math.ceil(p.filterIndexed { i,_ -> i%2==0 }.max()).toInt())
            val t=max(roi.top,kotlin.math.floor(p.filterIndexed { i,_ -> i%2==1 }.min()).toInt())
            val b=min(roi.bottom,kotlin.math.ceil(p.filterIndexed { i,_ -> i%2==1 }.max()).toInt())
            for(y in t until b)for(x in l until r) {
                val i=(y-roi.top)*roi.width+x-roi.left
                if(mask[i].toInt()==0 || !BoundaryGeometry.contains(quad,x+.5f,y+.5f))continue
                val pixel=entry.sourcePixels?.get(i) ?: return true
                val bg=entry.backgroundColor
                val contrast=maxOf(kotlin.math.abs(((pixel ushr 16)and 255)-((bg ushr 16)and 255)),
                    kotlin.math.abs(((pixel ushr 8)and 255)-((bg ushr 8)and 255)),kotlin.math.abs((pixel and 255)-(bg and 255)))
                if(entry.protection?.get(i)?.toInt()!=1 && contrast>ErasePolicy.BACKGROUND_P95)return true
            }
        }
        return false
    }
    */
    private fun overlap(a:ErasePlanEntry,b:ErasePlanEntry):Boolean {
        val ar=a.roi ?: return false;val br=b.roi ?: return false
        val ai=a.textMask ?: return false;val bi=b.textMask ?: return false
        for(y in max(ar.top,br.top) until min(ar.bottom,br.bottom)) for(x in max(ar.left,br.left) until min(ar.right,br.right)) {
            val i=(y-ar.top)*ar.width+x-ar.left;val j=(y-br.top)*br.width+x-br.left
            if(ai[i].toInt()!=0 && bi[j].toInt()!=0) return true
        }
        return false
    }
}

/** 生产渲染已改为严格二选一（成功强制透明 `ERASED_NO_BG`，失败回退 `NOT_ERASED`）；`ERASED_NEEDS_BG` 与 [EraseReadability] 仅保留诊断与兼容符号。 */
internal enum class EraseDisplayState { NOT_ERASED, ERASED_NO_BG, ERASED_NEEDS_BG }
internal object EraseReadability {
    private fun composite(front:Int,back:Int):Int {
        val a=(front ushr 24)/255.0
        fun c(shift:Int)=((((front ushr shift)and 255)*a+((back ushr shift)and 255)*(1-a)).toInt())
        return 0xff000000.toInt() or (c(16)shl 16) or (c(8)shl 8) or c(0)
    }
    private fun lum(color:Int):Double {
        fun c(shift:Int):Double {val v=((color ushr shift)and 255)/255.0;return if(v<=.04045)v/12.92 else Math.pow((v+.055)/1.055,2.4)}
        return .2126*c(16)+.7152*c(8)+.0722*c(0)
    }
    fun contrast(text:Int,back:Int):Double {
        val a=lum(composite(text,back));val b=lum(back)
        return (maxOf(a,b)+.05)/(minOf(a,b)+.05)
    }
    private fun readable(text:Int,back:Int)=contrast(text,back)>=4.5
    /* 停用规则（保留备查）：对比度只决定是否绘制用户背景，不再因背景颜色/透明度不足而撤销擦除。
    fun decide(text:Int,background:Int,configuredBackground:Int):EraseDisplayState = when {
        readable(text,background)->EraseDisplayState.ERASED_NO_BG
        readable(text,composite(configuredBackground,background))->EraseDisplayState.ERASED_NEEDS_BG
        else->EraseDisplayState.NOT_ERASED
    }
    fun decidePixels(text:Int,backgrounds:IntArray,configuredBackground:Int):EraseDisplayState {
        if(backgrounds.isEmpty())return EraseDisplayState.NOT_ERASED
        var last=backgrounds[0];var verdict=decide(text,last,configuredBackground)
        var needsBackground=false
        for(color in backgrounds) {
            if(color!=last) { last=color;verdict=decide(text,color,configuredBackground) }
            if(verdict==EraseDisplayState.NOT_ERASED)return verdict
            if(verdict==EraseDisplayState.ERASED_NEEDS_BG)needsBackground=true
        }
        return if(needsBackground) EraseDisplayState.ERASED_NEEDS_BG else EraseDisplayState.ERASED_NO_BG
    }
    */
    fun decide(text:Int,background:Int):EraseDisplayState = when {
        readable(text,background)->EraseDisplayState.ERASED_NO_BG
        else->EraseDisplayState.ERASED_NEEDS_BG
    }
    fun decidePixels(text:Int,backgrounds:IntArray):EraseDisplayState {
        if(backgrounds.isEmpty())return EraseDisplayState.ERASED_NEEDS_BG
        var last=backgrounds[0];var verdict=decide(text,last)
        var needsBackground=false
        for(color in backgrounds) {
            if(color!=last) { last=color;verdict=decide(text,color) }
            if(verdict==EraseDisplayState.ERASED_NEEDS_BG)needsBackground=true
        }
        return if(needsBackground) EraseDisplayState.ERASED_NEEDS_BG else EraseDisplayState.ERASED_NO_BG
    }

    /** 根据已擦除区域的背景色列表，选取 WCAG 对比度更高的文字色（黑或白）。 */
    fun autoTextColor(backgrounds: List<Int>): Int {
        val opaque = backgrounds.filter { (it ushr 24) != 0 }
        if (opaque.isEmpty()) return android.graphics.Color.BLACK
        val blackMin = opaque.minOf { contrast(android.graphics.Color.BLACK, it) }
        val whiteMin = opaque.minOf { contrast(android.graphics.Color.WHITE, it) }
        return if (whiteMin > blackMin) android.graphics.Color.WHITE else android.graphics.Color.BLACK
    }
}
