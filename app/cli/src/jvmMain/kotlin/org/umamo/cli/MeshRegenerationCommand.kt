package org.umamo.cli

import org.umamo.format.art.SourceLayerKind
import org.umamo.format.art.alphaChannel
import org.umamo.interop.art.mesh.ArtMeshPreset
import org.umamo.interop.art.mesh.generateArtMesh
import org.umamo.interop.art.mesh.meshCoversOpaquePixels
import org.umamo.interop.cmo3.export.fitAtlasPageToCanvasTransform
import org.umamo.render.canvasToParentSpaceFor
import org.umamo.render.eval.DrawableSpaceResolver
import org.umamo.render.eval.worldToCanvas
import org.umamo.runtime.model.DrawableId
import kotlin.math.abs

/** Regenerates one unkeyed drawable from alpha and prints its complete topology as JSON. */
internal fun runRegenerateDrawableMesh(arguments: List<String>): Int {
	if (arguments.size != 10) {
		throw CliUsageException("Usage: regenerate-drawable-mesh <before> <after> <drawable-id> <art.png> <atlas-width> <atlas-height> <x0> <y0> <x1> <y1>")
	}

	val drawableId = DrawableId(arguments[2])
	val atlasWidth = arguments[4].toIntOrNull() ?: throw CliUsageException("atlas width must be an integer")
	val atlasHeight = arguments[5].toIntOrNull() ?: throw CliUsageException("atlas height must be an integer")
	val rectangle = arguments.drop(6).map { value -> value.toIntOrNull() ?: throw CliUsageException("target coordinates must be integers") }
	val (x0, y0, x1, y1) = rectangle
	if (atlasWidth <= 0 || atlasHeight <= 0 || x0 < 0 || y0 < 0 || x1 > atlasWidth || y1 > atlasHeight || x0 >= x1 || y0 >= y1) {
		throw CliUsageException("target rectangle must be nonempty and inside the atlas")
	}

	val artInput = loadInput(arguments[3])
	if (artInput !is LoadedInput.SourceArtInput) {
		throw CliUsageException("mesh regeneration requires a flat PNG or source artwork")
	}
	val layers = artInput.art.layers.filter { layer -> layer.kind == SourceLayerKind.Raster }
	if (layers.size != 1) {
		throw CliUsageException("mesh regeneration requires exactly one raster layer")
	}
	val raster = layers.single().raster
	if (raster.width != x1 - x0 || raster.height != y1 - y0) {
		throw CliUsageException("art dimensions ${raster.width}x${raster.height} do not match target ${x1 - x0}x${y1 - y0}")
	}

	val settings = ArtMeshPreset.Fine.settings
	val generated = generateArtMesh(raster, settings).mesh ?: throw CliUsageException("fine art mesher refused ${arguments[3]}")
	if (!meshCoversOpaquePixels(raster.alphaChannel(), settings.alphaThreshold, generated.positions, generated.triangles)) {
		throw CliUsageException("generated mesh does not cover opaque alpha for $drawableId")
	}

	val before = importPuppet(loadInput(arguments[0]))
	val after = importPuppet(loadInput(arguments[1]))
	val beforeMesh = before.drawables.firstOrNull { drawable -> drawable.id == drawableId }?.mesh
		?: throw CliUsageException("No source mesh for $drawableId")
	if (after.glues.any { glue -> glue.meshA == drawableId || glue.meshB == drawableId }) {
		throw CliUsageException("glued drawable regeneration is not supported: $drawableId")
	}
	val afterMesh = after.drawables.firstOrNull { drawable -> drawable.id == drawableId }?.mesh
		?: throw CliUsageException("No destination drawable: $drawableId")

	val placement = fitAtlasPageToCanvasTransform(afterMesh.uvs, beforeMesh.positions, atlasWidth, atlasHeight)
	val vertexCount = generated.vertexCount
	val uvs = FloatArray(generated.positions.size)
	val canvas = FloatArray(generated.positions.size)
	for (vertex in 0 until vertexCount) {
		val x = generated.positions[2 * vertex]
		val y = generated.positions[2 * vertex + 1]
		uvs[2 * vertex] = (x0 + x) / atlasWidth
		uvs[2 * vertex + 1] = (y0 + y) / atlasHeight
		canvas[2 * vertex] = placement.m00 * (x0 + x) + placement.m01 * (y0 + y) + placement.m02
		canvas[2 * vertex + 1] = placement.m10 * (x0 + x) + placement.m11 * (y0 + y) + placement.m12
	}

	val local = canvasToParentSpaceFor(after)(drawableId, canvas)
		?: throw CliUsageException("Could not convert regenerated canvas mesh to parent space for $drawableId")
	val mapping = DrawableSpaceResolver(after, emptyMap()).mapping(drawableId)
		?: throw CliUsageException("Could not verify regenerated parent mapping for $drawableId")
	val landed = worldToCanvas(mapping.localToWorld(local))
	for (component in canvas.indices) {
		if (abs(landed[component] - canvas[component]) > 0.1f) {
			throw CliUsageException("regenerated canvas/local round trip exceeds 0.1px for $drawableId")
		}
	}

	println(buildString {
		append("{\"indices\":")
		appendIntArray(generated.triangles)
		append(",\"uvs\":")
		appendFloatArray(uvs)
		append(",\"canvasPositions\":")
		appendFloatArray(canvas)
		append(",\"localPositions\":")
		appendFloatArray(local)
		append(",\"alphaCoverage\":true}")
	})

	return 0
}

/** Prints a drawable's current topology and its evaluator-derived parent-space base. */
internal fun runDrawableMeshJson(arguments: List<String>): Int {
	if (arguments.size < 2) {
		throw CliUsageException("Usage: drawable-mesh-json <model> <drawable-id>...")
	}

	val puppet = importPuppet(loadInput(arguments[0]))
	val convert = canvasToParentSpaceFor(puppet)
	val drawables = puppet.drawables.associateBy { drawable -> drawable.id }
	val drawableIds = arguments.drop(1).map(::DrawableId)
	println(buildString {
		append('{')
		drawableIds.forEachIndexed { index, drawableId ->
			if (index > 0) {
				append(',')
			}
			val mesh = drawables[drawableId]?.mesh ?: throw CliUsageException("No mesh for $drawableId")
			val converted = convert(drawableId, mesh.positions)
				?: throw CliUsageException("Could not convert canvas mesh to parent space for $drawableId")
			append(jsonString(drawableId.raw))
			append(":{\"indices\":")
			appendIntArray(mesh.indices)
			append(",\"uvs\":")
			appendFloatArray(mesh.uvs)
			append(",\"canvasPositions\":")
			appendFloatArray(mesh.positions)
			append(",\"localPositions\":")
			appendFloatArray(mesh.localPositions)
			append(",\"canvasToParent\":")
			appendFloatArray(converted)
			append('}')
		}
		append('}')
	})

	return 0
}

private fun StringBuilder.appendFloatArray(values: FloatArray) {
	append('[')
	values.forEachIndexed { index, value ->
		if (index > 0) {
			append(',')
		}
		append(value)
	}
	append(']')
}

private fun StringBuilder.appendIntArray(values: IntArray) {
	append('[')
	values.forEachIndexed { index, value ->
		if (index > 0) {
			append(',')
		}
		append(value)
	}
	append(']')
}

private fun jsonString(value: String): String = buildString {
	append('"')
	for (character in value) {
		when (character) {
			'"', '\\' -> append('\\').append(character)
			'\n' -> append("\\n")
			'\r' -> append("\\r")
			'\t' -> append("\\t")
			else -> append(character)
		}
	}
	append('"')
}
