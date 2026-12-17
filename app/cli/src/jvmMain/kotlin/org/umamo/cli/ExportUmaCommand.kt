package org.umamo.cli

import org.umamo.format.uma.Uma
import org.umamo.format.uma.UmaModel
import org.umamo.format.uma.UmaWriterInfo
import org.umamo.format.uma.textures.UmaPixelSource
import org.umamo.format.uma.textures.UmaRenderPagePixels
import org.umamo.interop.moc3.Moc3Sidecars
import org.umamo.interop.uma.UmaDocumentBridge
import org.umamo.render.PuppetTextures
import org.umamo.render.RehomedChildren
import org.umamo.render.UndecodablePagePolicy
import org.umamo.render.buildPuppetTextures
import org.umamo.render.childrenRehomed
import org.umamo.render.withTexturePagesFrom
import org.umamo.runtime.model.DeformerId
import org.umamo.runtime.model.DrawableId
import java.io.File
import java.util.Locale

/**
 * Runs `export-uma <in.uma> <out.moc3> [--reparent=MeshId:DeformerId,...] [--save-uma=<out.uma>]`.
 * Optionally reparents unkeyed drawables while preserving rest pose (via childrenRehomed),
 * saves the updated .uma if requested, and exports the full MOC3 family (moc3 + model3 + cdi3 + textures).
 */
internal fun runExportUma(arguments: List<String>): Int {
	if (arguments.size < 2) {
		throw CliUsageException("Usage: export-uma <in.uma> <out.moc3> [--reparent=Mesh:Def,...] [--save-uma=<out.uma>]")
	}

	val inFile = File(arguments[0])
	val outMoc3 = File(arguments[1])
	var reparentSpec: String? = null
	var saveUmaPath: String? = null

	for (arg in arguments.drop(2)) {
		when {
			arg.startsWith("--reparent=") -> reparentSpec = arg.removePrefix("--reparent=")
			arg.startsWith("--save-uma=") -> saveUmaPath = arg.removePrefix("--save-uma=")
			else -> throw CliUsageException("Unknown option: $arg")
		}
	}

	val doc = Uma.read(inFile.readBytes())
	val before = UmaDocumentBridge.modelOf(doc)
	val docPages = UmaDocumentBridge.pagesOf(doc)
	val pageSet = docPages.pageSet ?: throw CliUsageException("UMA has no stored render pages: ${inFile.path}")

	val finalPuppet =
		if (!reparentSpec.isNullOrBlank()) {
			val mapping =
				reparentSpec.split(',').filter { it.isNotBlank() }.associate { pair ->
					val parts = pair.split(':')
					if (parts.size != 2) throw CliUsageException("Bad --reparent pair: $pair")
					DrawableId(parts[0].trim()) to DeformerId(parts[1].trim())
				}
			val afterDrawables =
				before.drawables.map { d ->
					val newParent = mapping[d.id]
					if (newParent != null) d.copy(parentDeformerId = newParent) else d
				}
			val after = before.copy(drawables = afterDrawables)
			val rehomed = childrenRehomed(before, after, RehomedChildren(drawables = mapping.keys.toList()))
			if (rehomed.unconvertedDrawables.isNotEmpty()) {
				throw CliUsageException(
					"Could not preserve rest pose for: ${rehomed.unconvertedDrawables.joinToString { it.raw }}",
				)
			}
			println("Reparented ${mapping.size} drawables keeping rest pose.")
			rehomed.model
		} else {
			before
		}

	val textures =
		buildPuppetTextures(
			pageSet.pageBytes,
			pageSet.atlasIndexByDrawableId,
			premultipliedAlpha = false,
			undecodablePage = UndecodablePagePolicy.Skip,
		) ?: PuppetTextures(emptyList(), emptyMap(), false)
	val puppetWithPages = withTexturePagesFrom(finalPuppet, textures)

	if (saveUmaPath != null) {
		val pixels =
			UmaPixelSource(
				{ tileId -> docPages.tilePng(org.umamo.runtime.model.AtlasTileId(tileId)) },
				UmaRenderPagePixels.Stored(pageSet.pageBytes, pageSet.atlasIndexByDrawableId),
				null,
			)
		val outDoc = UmaDocumentBridge.documentOf(UmaModel.create(UmaWriterInfo("umamo-connector", "0.2")), puppetWithPages, pixels)
		val umaOut = File(saveUmaPath)
		umaOut.parentFile?.mkdirs()
		umaOut.writeBytes(Uma.write(outDoc))
		println("Saved reparented UMA -> ${umaOut.path} (${umaOut.length()} bytes)")
	}

	val basename = Moc3Sidecars.basenameFor(outMoc3.name)
	val pages =
		pageSet.pageBytes.mapIndexed { pageIndex, bytes ->
			val width = textures.atlases.getOrNull(pageIndex)?.width ?: 8192
			Moc3Sidecars.AtlasPage(
				fileName = String.format(Locale.ROOT, "%s.%d/texture_%02d.png", basename, width, pageIndex),
				bytes = bytes,
			)
		}
	val bundle = Moc3Sidecars.bundle(puppet = puppetWithPages, basename = basename, pages = pages)
	val outputDir = outMoc3.parentFile ?: File(".")
	for (bundleFile in bundle.files) {
		val target = File(outputDir, bundleFile.name)
		target.parentFile?.mkdirs()
		target.writeBytes(bundleFile.bytes)
		println("Wrote ${target.path} (${bundleFile.bytes.size} bytes)")
	}
	return 0
}
