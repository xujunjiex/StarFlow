package com.moe.starflow.manga.types

import java.util.Collections
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot

/** Immutable OCR evidence. No Android mutable Point/Rect and no Room/JSON cache fields. */
class SourceTextMember(val id: Int, points: List<Float>, val fontSize: Float, val direction: TextDirection) {
    val points: List<Float> = Collections.unmodifiableList(points.toList())
    val isReliable: Boolean get() {
        if (points.size != 8 || points.any { !it.isFinite() } || !fontSize.isFinite() || fontSize <= 0) return false
        val crosses = (0..3).map { i ->
            val j=(i+1)%4; val k=(i+2)%4
            (points[2*j]-points[2*i])*(points[2*k+1]-points[2*j+1])-
                (points[2*j+1]-points[2*i+1])*(points[2*k]-points[2*j])
        }
        return crosses.all { it > .01f } || crosses.all { it < -.01f }
    }
}

/** Complete DET roster, including empty/filtered REC members, shared by all groups of one run. */
class OcrSourceGeometry(val width: Int, val height: Int, members: List<SourceTextMember>,
                        val frameId: String = UUID.randomUUID().toString()) {
    val members: List<SourceTextMember> = Collections.unmodifiableList(members.toList())
    fun group(id: Int, memberIds: List<Int>) = OriginalTextGeometry(this,id,memberIds)

    companion object {
        fun fromBoxes(width: Int, height: Int, boxes: List<FloatArray>): OcrSourceGeometry =
            OcrSourceGeometry(width,height,boxes.mapIndexed { id,p ->
                val a=if(p.size==8) hypot(p[2]-p[0],p[3]-p[1]) else 0f
                val b=if(p.size==8) hypot(p[6]-p[0],p[7]-p[1]) else 0f
                SourceTextMember(id,p.toList(),minOf(a,b),
                    if(b>a*1.5f) TextDirection.VERTICAL_RL else TextDirection.HORIZONTAL)
            })
    }
}

class OriginalTextGeometry(val source: OcrSourceGeometry, val groupId: Int, memberIds: List<Int>) {
    val memberIds: List<Int> = Collections.unmodifiableList(memberIds.toList())
    val members: List<SourceTextMember> get() = source.members.filter { it.id in memberIds }
    val isReliable: Boolean get() = source.width>0 && source.height>0 && memberIds.isNotEmpty() &&
        memberIds.distinct().size==memberIds.size && members.size==memberIds.size && members.all { it.isReliable }
}

/** IDs are captured before recognition filtering; never infer identity from text or bounds. */
fun TextRegionGroup.originalGeometryFrom(source: OcrSourceGeometry): OriginalTextGeometry? {
    val ids = members.map { it.sourceMemberId ?: return null }
    return source.group(ids.minOrNull() ?: return null, ids)
}

/** Bind same-request native box objects before filtering; equal rectangles are not identities. */
fun captureOriginalGeometry(width:Int,height:Int,detected:List<FloatArray>,retained:List<FloatArray>):List<OriginalTextGeometry?> {
    val source=OcrSourceGeometry.fromBoxes(width,height,detected)
    val ids=java.util.IdentityHashMap<FloatArray,Int>()
    detected.forEachIndexed { i,box -> ids[box]=i }
    return retained.map { box -> ids[box]?.let { source.group(it,listOf(it)) } }
}
