package za.co.driverprofit.assistant

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale

class OfferAccessibilityService : AccessibilityService() {
    private var overlay: TextView? = null
    private var lastOffer = ""
    private var lastCaptureAt = 0L
    private var captureInProgress = false
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val prefs = getSharedPreferences("driver_profit", MODE_PRIVATE)
        if (!prefs.getBoolean("reader_enabled", true)) {
            hideOverlay()
            return
        }
        val root = rootInActiveWindow
        val collected = StringBuilder()
        if (root != null) {
            collectText(root, collected)
            root.recycle()
        }
        val visibleText = collected.toString().trim()
        val parsed = if (visibleText.isNotBlank()) parseOffer(visibleText) else null
        if (parsed != null) {
            // Show the floating result even when details are incomplete; the overlay
            // will clearly say CHECK DETAILS rather than silently showing nothing.
            publishIfNew(visibleText, parsed)
        } else {
            captureScreenForOcr()
        }
    }

    private fun parseOffer(text: String): OfferParser.Offer? {
        val prefs = getSharedPreferences("driver_profit", MODE_PRIVATE)
        val offer = OfferParser.parse(text, prefs.getFloat("cost_per_km", 2.50f).toDouble()) ?: return null
        val preferred = try { org.json.JSONArray(prefs.getString("preferred_areas", "[]") ?: "[]") } catch (_: Exception) { org.json.JSONArray() }
        val restricted = try { org.json.JSONArray(prefs.getString("restricted_areas", "[]") ?: "[]") } catch (_: Exception) { org.json.JSONArray() }
        val content = text.lowercase(Locale.ROOT)
        val restrictedMatch = (0 until restricted.length()).map { restricted.optString(it).trim() }.firstOrNull { it.isNotEmpty() && content.contains(it.lowercase(Locale.ROOT)) }
        if (restrictedMatch != null) return offer.copy(decision = "AVOID AREA", reason = "Restricted area match: " + restrictedMatch + " • " + offer.reason, record = offer.record?.copy(decision = "AVOID AREA"))
        val preferredMatch = (0 until preferred.length()).map { preferred.optString(it).trim() }.firstOrNull { it.isNotEmpty() && content.contains(it.lowercase(Locale.ROOT)) }
        if (preferredMatch != null) return offer.copy(reason = "PREFERRED AREA: " + preferredMatch + " • " + offer.reason)
        return offer
    }

    private fun publishIfNew(sourceText: String, offer: OfferParser.Offer) {
        val key = sourceText.trim()
        if (key.isBlank() || key == lastOffer) return
        lastOffer = key
        offer.record?.let { TripHistory.add(this, it) }
        showOverlay(offer)
    }

    private fun captureScreenForOcr() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || captureInProgress) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCaptureAt < 1400L) return
        lastCaptureAt = now
        captureInProgress = true
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    var bitmap: Bitmap? = null
                    try {
                        val hardware = result.hardwareBuffer
                        val wrapped = Bitmap.wrapHardwareBuffer(hardware, result.colorSpace)
                        hardware.close()
                        bitmap = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        wrapped?.recycle()
                    } catch (_: Exception) {
                        bitmap = null
                    }
                    if (bitmap == null) {
                        captureInProgress = false
                        return
                    }
                    val capturedBitmap = bitmap
                    recognizer.process(InputImage.fromBitmap(capturedBitmap, 0))
                        .addOnSuccessListener { visionText ->
                            // Use the spatial colour around OCR route values: blue = pickup, green = passenger trip.
                            // Weak colour evidence is left unlabelled so the parser safely requests confirmation.
                            val text = annotateRouteLegs(capturedBitmap, visionText).trim()
                            if (text.isNotBlank()) {
                                val offer = parseOffer(text)
                                if (offer != null) {
                                    if (offer.decision == "CHECK DETAILS") showOverlay(offer)
                                    else publishIfNew("OCR:$text", offer)
                                }
                            }
                        }
                        .addOnCompleteListener {
                            capturedBitmap.recycle()
                            captureInProgress = false
                        }
                }

                override fun onFailure(errorCode: Int) {
                    captureInProgress = false
                }
            })
        } catch (_: Exception) {
            captureInProgress = false
        }
    }

    private fun annotateRouteLegs(bitmap: Bitmap, visionText: com.google.mlkit.vision.text.Text): String {
        return visionText.textBlocks.joinToString("\n") { block ->
            block.lines.joinToString("\n") { line ->
                val valueText = line.text
                val isRouteValue = Regex("\\d+(?:[.,]\\d+)?\\s?(?:km|kms|mi|min|mins|minutes)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(valueText)
                val bounds = line.boundingBox
                val visualLeg = if (isRouteValue && bounds != null) classifyRoutePill(bitmap, bounds) else "unknown"
                when (visualLeg) {
                    "pickup" -> "$valueText [BLUE PICKUP LEG]"
                    "trip" -> "$valueText [GREEN PASSENGER TRIP LEG]"
                    else -> valueText
                }
            }
        }
    }

    /**
     * Samples the ring around a route-value text line. A conservative threshold
     * avoids assigning a leg when the surrounding pixels are ambiguous.
     */
    private fun classifyRoutePill(bitmap: Bitmap, textBounds: Rect): String {
        val outer = Rect(textBounds).apply { inset(-22, -18) }
        val inner = Rect(textBounds).apply { inset(-4, -3) }
        outer.intersect(0, 0, bitmap.width, bitmap.height)
        if (outer.isEmpty) return "unknown"

        var blue = 0
        var green = 0
        var samples = 0
        val hsv = FloatArray(3)
        var y = outer.top
        while (y < outer.bottom) {
            var x = outer.left
            while (x < outer.right) {
                if (x < inner.left || x >= inner.right || y < inner.top || y >= inner.bottom) {
                    Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                    if (hsv[1] > 0.38f && hsv[2] > 0.35f) {
                        val hue = hsv[0]
                        if (hue in 190f..250f) blue++
                        if (hue in 78f..165f) green++
                    }
                    samples++
                }
                x += 2
            }
            y += 2
        }
        if (samples < 20) return "unknown"
        val dominant = maxOf(blue, green)
        val secondary = minOf(blue, green)
        if (dominant < 8 || dominant < secondary * 1.35) return "unknown"
        return if (blue > green) "pickup" else "trip"
    }

    private fun collectText(node: AccessibilityNodeInfo, out: StringBuilder) {
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.append(it).append('\n') }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.append(it).append('\n') }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                collectText(child, out)
                child.recycle()
            }
        }
    }

    private fun showOverlay(offer: OfferParser.Offer) {
        if (!android.provider.Settings.canDrawOverlays(this)) return
        if (!getSharedPreferences("driver_profit", MODE_PRIVATE).getBoolean("overlay_enabled", true)) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val label = TextView(this).apply {
            text = "IndAssistant OCR  •  ${offer.decision}\nFare: ${offer.fare}\n${offer.summary}\n${offer.reason}\nYou make the final decision"
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(24, 18, 24, 18)
            setBackgroundColor(when (offer.decision) {
                "ACCEPT" -> 0xEE16803C.toInt()
                "NEGOTIATE" -> 0xEEF2C94C.toInt()
                "DECLINE", "AVOID AREA" -> 0xEED32F2F.toInt()
                else -> 0xEE4B5563.toInt()
            })
            if (offer.decision == "NEGOTIATE") setTextColor(0xFF17202A.toInt())
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 12
            y = 120
        }
        try {
            hideOverlay()
            wm.addView(label, params)
            overlay = label
        } catch (_: Exception) { }
    }

    private fun hideOverlay() {
        val view = overlay ?: return
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view) } catch (_: Exception) { }
        overlay = null
    }

    override fun onInterrupt() { hideOverlay() }
    override fun onDestroy() {
        hideOverlay()
        recognizer.close()
        super.onDestroy()
    }
}

private object OfferParser {
    data class Offer(
        val fare: String,
        val summary: String,
        val decision: String,
        val reason: String,
        val record: TripRecord? = null
    )

    private val distanceRegex = Regex("(\\d+(?:[.,]\\d+)?)\\s?km", RegexOption.IGNORE_CASE)
    private val durationRegex = Regex("(\\d+(?:[.,]\\d+)?)\\s?(?:min|mins|minutes)", RegexOption.IGNORE_CASE)
    private val pickupWords = listOf("pickup", "pick-up", "to passenger", "approach", "driver to")
    private val tripWords = listOf("trip", "destination", "drop-off", "dropoff", "passenger ride", "ride distance", "to destination")

    private fun leg(line: String): String {
        val s = line.lowercase(Locale.ROOT)
        return when {
            pickupWords.any { s.contains(it) } -> "pickup"
            tripWords.any { s.contains(it) } -> "trip"
            else -> "unknown"
        }
    }

    fun parse(raw: String, costPerKm: Double): Offer? {
        val normalized = raw.replace(',', '.')
        val moneyMatch = Regex("(R\\s?\\d+(?:\\.\\d{1,2})?|\\d+(?:\\.\\d{1,2})?\\s?ZAR)", RegexOption.IGNORE_CASE).find(normalized)
            ?: return null
        val fareAmount = Regex("\\d+(?:\\.\\d{1,2})?").find(moneyMatch.value)?.value?.toDoubleOrNull() ?: return null

        var pickupKm: Double? = null
        var tripKm: Double? = null
        var pickupMin: Double? = null
        var tripMin: Double? = null
        val unknownDistances = mutableListOf<Double>()
        val unknownDurations = mutableListOf<Double>()

        normalized.lines().forEach { line ->
            val type = leg(line)
            distanceRegex.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let { value ->
                when (type) {
                    "pickup" -> pickupKm = value
                    "trip" -> tripKm = value
                    else -> unknownDistances.add(value)
                }
            }
            durationRegex.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let { value ->
                when (type) {
                    "pickup" -> pickupMin = value
                    "trip" -> tripMin = value
                    else -> unknownDurations.add(value)
                }
            }
        }

        // Never infer blue pickup vs green passenger-trip from OCR order alone.
        // The colours are visual evidence and plain OCR text does not preserve them.
        if (unknownDistances.isNotEmpty() || unknownDurations.isNotEmpty()) {
            return Offer(moneyMatch.value, "Pickup and passenger trip need separate confirmation", "CHECK DETAILS",
                "OCR found unlabelled route values. It cannot safely identify the blue pickup leg and green passenger-trip leg from text order alone.")
        }
        if (pickupKm == null || tripKm == null || pickupMin == null || tripMin == null ||
            pickupKm!! < 0 || tripKm!! <= 0 || pickupMin!! < 0 || tripMin!! <= 0) {
            return Offer(moneyMatch.value, "Pickup leg + passenger trip leg", "CHECK DETAILS",
                "Both legs must be identified separately: blue = driver-to-pickup; green = pickup-to-drop-off. Missing distance or time means no ACCEPT recommendation.")
        }

        val totalKm = pickupKm!! + tripKm!!
        val totalMinutes = pickupMin!! + tripMin!!
        if (totalKm <= 0 || totalMinutes <= 0) {
            return Offer(moneyMatch.value, "Invalid route values", "CHECK DETAILS", "Route distance or combined time is not valid.")
        }

        val estimatedCost = totalKm * costPerKm
        val estimatedNet = fareAmount - estimatedCost
        val hourlyNet = estimatedNet / (totalMinutes / 60.0)
        val minimumNet = when {
            totalMinutes <= 15.0 -> 70.0
            totalMinutes <= 20.0 -> 70.0 + (totalMinutes - 15.0) * 4.0
            totalMinutes <= 25.0 -> 90.0 + (totalMinutes - 20.0) * 4.0
            totalMinutes <= 30.0 -> 110.0 + (totalMinutes - 25.0) * 6.0
            else -> 140.0 * (totalMinutes / 30.0)
        }
        val shortfall = minimumNet - estimatedNet
        val decision = when {
            estimatedNet >= minimumNet -> "ACCEPT"
            estimatedNet > 0 && shortfall <= 20.0 -> "NEGOTIATE"
            else -> "DECLINE"
        }
        val summary = String.format(Locale.US,
            "Pickup %.1f km / %.0f min • Passenger trip %.1f km / %.0f min • TOTAL %.1f km / %.0f min",
            pickupKm!!, pickupMin!!, tripKm!!, tripMin!!, totalKm, totalMinutes)
        val reason = if (decision == "NEGOTIATE") {
            val counterFare = fareAmount + shortfall
            String.format(Locale.US,
                "Offer R%.2f • counter at about R%.2f • estimated net then meets R%.0f target • cost R%.2f",
                fareAmount, counterFare, minimumNet, estimatedCost)
        } else {
            String.format(Locale.US,
                "Est. net R%.2f • minimum target R%.0f • running cost R%.2f • net R%.0f/hour",
                estimatedNet, minimumNet, estimatedCost, hourlyNet)
        }
        val record = TripRecord(
            timestamp = System.currentTimeMillis(),
            fare = fareAmount,
            pickupKm = pickupKm,
            tripKm = tripKm,
            minutes = totalMinutes,
            totalKm = totalKm,
            estimatedCost = estimatedCost,
            estimatedNet = estimatedNet,
            netPerHour = hourlyNet,
            decision = decision
        )
        return Offer(moneyMatch.value, summary, decision, reason, record)
    }
}
