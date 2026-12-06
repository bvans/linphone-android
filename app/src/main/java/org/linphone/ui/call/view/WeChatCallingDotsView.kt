/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.ui.call.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos

/**
 * WeChat-style 3-dot flowing pulse indicator for incoming calls.
 */
class WeChatCallingDotsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val DOT_COUNT = 3
        private const val CYCLE_DURATION_MS = 1350L
        private const val MIN_ALPHA = 0.25f
        private const val MAX_ALPHA = 1.0f
        private const val MIN_SCALE = 0.82f
        private const val MAX_SCALE = 1.18f
        private val PHASE_OFFSETS = floatArrayOf(0f, 0.18f, 0.36f)
    }

    private val density = resources.displayMetrics.density
    private val baseRadiusPx = 3.2f * density
    private val dotSpacingPx = 14f * density

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private var phase = 0f
    private var animator: ValueAnimator? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = (dotSpacingPx * (DOT_COUNT - 1) + baseRadiusPx * 2f * MAX_SCALE + 8f * density).toInt()
        val desiredHeight = (baseRadiusPx * 2f * MAX_SCALE + 8f * density).toInt()
        val width = resolveSize(desiredWidth, widthMeasureSpec)
        val height = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val centerY = height / 2f
        val totalSpan = dotSpacingPx * (DOT_COUNT - 1)
        val startX = (width - totalSpan) / 2f

        for (i in 0 until DOT_COUNT) {
            var localPhase = phase - PHASE_OFFSETS[i]
            if (localPhase < 0f) localPhase += 1f

            // Smooth raised-cosine wave active during the first 60% of each cycle
            val pulse = if (localPhase < 0.6f) {
                val normalized = localPhase / 0.6f
                (0.5 - 0.5 * cos(2.0 * PI * normalized)).toFloat()
            } else {
                0f
            }

            val alpha = MIN_ALPHA + (MAX_ALPHA - MIN_ALPHA) * pulse
            val scale = MIN_SCALE + (MAX_SCALE - MIN_SCALE) * pulse
            dotPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(startX + i * dotSpacingPx, centerY, baseRadiusPx * scale, dotPaint)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) {
            startAnimationLoop()
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimationLoop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            startAnimationLoop()
        } else {
            stopAnimationLoop()
        }
    }

    private fun startAnimationLoop() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CYCLE_DURATION_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                phase = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimationLoop() {
        animator?.cancel()
        animator = null
    }
}
