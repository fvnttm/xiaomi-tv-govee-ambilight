package local.ambilight

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.View

/**
 * Debug only. A still picture whose colour tells the line: red rises from top to bottom while green falls, so a
 * pixel read tells which line it came from. It shows which asked point an answer belongs to (scan-order checks, see README).
 *   am start -n local.ambilight.probe/local.ambilight.PatternActivity
 */
class PatternActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // no screensaver over it
        setContentView(Pattern(this))
    }

    private class Pattern(context: Context) : View(context) {
        private val paint = Paint()
        override fun onDraw(canvas: Canvas) {
            val h = height
            for (y in 0 until h) {
                val f = y.toFloat() / (h - 1)
                paint.color = Color.rgb((255 * f).toInt(), (255 * (1 - f)).toInt(), 96)
                canvas.drawRect(0f, y.toFloat(), width.toFloat(), y + 1f, paint)
            }
        }
    }
}
