package org.umamo.cli

import org.umamo.render.RehomedChildren
import org.umamo.render.childrenRehomed
import org.umamo.runtime.model.DrawableId

/** Prints current and rest-preserving local bases for unkeyed drawables as JSON. */
internal fun runLocalPositionsKeepingRest(arguments: List<String>): Int {
	if (arguments.size < 3) {
		throw CliUsageException("Usage: local-positions-keeping-rest <before> <after> <drawable-id>...")
	}

	val before = importPuppet(loadInput(arguments[0]))
	val after = importPuppet(loadInput(arguments[1]))
	val drawableIds = arguments.drop(2).map(::DrawableId)
	if (drawableIds.toSet().size != drawableIds.size) {
		throw CliUsageException("drawable ids must be unique")
	}

	val drawables = after.drawables.associateBy { drawable -> drawable.id }
	for (drawableId in drawableIds) {
		val drawable = drawables[drawableId] ?: throw CliUsageException("No such drawable: ${drawableId.raw}")
		if (drawable.geometryGrid?.axes?.isNotEmpty() == true || drawable.mesh == null) {
			throw CliUsageException("drawable must be unkeyed and have a mesh: ${drawableId.raw}")
		}
	}

	val converted = childrenRehomed(before, after, RehomedChildren(drawables = drawableIds))
	if (converted.unconvertedDrawables.isNotEmpty()) {
		throw CliUsageException("Could not preserve rest space for: ${converted.unconvertedDrawables.joinToString { id -> id.raw }}")
	}
	val convertedDrawables = converted.model.drawables.associateBy { drawable -> drawable.id }

	println(buildString {
		append('{')
		drawableIds.forEachIndexed { index, drawableId ->
			if (index > 0) {
				append(',')
			}
			append(jsonString(drawableId.raw))
			append(":{\"existing\":")
			appendFloatArray(drawables.getValue(drawableId).mesh!!.localPositions)
			append(",\"keepingRest\":")
			appendFloatArray(convertedDrawables.getValue(drawableId).mesh!!.localPositions)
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
