package maestro.orchestra

import maestro.Bounds
import maestro.Point

/**
 * `swipe: { from: <selector>, start: "x%,y%", end: "x%,y%" }`: the percentages are of the ELEMENT, not the
 * screen (artha run 47522555328: a stroke meant for a signature pad ended 1 pt past its edge, because
 * from+direction ends at a fixed fraction of the screen). Agreed with smithr 2026-12-05:
 *  - computed against the part of the element that is ON SCREEN, so a pad partly scrolled away still gets
 *    points that land on it; too little of it on screen is a red, never a swipe at nothing;
 *  - in the driver's own units (iOS points, Android pixels: the units the hierarchy's bounds are in);
 *  - 0% is the first unit inside and 100% the LAST unit inside, never the edge past it.
 */
internal object ElementSwipe {

    class TooLittleOnScreen(message: String) : RuntimeException(message)

    /** Less than this many units on screen in either direction is too little to swipe inside. */
    const val MIN_VISIBLE = 4

    fun points(bounds: Bounds, screenWidth: Int, screenHeight: Int, start: String, end: String, name: String): Pair<Point, Point> {
        val x0 = maxOf(bounds.x, 0)
        val y0 = maxOf(bounds.y, 0)
        val x1 = minOf(bounds.x + bounds.width, screenWidth)
        val y1 = minOf(bounds.y + bounds.height, screenHeight)
        val w = x1 - x0
        val h = y1 - y0
        if (w < MIN_VISIBLE || h < MIN_VISIBLE) {
            throw TooLittleOnScreen("Cannot swipe inside $name: only ${maxOf(w, 0)} x ${maxOf(h, 0)} of it is on screen (bounds $bounds, screen $screenWidth x $screenHeight). Nothing was swiped")
        }
        fun at(spec: String): Point {
            val (px, py) = parse(spec)
            return Point(x0 + (w - 1) * px / 100, y0 + (h - 1) * py / 100)
        }
        return at(start) to at(end)
    }

    /** "x%,y%" with each in 0..100. */
    fun parse(spec: String): Pair<Int, Int> {
        val parts = spec.split(",").map { it.trim() }
        require(parts.size == 2 && parts.all { it.endsWith("%") }) { "swipe inside an element: '$spec' must be \"x%,y%\"" }
        val nums = parts.map { it.removeSuffix("%").trim().toIntOrNull() }
        require(nums.all { it != null }) { "swipe inside an element: '$spec' must be \"x%,y%\" with whole numbers" }
        val (x, y) = nums.map { it!! }
        require(x in 0..100 && y in 0..100) { "swipe inside an element: '$spec' must be between 0% and 100%" }
        return x to y
    }
}
