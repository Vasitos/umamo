package org.umamo.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.umamo.format.uma.Uma
import org.umamo.interop.uma.UmaDocumentBridge
import org.umamo.render.eval.CpuDeformationEvaluator
import org.umamo.render.eval.renderOrder
import org.umamo.runtime.model.BlendMode
import org.umamo.runtime.model.DrawableId
import org.umamo.runtime.model.ParameterId
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private class MipLevel(val w: Int, val h: Int, val px: IntArray)

private class MipPyramid(val levels: List<MipLevel>) {
	fun sampleBilinear(levelIdx: Int, u: Float, v: Float): Int {
		val lvl = levels[levelIdx.coerceIn(0, levels.lastIndex)]
		val fx = (u * (lvl.w - 1)).coerceIn(0f, (lvl.w - 1).toFloat())
		val fy = (v * (lvl.h - 1)).coerceIn(0f, (lvl.h - 1).toFloat())
		val x0 = fx.toInt()
		val y0 = fy.toInt()
		val x1 = min(x0 + 1, lvl.w - 1)
		val y1 = min(y0 + 1, lvl.h - 1)
		val tx = fx - x0
		val ty = fy - y0
		val w00 = (1f - tx) * (1f - ty)
		val w10 = tx * (1f - ty)
		val w01 = (1f - tx) * ty
		val w11 = tx * ty

		val p00 = lvl.px[y0 * lvl.w + x0]
		val p10 = lvl.px[y0 * lvl.w + x1]
		val p01 = lvl.px[y1 * lvl.w + x0]
		val p11 = lvl.px[y1 * lvl.w + x1]

		// Pixels are stored premultiplied (a, r*a, g*a, b*a) in 0..255 so bilinear filtering has zero halo fringes
		val a = ((p00 ushr 24) and 0xFF) * w00 + ((p10 ushr 24) and 0xFF) * w10 +
			((p01 ushr 24) and 0xFF) * w01 + ((p11 ushr 24) and 0xFF) * w11
		if (a < 0.5f) return 0
		val r = ((p00 ushr 16) and 0xFF) * w00 + ((p10 ushr 16) and 0xFF) * w10 +
			((p01 ushr 16) and 0xFF) * w01 + ((p11 ushr 16) and 0xFF) * w11
		val g = ((p00 ushr 8) and 0xFF) * w00 + ((p10 ushr 8) and 0xFF) * w10 +
			((p01 ushr 8) and 0xFF) * w01 + ((p11 ushr 8) and 0xFF) * w11
		val b = (p00 and 0xFF) * w00 + (p10 and 0xFF) * w10 +
			(p01 and 0xFF) * w01 + (p11 and 0xFF) * w11

		return (a.toInt().coerceIn(0, 255) shl 24) or
			(r.toInt().coerceIn(0, 255) shl 16) or
			(g.toInt().coerceIn(0, 255) shl 8) or
			b.toInt().coerceIn(0, 255)
	}
}

private fun buildMipPyramid(bi: BufferedImage): MipPyramid {
	val w0 = bi.width
	val h0 = bi.height
	val raw = IntArray(w0 * h0)
	bi.getRGB(0, 0, w0, h0, raw, 0, w0)
	// Convert to premultiplied ARGB once
	for (i in raw.indices) {
		val p = raw[i]
		val a = (p ushr 24) and 0xFF
		if (a == 0) {
			raw[i] = 0
		} else if (a < 255) {
			val r = (((p ushr 16) and 0xFF) * a + 127) / 255
			val g = (((p ushr 8) and 0xFF) * a + 127) / 255
			val b = ((p and 0xFF) * a + 127) / 255
			raw[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
		}
	}
	val levels = mutableListOf(MipLevel(w0, h0, raw))
	var curW = w0
	var curH = h0
	var curPx = raw
	while (curW > 256 && curH > 256) {
		val nw = max(1, curW / 2)
		val nh = max(1, curH / 2)
		val npx = IntArray(nw * nh)
		for (y in 0 until nh) {
			val sy0 = min(y * 2, curH - 1)
			val sy1 = min(sy0 + 1, curH - 1)
			val r0 = sy0 * curW
			val r1 = sy1 * curW
			val dstRow = y * nw
			for (x in 0 until nw) {
				val sx0 = min(x * 2, curW - 1)
				val sx1 = min(sx0 + 1, curW - 1)
				val p00 = curPx[r0 + sx0]
				val p10 = curPx[r0 + sx1]
				val p01 = curPx[r1 + sx0]
				val p11 = curPx[r1 + sx1]
				val a = (((p00 ushr 24) and 0xFF) + ((p10 ushr 24) and 0xFF) + ((p01 ushr 24) and 0xFF) + ((p11 ushr 24) and 0xFF) + 2) ushr 2
				val r = (((p00 ushr 16) and 0xFF) + ((p10 ushr 16) and 0xFF) + ((p01 ushr 16) and 0xFF) + ((p11 ushr 16) and 0xFF) + 2) ushr 2
				val g = (((p00 ushr 8) and 0xFF) + ((p10 ushr 8) and 0xFF) + ((p01 ushr 8) and 0xFF) + ((p11 ushr 8) and 0xFF) + 2) ushr 2
				val b = ((p00 and 0xFF) + (p10 and 0xFF) + (p01 and 0xFF) + (p11 and 0xFF) + 2) ushr 2
				npx[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
			}
		}
		levels.add(MipLevel(nw, nh, npx))
		curW = nw
		curH = nh
		curPx = npx
	}
	return MipPyramid(levels)
}

/**
 * Runs `render-poses <in.uma> <poses.json> <out_dir> [--size=768] [--crop=full|upper|shoulders] [--metrics-out=bounds.json] [--hide-parts=PartA,PartB]`.
 * Evaluates every pose via Umamo's real CpuDeformationEvaluator (exact warp/rotation/opacity/drawOrder)
 * and rasterizes crisp mipmapped+bilinear PNG previews with full Live2D clipping masks and blend modes.
 */
internal fun runRenderPoses(arguments: List<String>): Int {
	if (arguments.size < 3) {
		throw CliUsageException("Usage: render-poses <in.uma> <poses.json> <out_dir> [--size=768] [--crop=full|upper|shoulders] [--metrics-out=path.json] [--hide-parts=PartA,PartB]")
	}

	val umaFile = File(arguments[0])
	val posesFile = File(arguments[1])
	val outDir = File(arguments[2])
	var outSize = 768
	var cropMode = "full" // "full", "upper", or "shoulders"
	var metricsOutFile: File? = null
	val hiddenParts = mutableSetOf<String>()

	for (arg in arguments.drop(3)) {
		when {
			arg.startsWith("--size=") -> outSize = arg.removePrefix("--size=").toInt()
			arg.startsWith("--crop=") -> cropMode = arg.removePrefix("--crop=")
			arg.startsWith("--metrics-out=") -> metricsOutFile = File(arg.removePrefix("--metrics-out="))
			arg.startsWith("--hide-parts=") -> hiddenParts.addAll(
				arg.removePrefix("--hide-parts=").split(",").map { it.trim() }.filter { it.isNotEmpty() },
			)
			else -> throw CliUsageException("Unknown option: $arg")
		}
	}

	val doc = Uma.read(umaFile.readBytes())
	val model = UmaDocumentBridge.modelOf(doc)
	val docPages = UmaDocumentBridge.pagesOf(doc)
	val pageSet = docPages.pageSet ?: throw CliUsageException("UMA has no stored render pages: ${umaFile.path}")

	// Build set of drawable IDs hidden via --hide-parts (walks all parts in doc.puppet?.parts)
	val hiddenDrawableIds = mutableSetOf<String>()
	if (hiddenParts.isNotEmpty()) {
		val partById = doc.puppet?.parts.orEmpty().associateBy { it.id }
		fun collect(pid: String) {
			val part = partById[pid] ?: return
			for (ch in part.children.orEmpty()) {
				ch.drawable?.let { hiddenDrawableIds.add(it) }
				ch.part?.let { collect(it) }
			}
		}
		for (hp in hiddenParts) collect(hp)
	}

	// Build premultiplied mipmap pyramids once per texture page for crisp anti-aliased lineart
	val pagePyramids = pageSet.pageBytes.map { bytes ->
		val bi = ImageIO.read(ByteArrayInputStream(bytes))
		buildMipPyramid(bi)
	}
	val drawableById = model.drawables.associateBy { it.id }

	val posesRoot = Json.parseToJsonElement(posesFile.readText()).jsonObject
	val evaluator = CpuDeformationEvaluator()
	outDir.mkdirs()

	// Auto-compute exact neutral bounding box from first pose so framing is always centered regardless of origin
	val firstParams = posesRoot.values.first().jsonObject.entries.associate { (k, v) -> ParameterId(k) to v.jsonPrimitive.float }
	val refGeom = evaluator.evaluate(model, firstParams)
	var bMinX = Float.POSITIVE_INFINITY; var bMaxX = Float.NEGATIVE_INFINITY
	var bMinY = Float.POSITIVE_INFINITY; var bMaxY = Float.NEGATIVE_INFINITY
	for ((did, verts) in refGeom.worldPositions) {
		if ((refGeom.opacity[did] ?: 0f) <= 0.01f) continue
		var i = 0
		while (i + 1 < verts.size) {
			val vx = verts[i]; val vy = verts[i + 1]
			if (vx < bMinX) bMinX = vx; if (vx > bMaxX) bMaxX = vx
			if (vy < bMinY) bMinY = vy; if (vy > bMaxY) bMaxY = vy
			i += 2
		}
	}
	val bh = bMaxY - bMinY
	val bcx = (bMinX + bMaxX) * 0.5f
	val viewBox = when (cropMode) {
		"upper" -> {
			val uh = bh * 0.46f
			val uw = uh
			floatArrayOf(bcx - uw * 0.5f, bMaxY - uh, bcx + uw * 0.5f, bMaxY + bh * 0.04f)
		}
		"shoulders" -> {
			// Tight close-up framing head, shoulders, arms, bodice, and waist
			val uh = bh * 0.36f
			val uw = uh
			floatArrayOf(bcx - uw * 0.5f, bMaxY - bh * 0.47f, bcx + uw * 0.5f, bMaxY - bh * 0.11f)
		}
		else -> {
			val pad = bh * 0.04f
			floatArrayOf(bMinX - pad, bMinY - pad, bMaxX + pad, bMaxY + pad)
		}
	}
	println("Auto viewBox ($cropMode): [${viewBox.joinToString(", ")}]")

	val vx0 = viewBox[0]
	val vy1 = viewBox[3] // Y-up world space: vy1 (maxY) maps to screen top (y = 0)
	val vw = viewBox[2] - viewBox[0]
	val vh = viewBox[3] - viewBox[1]
	val scale = min(outSize.toFloat() / vw, outSize.toFloat() / vh)
	val ox = (outSize - vw * scale) * 0.5f
	val oy = (outSize - vh * scale) * 0.5f

	val invLn2 = 1f / ln(2f)
	val metricsPosesJson = if (metricsOutFile != null) StringBuilder() else null
	var metricsPoseCount = 0

	for ((poseName, poseElem) in posesRoot) {
		val paramMap = poseElem.jsonObject.entries.associate { (k, v) ->
			ParameterId(k) to v.jsonPrimitive.float
		}
		val geom = evaluator.evaluate(model, paramMap)
		val orderedIds = renderOrder(model.renderRoot, geom.drawOrder)

		if (metricsPosesJson != null) {
			if (metricsPoseCount > 0) metricsPosesJson.append(",\n")
			metricsPoseCount++
			metricsPosesJson.append("    \"").append(poseName).append("\": {")
			var firstD = true
			for (did in orderedIds) {
				if (did.raw in hiddenDrawableIds) continue
				val op = geom.opacity[did] ?: continue
				if (op <= 0.05f) continue
				val verts = geom.worldPositions[did] ?: continue
				if (verts.size < 2) continue
				var dMinX = Float.POSITIVE_INFINITY; var dMaxX = Float.NEGATIVE_INFINITY
				var dMinY = Float.POSITIVE_INFINITY; var dMaxY = Float.NEGATIVE_INFINITY
				var sx = 0.0; var sy = 0.0; var n = 0
				var vi = 0
				while (vi + 1 < verts.size) {
					val wx = verts[vi]; val wy = verts[vi + 1]
					if (wx < dMinX) dMinX = wx; if (wx > dMaxX) dMaxX = wx
					if (wy < dMinY) dMinY = wy; if (wy > dMaxY) dMaxY = wy
					sx += wx; sy += wy; n++
					vi += 2
				}
				if (n == 0) continue
				val cx = sx / n; val cy = sy / n
				val pMinX = (dMinX - vx0) * scale + ox
				val pMaxX = (dMaxX - vx0) * scale + ox
				val pMinY = (vy1 - dMaxY) * scale + oy
				val pMaxY = (vy1 - dMinY) * scale + oy
				if (!firstD) metricsPosesJson.append(",")
				firstD = false
				metricsPosesJson.append("\"").append(did.raw).append("\":{")
					.append("\"op\":").append("%.3f".format(java.util.Locale.US, op))
					.append(",\"wx0\":").append("%.2f".format(java.util.Locale.US, dMinX))
					.append(",\"wx1\":").append("%.2f".format(java.util.Locale.US, dMaxX))
					.append(",\"wy0\":").append("%.2f".format(java.util.Locale.US, dMinY))
					.append(",\"wy1\":").append("%.2f".format(java.util.Locale.US, dMaxY))
					.append(",\"cx\":").append("%.2f".format(java.util.Locale.US, cx))
					.append(",\"cy\":").append("%.2f".format(java.util.Locale.US, cy))
					.append(",\"px0\":").append("%.1f".format(java.util.Locale.US, pMinX))
					.append(",\"px1\":").append("%.1f".format(java.util.Locale.US, pMaxX))
					.append(",\"py0\":").append("%.1f".format(java.util.Locale.US, pMinY))
					.append(",\"py1\":").append("%.1f".format(java.util.Locale.US, pMaxY))
					.append("}")
			}
			metricsPosesJson.append("}")
		}

		val fb = IntArray(outSize * outSize)
		// Soft neutral light-lavender/cream studio backdrop so dark & white clothes both pop clearly
		fb.fill(0xFFF3F2F8.toInt())

		// Lazily rasterized per-pose clip mask coverage cache
		val maskCache = HashMap<List<DrawableId>, FloatArray>()

		fun getMaskCoverage(maskIds: List<DrawableId>): FloatArray {
			return maskCache.getOrPut(maskIds) {
				val cov = FloatArray(outSize * outSize)
				for (mid in maskIds) {
					val mVerts = geom.worldPositions[mid] ?: continue
					val mDrawable = drawableById[mid] ?: continue
					val mMesh = mDrawable.mesh ?: continue
					val mPageIdx = pageSet.atlasIndexByDrawableId[mid.raw] ?: continue
					if (mPageIdx < 0 || mPageIdx >= pagePyramids.size) continue
					val mPyr = pagePyramids[mPageIdx]
					val mBaseW = mPyr.levels[0].w.toFloat()
					val mBaseH = mPyr.levels[0].h.toFloat()
					val mUvs = mMesh.uvs
					val mIndices = mMesh.indices
					val mTriCount = mIndices.size / 3

					for (t in 0 until mTriCount) {
						val i0 = mIndices[t * 3]; val i1 = mIndices[t * 3 + 1]; val i2 = mIndices[t * 3 + 2]
						val x0 = (mVerts[i0 * 2] - vx0) * scale + ox; val y0 = (vy1 - mVerts[i0 * 2 + 1]) * scale + oy
						val x1 = (mVerts[i1 * 2] - vx0) * scale + ox; val y1 = (vy1 - mVerts[i1 * 2 + 1]) * scale + oy
						val x2 = (mVerts[i2 * 2] - vx0) * scale + ox; val y2 = (vy1 - mVerts[i2 * 2 + 1]) * scale + oy
						val area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0)
						if (abs(area) < 1e-4f) continue
						val invArea = 1f / area
						val minX = max(0, floor(min(x0, min(x1, x2))).toInt())
						val maxX = min(outSize - 1, ceil(max(x0, max(x1, x2))).toInt())
						val minY = max(0, floor(min(y0, min(y1, y2))).toInt())
						val maxY = min(outSize - 1, ceil(max(y0, max(y1, y2))).toInt())
						if (minX > maxX || minY > maxY) continue

						val u0 = mUvs[i0 * 2]; val v0 = mUvs[i0 * 2 + 1]
						val u1 = mUvs[i1 * 2]; val v1 = mUvs[i1 * 2 + 1]
						val u2 = mUvs[i2 * 2]; val v2 = mUvs[i2 * 2 + 1]
						val texArea = abs(((u1 - u0) * (v2 - v0) - (u2 - u0) * (v1 - v0)) * mBaseW * mBaseH)
						val ratio = sqrt(max(1f, texArea / max(1e-4f, abs(area))))
						val mip = floor(ln(ratio) * invLn2).toInt().coerceIn(0, mPyr.levels.lastIndex)

						for (py in minY..maxY) {
							val fy = py + 0.5f
							val rowOff = py * outSize
							for (px in minX..maxX) {
								val fx = px + 0.5f
								val w0 = ((x1 - fx) * (y2 - fy) - (x2 - fx) * (y1 - fy)) * invArea
								val w1 = ((x2 - fx) * (y0 - fy) - (x0 - fx) * (y2 - fy)) * invArea
								val w2 = 1f - w0 - w1
								if (w0 < -1e-4f || w1 < -1e-4f || w2 < -1e-4f) continue
								val u = w0 * u0 + w1 * u1 + w2 * u2
								val v = w0 * v0 + w1 * v1 + w2 * v2
								val sample = mPyr.sampleBilinear(mip, u, v)
								val ma = ((sample ushr 24) and 0xFF) / 255f
								if (ma > 0.004f) {
									val idx = rowOff + px
									// Union coverage across multiple mask drawables: 1 - (1 - prev) * (1 - ma)
									val prev = cov[idx]
									cov[idx] = prev + ma * (1f - prev)
								}
							}
						}
					}
				}
				cov
			}
		}

		for (did in orderedIds) {
			if (did.raw in hiddenDrawableIds) continue
			val op = geom.opacity[did] ?: continue
			if (op <= 0.01f) continue
			val verts = geom.worldPositions[did] ?: continue
			val drawable = drawableById[did] ?: continue
			val mesh = drawable.mesh ?: continue
			val pageIdx = pageSet.atlasIndexByDrawableId[did.raw] ?: continue
			if (pageIdx < 0 || pageIdx >= pagePyramids.size) continue

			val pyr = pagePyramids[pageIdx]
			val baseW = pyr.levels[0].w.toFloat()
			val baseH = pyr.levels[0].h.toFloat()
			val uvs = mesh.uvs
			val indices = mesh.indices
			val triCount = indices.size / 3

			val maskCov = if (drawable.maskedBy.isNotEmpty()) getMaskCoverage(drawable.maskedBy) else null
			val invertMask = drawable.invertMask
			val blendMode = drawable.blendMode

			for (t in 0 until triCount) {
				val i0 = indices[t * 3]
				val i1 = indices[t * 3 + 1]
				val i2 = indices[t * 3 + 2]

				val x0 = (verts[i0 * 2] - vx0) * scale + ox
				val y0 = (vy1 - verts[i0 * 2 + 1]) * scale + oy
				val x1 = (verts[i1 * 2] - vx0) * scale + ox
				val y1 = (vy1 - verts[i1 * 2 + 1]) * scale + oy
				val x2 = (verts[i2 * 2] - vx0) * scale + ox
				val y2 = (vy1 - verts[i2 * 2 + 1]) * scale + oy

				val area = (x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0)
				if (abs(area) < 1e-4f) continue
				val invArea = 1f / area

				val minX = max(0, floor(min(x0, min(x1, x2))).toInt())
				val maxX = min(outSize - 1, ceil(max(x0, max(x1, x2))).toInt())
				val minY = max(0, floor(min(y0, min(y1, y2))).toInt())
				val maxY = min(outSize - 1, ceil(max(y0, max(y1, y2))).toInt())
				if (minX > maxX || minY > maxY) continue

				val u0 = uvs[i0 * 2]; val v0 = uvs[i0 * 2 + 1]
				val u1 = uvs[i1 * 2]; val v1 = uvs[i1 * 2 + 1]
				val u2 = uvs[i2 * 2]; val v2 = uvs[i2 * 2 + 1]

				// Select optimal mipmap level per triangle so 8K atlases downsample crisply without aliasing
				val texArea = abs(((u1 - u0) * (v2 - v0) - (u2 - u0) * (v1 - v0)) * baseW * baseH)
				val ratio = sqrt(max(1f, texArea / max(1e-4f, abs(area))))
				val mip = floor(ln(ratio) * invLn2).toInt().coerceIn(0, pyr.levels.lastIndex)

				for (py in minY..maxY) {
					val fy = py + 0.5f
					val rowOff = py * outSize
					for (px in minX..maxX) {
						val fx = px + 0.5f
						val w0 = ((x1 - fx) * (y2 - fy) - (x2 - fx) * (y1 - fy)) * invArea
						val w1 = ((x2 - fx) * (y0 - fy) - (x0 - fx) * (y2 - fy)) * invArea
						val w2 = 1f - w0 - w1
						if (w0 < -1e-4f || w1 < -1e-4f || w2 < -1e-4f) continue

						val u = w0 * u0 + w1 * u1 + w2 * u2
						val v = w0 * v0 + w1 * v1 + w2 * v2
						val src = pyr.sampleBilinear(mip, u, v)
						val rawA = (src ushr 24) and 0xFF
						if (rawA == 0) continue

						var factor = op
						if (maskCov != null) {
							val mc = maskCov[rowOff + px]
							val m = if (invertMask) (1f - mc) else mc
							if (m <= 0.004f) continue
							factor *= m
						}

						// src is premultiplied (sr_pm = sr * rawA / 255)
						val a = (rawA / 255f) * factor
						if (a <= 0.004f) continue

						val srPm = ((src ushr 16) and 0xFF) * factor
						val sgPm = ((src ushr 8) and 0xFF) * factor
						val sbPm = (src and 0xFF) * factor

						val dst = fb[rowOff + px]
						val dr = ((dst ushr 16) and 0xFF).toFloat()
						val dg = ((dst ushr 8) and 0xFF).toFloat()
						val db = (dst and 0xFF).toFloat()

						val rr: Int
						val gg: Int
						val bb: Int
						when (blendMode) {
							BlendMode.AdditivePremultiplied, BlendMode.Additive, BlendMode.AdditiveGlow -> {
								rr = (dr + srPm).toInt().coerceIn(0, 255)
								gg = (dg + sgPm).toInt().coerceIn(0, 255)
								bb = (db + sbPm).toInt().coerceIn(0, 255)
							}
							BlendMode.MultiplyPremultiplied, BlendMode.Multiply -> {
								// Premultiplied multiply: dst * (1 - a) + dst * (src_pm / 255)
								val invA = 1f - a
								rr = (dr * invA + dr * (srPm / 255f)).toInt().coerceIn(0, 255)
								gg = (dg * invA + dg * (sgPm / 255f)).toInt().coerceIn(0, 255)
								bb = (db * invA + db * (sbPm / 255f)).toInt().coerceIn(0, 255)
							}
							else -> {
								// Premultiplied source-over: src_pm + dst * (1 - a)
								val invA = 1f - a
								rr = (srPm + dr * invA).toInt().coerceIn(0, 255)
								gg = (sgPm + dg * invA).toInt().coerceIn(0, 255)
								bb = (sbPm + db * invA).toInt().coerceIn(0, 255)
							}
						}
						fb[rowOff + px] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
					}
				}
			}
		}

		val outImg = BufferedImage(outSize, outSize, BufferedImage.TYPE_INT_ARGB)
		outImg.setRGB(0, 0, outSize, outSize, fb, 0, outSize)
		val outFile = File(outDir, "$poseName.png")
		ImageIO.write(outImg, "PNG", outFile)
		println("Rendered pose '$poseName' -> ${outFile.path}")
	}
	if (metricsOutFile != null && metricsPosesJson != null) {
		metricsOutFile.parentFile?.mkdirs()
		val header = "{\n  \"size\": $outSize,\n  \"crop\": \"$cropMode\",\n  \"viewBox\": [${viewBox.joinToString(", ") { "%.3f".format(java.util.Locale.US, it) }}],\n  \"scale\": ${"%.6f".format(java.util.Locale.US, scale)},\n  \"ox\": ${"%.3f".format(java.util.Locale.US, ox)},\n  \"oy\": ${"%.3f".format(java.util.Locale.US, oy)},\n  \"poses\": {\n$metricsPosesJson\n  }\n}\n"
		metricsOutFile.writeText(header)
		println("Wrote pose world-space metrics -> ${metricsOutFile.path}")
	}
	return 0
}
