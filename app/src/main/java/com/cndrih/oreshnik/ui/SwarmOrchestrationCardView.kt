package com.cndrih.oreshnik.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.cndrih.oreshnik.R
import com.cndrih.oreshnik.data.SwarmActivityEvent
import com.cndrih.oreshnik.data.SwarmAgentStatus
import com.cndrih.oreshnik.data.SwarmExecutionSnapshot
import com.cndrih.oreshnik.data.SwarmGroupExecution
import com.cndrih.oreshnik.data.SwarmGroupStatus
import com.cndrih.oreshnik.data.SwarmOrchestrationStatus
import com.google.android.material.card.MaterialCardView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Native Material card for real agent_swarm executions.
 * All counts, percentages and timeline entries are read from the persisted orchestration snapshot.
 */
class SwarmOrchestrationCardView(
    context: Context,
    private val snapshot: SwarmExecutionSnapshot,
    private val onViewAll: (List<SwarmActivityEvent>) -> Unit
) : LinearLayout(context) {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var startedLine: TextView
    private val ticker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || !::startedLine.isInitialized) return
            renderStartedLine()
            if (snapshot.status == SwarmOrchestrationStatus.RUNNING) handler.postDelayed(this, 1_000L)
        }
    }

    private val blue by lazy { ContextCompat.getColor(context, R.color.accent_blue) }
    private val primary by lazy { ContextCompat.getColor(context, R.color.text_primary) }
    private val secondary by lazy { ContextCompat.getColor(context, R.color.text_secondary) }
    private val surface by lazy { ContextCompat.getColor(context, R.color.assistant_message) }
    private val collaborationSurface by lazy { ContextCompat.getColor(context, R.color.swarm_panel_surface) }
    private val green by lazy { ContextCompat.getColor(context, R.color.swarm_success) }
    private val red by lazy { ContextCompat.getColor(context, R.color.swarm_error) }

    init {
        orientation = VERTICAL
        setPadding(dp(2), dp(2), dp(2), dp(8))
        buildCard()
        addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                handler.removeCallbacks(ticker)
                renderStartedLine()
                if (snapshot.status == SwarmOrchestrationStatus.RUNNING) handler.postDelayed(ticker, 1_000L)
            }

            override fun onViewDetachedFromWindow(view: View) {
                handler.removeCallbacks(ticker)
            }
        })
    }

    private fun buildCard() {
        val card = MaterialCardView(context).apply {
            radius = dp(20).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(surface)
            setContentPadding(0, 0, 0, 0)
            useCompatPadding = false
        }
        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        body.addView(buildHeader(), LayoutParams(-1, -2))
        startedLine = TextView(context).apply {
            textSize = 11f
            setTextColor(if (snapshot.status == SwarmOrchestrationStatus.RUNNING) green else secondary)
            setPadding(dp(42), dp(5), 0, dp(9))
            maxLines = 2
        }
        body.addView(startedLine, LayoutParams(-1, -2))
        renderStartedLine()

        body.addView(buildMetrics(), LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        body.addView(buildCollaboration(), LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        body.addView(buildActivity(), LayoutParams(-1, -2))

        card.addView(body, FrameLayout.LayoutParams(-1, -2))
        addView(card, LayoutParams(-1, -2))
    }

    private fun buildHeader(): View {
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(View(context).apply {
            setBackgroundColor(blue)
        }, LayoutParams(dp(4), dp(62)).apply { marginEnd = dp(10) })
        header.addView(SwarmIconView(context, "network", primary), LayoutParams(dp(42), dp(42)).apply {
            marginEnd = dp(10)
        })
        val titles = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titles.addView(TextView(context).apply {
            text = "AI Multi-Swarm Orchestration"
            textSize = 17f
            setTextColor(primary)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LayoutParams(-1, -2))
        titles.addView(TextView(context).apply {
            text = "Collaborative agents working together on your complex task"
            textSize = 11.5f
            setTextColor(secondary)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }, LayoutParams(-1, -2))
        header.addView(titles, LayoutParams(0, -2, 1f))
        header.addView(buildStatusPill(), LayoutParams(-2, -2).apply { marginStart = dp(6) })
        return header
    }

    private fun buildStatusPill(): View {
        val running = snapshot.status == SwarmOrchestrationStatus.RUNNING
        val label = when (snapshot.status) {
            SwarmOrchestrationStatus.IDLE -> "Idle"
            SwarmOrchestrationStatus.INITIALIZING -> "Preparing"
            SwarmOrchestrationStatus.RUNNING -> "Live"
            SwarmOrchestrationStatus.PAUSED -> "Paused"
            SwarmOrchestrationStatus.COMPLETED -> "Completed"
            SwarmOrchestrationStatus.FAILED -> "Failed"
        }
        val tint = when (snapshot.status) {
            SwarmOrchestrationStatus.RUNNING -> green
            SwarmOrchestrationStatus.FAILED -> red
            else -> secondary
        }
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedBackground(ContextCompat.getColor(context, R.color.swarm_status_surface), dp(20).toFloat())
            setPadding(dp(10), dp(6), dp(10), dp(6))
            addView(View(context).apply {
                setBackgroundColor(tint)
                background = ovalBackground(tint)
            }, LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) })
            addView(TextView(context).apply {
                text = label
                textSize = 12f
                setTextColor(if (running) blue else tint)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }, LayoutParams(-2, -2))
        }
    }

    private fun buildMetrics(): View {
        val panel = LinearLayout(context).apply {
            orientation = VERTICAL
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.swarm_tile_surface),
                dp(16).toFloat()
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val percent = snapshot.overallProgress
        val progressHeader = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val labels = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        labels.addView(TextView(context).apply {
            text = "Overall Progress"
            textSize = 13f
            setTextColor(primary)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LayoutParams(-1, -2))
        labels.addView(metricSubcaption(
            "${snapshot.completedAgentCount + snapshot.failedAgentCount} of ${snapshot.recruitedAgentCount} agents settled"
        ), LayoutParams(-1, -2).apply { topMargin = dp(2) })
        progressHeader.addView(labels, LayoutParams(0, -2, 1f))
        progressHeader.addView(TextView(context).apply {
            text = percent?.let { "$it%" } ?: "—"
            textSize = 22f
            setTextColor(blue)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }, LayoutParams(-2, -2))
        panel.addView(progressHeader, LayoutParams(-1, -2))

        panel.addView(
            ProgressTrackView(context, percent ?: 0, blue),
            LayoutParams(-1, dp(12)).apply {
                topMargin = dp(10)
                bottomMargin = dp(4)
            }
        )

        val stats = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        stats.addView(metricColumn(
            icon = "cube",
            value = snapshot.activeSwarmCount.toString(),
            label = "Active Swarms",
            detail = "${snapshot.swarms.size} recruited"
        ), LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        stats.addView(metricDivider(), LayoutParams(dp(1), dp(76)))
        val agentDetail = "${snapshot.activeAgentCount} active · ${snapshot.completedAgentCount} done · ${snapshot.failedAgentCount} failed · ${snapshot.waitingAgentCount} waiting"
        stats.addView(metricColumn(
            icon = "agents",
            value = snapshot.recruitedAgentCount.toString(),
            label = "Agents",
            detail = agentDetail
        ), LayoutParams(0, -2, 1.15f).apply { marginStart = dp(4); marginEnd = dp(4) })
        stats.addView(metricDivider(), LayoutParams(dp(1), dp(76)))
        val etaMillis = snapshot.estimatedRemainingMillis()
        val eta = when {
            snapshot.status == SwarmOrchestrationStatus.COMPLETED ||
                snapshot.status == SwarmOrchestrationStatus.FAILED -> "Finished"
            etaMillis == null -> "Estimating"
            etaMillis == 0L && snapshot.status == SwarmOrchestrationStatus.RUNNING -> "Finishing"
            etaMillis == 0L -> "Complete"
            else -> "~${formatDuration(etaMillis)}"
        }
        stats.addView(metricColumn(
            icon = "clock",
            value = eta,
            label = "Est. Time",
            detail = if (etaMillis == null) "Awaiting timing data" else "From observed runs"
        ), LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        panel.addView(stats, LayoutParams(-1, -2).apply { topMargin = dp(12) })
        return panel
    }

    private fun metricColumn(icon: String, value: String, label: String, detail: String): View =
        LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            addView(SwarmIconView(context, icon, primary), LayoutParams(dp(30), dp(30)))
            addView(TextView(context).apply {
                text = value
                textSize = if (value.length > 8) 11f else 18f
                setTextColor(primary)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }, LayoutParams(-1, -2))
            addView(metricCaption(label), LayoutParams(-1, -2))
            addView(metricSubcaption(detail), LayoutParams(-1, -2))
        }

    private fun metricDivider() = View(context).apply {
        setBackgroundColor(ContextCompat.getColor(context, R.color.swarm_divider))
    }

    private fun metricCaption(value: String) = TextView(context).apply {
        text = value
        textSize = 11f
        setTextColor(primary)
        gravity = Gravity.CENTER
        maxLines = 2
    }

    private fun metricSubcaption(value: String) = TextView(context).apply {
        text = value
        textSize = 9f
        setTextColor(secondary)
        gravity = Gravity.CENTER
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun buildCollaboration(): View {
        val panel = LinearLayout(context).apply {
            orientation = VERTICAL
            background = roundedBackground(collaborationSurface, dp(16).toFloat())
            setPadding(dp(9), dp(9), dp(9), dp(10))
        }
        val title = TextView(context).apply {
            text = "Swarm Collaboration"
            textSize = 12f
            setTextColor(blue)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundedBackground(
                ContextCompat.getColor(context, R.color.swarm_chip_surface),
                dp(18).toFloat()
            )
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }
        panel.addView(title, LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER
            bottomMargin = dp(8)
        })

        if (snapshot.swarms.isEmpty()) {
            panel.addView(TextView(context).apply {
                text = "No specialist swarms were recruited"
                textSize = 11f
                setTextColor(secondary)
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, dp(12))
            }, LayoutParams(-1, -2))
        } else {
            val cards = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.TOP
            }
            if (snapshot.swarms.size <= 3) {
                snapshot.swarms.forEach { swarm ->
                    cards.addView(buildSwarmTile(swarm), LayoutParams(0, -2, 1f).apply {
                        marginStart = dp(3)
                        marginEnd = dp(3)
                    })
                }
                panel.addView(cards, LayoutParams(-1, -2))
            } else {
                snapshot.swarms.forEach { swarm ->
                    cards.addView(buildSwarmTile(swarm), LayoutParams(dp(116), -2).apply {
                        marginStart = dp(3)
                        marginEnd = dp(3)
                    })
                }
                val scroll = HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    clipToPadding = false
                    setPadding(0, 0, dp(3), 0)
                    addView(cards, HorizontalScrollView.LayoutParams(-2, -2))
                }
                panel.addView(scroll, LayoutParams(-1, -2))
            }
        }
        return panel
    }

    private fun buildSwarmTile(swarm: SwarmGroupExecution): View {
        val members = snapshot.agents.filter { it.swarmId == swarm.id }
        val percent = snapshot.swarmProgress(swarm)
        val icon = when {
            swarm.name.contains("research", true) -> "research"
            swarm.name.contains("analysis", true) -> "analysis"
            swarm.name.contains("code", true) || swarm.name.contains("implement", true) -> "coding"
            swarm.name.contains("verify", true) || swarm.name.contains("test", true) -> "verification"
            else -> "swarm"
        }
        return LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = roundedBackground(ContextCompat.getColor(context, R.color.swarm_tile_surface), dp(14).toFloat())
            setPadding(dp(3), dp(7), dp(3), dp(7))
            addView(SwarmIconView(context, icon, primary), LayoutParams(dp(28), dp(28)).apply { bottomMargin = dp(3) })
            addView(TextView(context).apply {
                text = if (swarm.name.endsWith("Swarm", true)) swarm.name else "${swarm.name} Swarm"
                textSize = 9f
                setTextColor(primary)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LayoutParams(-1, dp(27)))
            addView(TextView(context).apply {
                text = when (swarm.status) {
                    SwarmGroupStatus.WAITING -> "${members.size} agents · Waiting"
                    SwarmGroupStatus.RUNNING -> "${members.size} agents · Active"
                    SwarmGroupStatus.COMPLETED -> "${members.size} agents · Done"
                    SwarmGroupStatus.FAILED -> "${members.size} agents · Failed"
                }
                textSize = 8.5f
                setTextColor(secondary)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LayoutParams(-1, -2).apply { topMargin = dp(2) })
            addView(TextView(context).apply {
                text = swarm.startedAt?.let { "Started ${formatClock(it)}" } ?: when (swarm.status) {
                    SwarmGroupStatus.WAITING -> "Waiting to start"
                    SwarmGroupStatus.FAILED -> "Did not start"
                    else -> "Start time unavailable"
                }
                textSize = 8f
                setTextColor(if (swarm.status == SwarmGroupStatus.RUNNING) green else secondary)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(1), 0, 0)
            }, LayoutParams(-1, -2))
            addView(ProgressTrackView(context, percent, blue), LayoutParams(-1, dp(6)).apply {
                topMargin = dp(6)
                bottomMargin = dp(3)
            })
            addView(TextView(context).apply {
                text = "$percent%"
                textSize = 10f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(primary)
                gravity = Gravity.END
            }, LayoutParams(-1, -2))
        }
    }

    private fun buildActivity(): View {
        val section = LinearLayout(context).apply { orientation = VERTICAL }
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(context).apply {
            text = "∿"
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(blue)
            gravity = Gravity.CENTER
        }, LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) })
        header.addView(TextView(context).apply {
            text = "Live Activity"
            textSize = 14f
            setTextColor(primary)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LayoutParams(0, -2, 1f))
        header.addView(TextView(context).apply {
            text = "View All →"
            textSize = 12f
            setTextColor(blue)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(8), dp(6), dp(2), dp(6))
            setOnClickListener { onViewAll(snapshot.liveActivityEvents) }
        }, LayoutParams(-2, -2))
        section.addView(header, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        val events = LinearLayout(context).apply { orientation = VERTICAL }
        val visibleEvents = snapshot.liveActivityEvents.takeLast(4).asReversed()
        visibleEvents.forEachIndexed { index, event ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(25)
            }
            val marker = FrameLayout(context)
            if (index < visibleEvents.lastIndex) {
                marker.addView(View(context).apply { setBackgroundColor(ContextCompat.getColor(context, R.color.swarm_timeline_line)) },
                    FrameLayout.LayoutParams(dp(1), dp(26), Gravity.CENTER))
            }
            marker.addView(View(context).apply { background = ovalBackground(blue) },
                FrameLayout.LayoutParams(dp(7), dp(7), Gravity.CENTER))
            row.addView(marker, LayoutParams(dp(18), dp(25)))
            row.addView(TextView(context).apply {
                text = formatClock(event.at)
                textSize = 10f
                setTextColor(secondary)
                maxLines = 1
            }, LayoutParams(dp(65), -2))
            row.addView(TextView(context).apply {
                text = event.message
                textSize = 10.5f
                setTextColor(primary)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LayoutParams(0, -2, 1f))
            events.addView(row, LayoutParams(-1, -2))
        }
        if (visibleEvents.isEmpty()) {
            events.addView(TextView(context).apply {
                text = "Waiting for actual swarm execution events…"
                textSize = 11f
                setTextColor(secondary)
                setPadding(dp(18), dp(6), 0, dp(4))
            }, LayoutParams(-1, -2))
        }
        section.addView(events, LayoutParams(-1, -2))
        return section
    }

    private fun renderStartedLine() {
        if (!::startedLine.isInitialized) return
        val start = snapshot.orchestrationStartedAt
        if (start == null) {
            startedLine.text = when (snapshot.status) {
                SwarmOrchestrationStatus.INITIALIZING -> "Preparing agents · Start time appears when the first agent begins"
                SwarmOrchestrationStatus.FAILED -> "Swarm execution failed before an agent started"
                else -> "Waiting for the first subagent to start"
            }
            return
        }
        val started = "Started at ${formatClock(start)}"
        val elapsed = formatDuration(elapsedDurationMillis())
        val tail = if (snapshot.orchestrationCompletedAt != null) {
            "Finished at ${formatClock(snapshot.orchestrationCompletedAt)} · Ran for $elapsed"
        } else {
            "Running for $elapsed"
        }
        startedLine.text = if (snapshot.status == SwarmOrchestrationStatus.RUNNING) {
            "● Live · $started · $tail"
        } else {
            "$started · $tail"
        }
        startedLine.setTextColor(if (snapshot.status == SwarmOrchestrationStatus.RUNNING) green else secondary)
    }

    private fun elapsedDurationMillis(): Long {
        val currentElapsed = SystemClock.elapsedRealtime()
        val currentEpoch = System.currentTimeMillis()
        return snapshot.elapsedDurationMillis(
            nowElapsedRealtime = currentElapsed,
            nowEpochMillis = currentEpoch,
            currentBootTimeEpoch = currentEpoch - currentElapsed
        )
    }

    private fun formatClock(timestamp: Long): String =
        SimpleDateFormat("h:mm:ss a", Locale.getDefault()).format(Date(timestamp))

    private fun formatDuration(milliseconds: Long): String {
        val total = (milliseconds.coerceAtLeast(0L) / 1_000L)
        val hours = total / 3_600L
        val minutes = (total % 3_600L) / 60L
        val seconds = total % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun roundedBackground(color: Int, radius: Float) =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
        }

    private fun ovalBackground(color: Int) =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(color)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)
}

private class ProgressRingView(context: Context, private val percent: Int) : View(context) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(9).toFloat()
        color = ContextCompat.getColor(context, R.color.swarm_progress_track)
    }
    private val progress = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(9).toFloat()
        color = ContextCompat.getColor(context, R.color.accent_blue)
    }
    private val bounds = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val inset = dp(8).toFloat()
        bounds.set(inset, inset, width - inset, height - inset)
        canvas.drawArc(bounds, -90f, 360f, false, track)
        canvas.drawArc(bounds, -90f, 360f * percent.coerceIn(0, 100) / 100f, false, progress)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)
}

private class ProgressTrackView(context: Context, private val percent: Int, color: Int) : View(context) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = ContextCompat.getColor(context, R.color.swarm_progress_track)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    override fun onDraw(canvas: Canvas) {
        val radius = height / 2f
        val bounds = RectF(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(bounds, radius, radius, track)
        bounds.right = width * percent.coerceIn(0, 100) / 100f
        canvas.drawRoundRect(bounds, radius, radius, fill)
    }
}

/** Small monochrome outline glyphs matching the approved Variant 8 treatment. */
private class SwarmIconView(context: Context, private val kind: String, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.1f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val save = canvas.save()
        val side = minOf(width, height).toFloat()
        val pad = side * 0.13f
        canvas.translate((width - side) / 2f, (height - side) / 2f)
        canvas.scale((side - pad * 2) / 48f, (side - pad * 2) / 48f)
        canvas.translate(pad, pad)
        when (kind) {
            "network" -> drawNetwork(canvas)
            "research" -> {
                canvas.drawCircle(20f, 20f, 12f, paint)
                canvas.drawLine(29f, 29f, 42f, 42f, paint)
            }
            "analysis" -> {
                canvas.drawLine(7f, 40f, 7f, 32f, paint)
                canvas.drawLine(18f, 40f, 18f, 22f, paint)
                canvas.drawLine(29f, 40f, 29f, 13f, paint)
                canvas.drawLine(40f, 40f, 40f, 4f, paint)
                canvas.drawLine(4f, 42f, 44f, 42f, paint)
            }
            "coding" -> {
                canvas.drawLine(18f, 10f, 6f, 24f, paint)
                canvas.drawLine(6f, 24f, 18f, 38f, paint)
                canvas.drawLine(30f, 10f, 42f, 24f, paint)
                canvas.drawLine(42f, 24f, 30f, 38f, paint)
                canvas.drawLine(28f, 7f, 20f, 41f, paint)
            }
            "verification" -> {
                val path = Path().apply {
                    moveTo(24f, 4f); lineTo(41f, 10f); lineTo(39f, 29f)
                    lineTo(24f, 43f); lineTo(9f, 29f); lineTo(7f, 10f); close()
                }
                canvas.drawPath(path, paint)
                canvas.drawLine(15f, 23f, 22f, 30f, paint)
                canvas.drawLine(22f, 30f, 34f, 17f, paint)
            }
            "clock" -> {
                canvas.drawCircle(24f, 24f, 19f, paint)
                canvas.drawLine(24f, 24f, 24f, 11f, paint)
                canvas.drawLine(24f, 24f, 34f, 29f, paint)
            }
            "agents" -> {
                canvas.drawCircle(24f, 13f, 6f, paint)
                canvas.drawCircle(10f, 18f, 5f, paint)
                canvas.drawCircle(38f, 18f, 5f, paint)
                canvas.drawArc(RectF(14f, 23f, 34f, 43f), 180f, 180f, false, paint)
                canvas.drawArc(RectF(0f, 27f, 20f, 44f), 180f, 180f, false, paint)
                canvas.drawArc(RectF(28f, 27f, 48f, 44f), 180f, 180f, false, paint)
            }
            "cube" -> drawCubes(canvas)
            else -> drawNetwork(canvas)
        }
        canvas.restoreToCount(save)
    }

    private fun drawNetwork(canvas: Canvas) {
        val nodes = listOf(
            24f to 24f, 24f to 5f, 41f to 15f, 41f to 34f, 24f to 43f, 7f to 34f, 7f to 15f
        )
        for (index in 1 until nodes.size) {
            canvas.drawLine(nodes[0].first, nodes[0].second, nodes[index].first, nodes[index].second, paint)
        }
        nodes.forEachIndexed { index, point ->
            canvas.drawCircle(point.first, point.second, if (index == 0) 4f else 3.4f, paint)
        }
    }

    private fun drawCubes(canvas: Canvas) {
        val path = Path().apply {
            moveTo(24f, 3f); lineTo(36f, 10f); lineTo(24f, 17f); lineTo(12f, 10f); close()
            moveTo(12f, 10f); lineTo(12f, 24f); lineTo(24f, 31f); lineTo(24f, 17f)
            moveTo(36f, 10f); lineTo(36f, 24f); lineTo(24f, 31f)
            moveTo(10f, 25f); lineTo(22f, 32f); lineTo(10f, 39f); lineTo(2f, 34f); close()
            moveTo(2f, 34f); lineTo(2f, 45f); lineTo(10f, 49f); lineTo(10f, 39f)
            moveTo(22f, 32f); lineTo(22f, 43f); lineTo(10f, 49f)
            moveTo(38f, 25f); lineTo(46f, 30f); lineTo(38f, 35f); lineTo(30f, 30f); close()
            moveTo(30f, 30f); lineTo(30f, 42f); lineTo(38f, 47f); lineTo(38f, 35f)
            moveTo(46f, 30f); lineTo(46f, 42f); lineTo(38f, 47f)
        }
        canvas.drawPath(path, paint)
    }
}
