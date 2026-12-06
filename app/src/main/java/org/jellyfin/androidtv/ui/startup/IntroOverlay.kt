package org.jellyfin.androidtv.ui.startup

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.media.MediaPlayer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import kotlinx.coroutines.CompletableDeferred
import org.jellyfin.androidtv.R
import timber.log.Timber
import kotlin.math.hypot

/**
 * Sven: JellyPhoenixz startup intro, about 2.2 seconds, only on a fresh app start.
 *
 *  0.2 s  fade to black
 *  0.5 s  "JellyPhoenixz" fades in (the P is the logo)
 *  0.2 s  hold
 *  0.3 s  the text fades out except the P logo; a soft whoosh starts
 *  0.8 s  the P grows until the blob covers the screen; from about 80% coverage it fades out
 *  then   the home screen fades in (200 ms activity transition)
 *
 * Any key skips it. It can be turned off in Settings > Customization.
 */
object IntroOverlay {
	// geometry of sven_intro_text / sven_intro_mark (same viewport)
	private const val VIEWPORT_WIDTH = 237f
	private const val VIEWPORT_HEIGHT = 72f
	private const val BLOB_X = 93.92f
	private const val BLOB_Y = 34.36f
	private const val BLOB_SIZE = 6.4f

	private var played = false
	private var finished = CompletableDeferred<Unit>().also { it.complete(Unit) }

	/** Suspends until the intro has finished (returns at once when no intro is playing). */
	suspend fun awaitDone() = finished.await()

	fun maybePlay(activity: Activity, root: ViewGroup, enabled: Boolean) {
		if (played) return
		played = true
		if (!enabled) return

		val done = CompletableDeferred<Unit>()
		finished = done

		val metrics = activity.resources.displayMetrics
		val screenW = metrics.widthPixels.toFloat()
		val screenH = metrics.heightPixels.toFloat()
		val logoW = screenW * 0.5f
		val logoH = logoW * VIEWPORT_HEIGHT / VIEWPORT_WIDTH
		val unit = logoW / VIEWPORT_WIDTH

		val overlay = FrameLayout(activity).apply {
			setBackgroundColor(Color.BLACK)
			alpha = 0f
			isFocusable = true
			isFocusableInTouchMode = true
			translationZ = 1000f
		}
		val textView = ImageView(activity).apply {
			setImageResource(R.drawable.sven_intro_text)
			alpha = 0f
		}
		val markView = ImageView(activity).apply {
			setImageResource(R.drawable.sven_intro_mark)
			alpha = 0f
			pivotX = BLOB_X * unit
			pivotY = BLOB_Y * unit
		}
		val params = { FrameLayout.LayoutParams(logoW.toInt(), logoH.toInt(), Gravity.CENTER) }
		overlay.addView(textView, params())
		overlay.addView(markView, params())
		root.addView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		overlay.requestFocus()

		// scale at which the blob covers the whole screen (with margin)
		val blobPx = BLOB_SIZE * unit
		val coverScale = hypot(screenW, screenH) * 1.3f / blobPx

		var player: MediaPlayer? = null
		val whoosh = ValueAnimator.ofFloat(0f, 1f).apply {
			duration = 1
			addListener(object : AnimatorListenerAdapter() {
				override fun onAnimationStart(animation: Animator) {
					player = runCatching {
						MediaPlayer.create(activity, R.raw.sven_intro_whoosh)?.apply {
							setVolume(0.7f, 0.7f)
							setOnCompletionListener { it.release() }
							start()
						}
					}.onFailure { Timber.w(it, "Intro: whoosh failed") }.getOrNull()
				}
			})
		}

		val fadeToBlack = ObjectAnimator.ofFloat(overlay, View.ALPHA, 0f, 1f).setDuration(200)
		val textIn = AnimatorSet().apply {
			playTogether(
				ObjectAnimator.ofFloat(textView, View.ALPHA, 0f, 1f),
				ObjectAnimator.ofFloat(markView, View.ALPHA, 0f, 1f),
			)
			duration = 500
		}
		val textOut = AnimatorSet().apply {
			playTogether(ObjectAnimator.ofFloat(textView, View.ALPHA, 1f, 0f), whoosh)
			duration = 300
			startDelay = 200 // hold
		}
		val grow = AnimatorSet().apply {
			val accelerate = AccelerateInterpolator(2.2f)
			val scaleX = ObjectAnimator.ofFloat(markView, View.SCALE_X, 1f, coverScale).setDuration(800)
			val scaleY = ObjectAnimator.ofFloat(markView, View.SCALE_Y, 1f, coverScale).setDuration(800)
			scaleX.interpolator = accelerate
			scaleY.interpolator = accelerate
			// fade out over the last part of the growth (from about 80% coverage)
			val fade = ObjectAnimator.ofFloat(markView, View.ALPHA, 1f, 0f).setDuration(240)
			fade.startDelay = 560
			fade.interpolator = LinearInterpolator()
			playTogether(scaleX, scaleY, fade)
		}

		val all = AnimatorSet().apply { playSequentially(fadeToBlack, textIn, textOut, grow) }

		fun finish() {
			if (done.isCompleted) return
			markView.alpha = 0f
			textView.alpha = 0f
			done.complete(Unit)
			// when the app does not move on by itself (for example the login screen), reveal this screen
			overlay.postDelayed({
				if (activity.isFinishing) return@postDelayed
				overlay.animate().alpha(0f).setDuration(200).withEndAction { root.removeView(overlay) }.start()
			}, 600)
		}

		all.addListener(object : AnimatorListenerAdapter() {
			override fun onAnimationEnd(animation: Animator) = finish()
		})

		// any key skips the intro
		overlay.setOnKeyListener { _, _, _ ->
			all.cancel()
			runCatching { player?.stop() }
			finish()
			true
		}

		all.start()
	}
}
