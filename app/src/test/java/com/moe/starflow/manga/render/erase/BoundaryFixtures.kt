package com.moe.starflow.manga.render.erase

internal class BoundaryFixture(val w: Int = 220, val h: Int = 190, val background: Int = -1, val ink: Int = -16777216) {
    val pixels = IntArray(w * h) { 0xff888888.toInt() }
    fun box(l: Int, t: Int, r: Int, b: Int, color: Int) {
        for (y in t until b) for (x in l until r) pixels[y * w + x] = color
    }
    fun bubble(l: Int = 35, t: Int = 25, r: Int = 185, b: Int = 165, border: Int = 2) {
        box(l, t, r, b, ink)
        box(l + border, t + border, r - border, b - border, background)
    }
    fun quad(l: Float = 85f, t: Float = 65f, r: Float = 135f, b: Float = 125f) =
        BoundaryQuad(floatArrayOf(l, t, r, t, r, b, l, b))
    fun group(id: Int = 0, members: List<BoundaryQuad> = listOf(quad()), font: Float = 20f) =
        BoundaryGroup(id, members, font, "VERTICAL_RL", members.indices.toList())
    fun read(roi: BoundaryRoi): IntArray = IntArray(roi.area) { i -> pixels[(roi.top + i / roi.width) * w + roi.left + i % roi.width] }
    fun analyze(group: BoundaryGroup = group(), check: () -> Unit = {}): BoundaryPage =
        BubbleBoundaryAnalyzer.analyzePage(w, h, listOf(group), ::read, check)
}
