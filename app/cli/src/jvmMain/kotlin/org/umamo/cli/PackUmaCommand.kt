package org.umamo.cli

import org.umamo.format.png.PngCodec
import org.umamo.format.raster.RasterImage
import org.umamo.format.uma.Uma
import org.umamo.format.uma.UmaModel
import org.umamo.format.uma.UmaWriterInfo
import org.umamo.format.uma.textures.UmaPixelSource
import org.umamo.format.uma.textures.UmaRenderPagePixels
import org.umamo.interop.uma.UmaDocumentBridge
import org.umamo.render.PuppetTextures
import org.umamo.render.UndecodablePagePolicy
import org.umamo.render.buildPuppetTextures
import org.umamo.render.withTexturePagesFrom
import org.umamo.runtime.model.atlasPixelOf
import java.io.File

/*
 * The pack-uma subcommand: synthesize a .uma editor document from a moc3 family, through the same
 * UmaDocumentBridge the editor's save path uses (docs/format/UMA.md section 5/6). Tiles are sampled
 * from the stored render pages through each placement's forward affine, so TRS placements (rotate /
 * scale / mirror) survive; the render pages themselves are stored verbatim.
 */

/**
 * Runs `pack-uma <in.moc3|model3.json> <out.uma>`.
 *
 * @param List arguments The subcommand's arguments.
 * @return Int The exit code.
 */
internal fun runPackUma(arguments: List<String>): Int {
	if (arguments.size != 2) {
		throw CliUsageException("Usage: pack-uma <model.moc3|model3.json> <out.uma>")
	}

	val loaded = loadInput(arguments[0])
	if (loaded !is LoadedInput.Moc3Input) {
		throw CliUsageException("pack-uma takes a moc3 (or its model3.json), got: ${arguments[0]}")
	}

	val family = loaded.family
	val pageBytes = family.textureFiles.filter { file -> file.isFile }.map { file -> file.readBytes() }
	if (family.manifest == null) {
		System.err.println("Warning: no model3.json manifest found; converting textureless")
	}
	if (pageBytes.size < family.textureFiles.size) {
		System.err.println("Warning: ${family.textureFiles.size - pageBytes.size} manifest texture(s) missing on disk")
	}

	val indexByDrawable = loaded.document.artMeshes.associate { artMesh -> artMesh.id to artMesh.textureIndex }
	val textures =
		buildPuppetTextures(
			pageBytes,
			indexByDrawable,
			premultipliedAlpha = false,
			undecodablePage = UndecodablePagePolicy.Skip,
		) ?: PuppetTextures(emptyList(), emptyMap(), false)
	val puppet = withTexturePagesFrom(importPuppet(loaded), textures)

	val pages = pageBytes.map { bytes -> PngCodec.read(bytes) }
	val tilePngs = HashMap<String, ByteArray?>()
	for (tile in puppet.atlas.tiles) {
		tilePngs[tile.id.raw] = tilePngOf(tile, tile.placement, pages)
	}

	val missing = tilePngs.count { (_, png) -> png == null }
	if (missing > 0) {
		throw CliUsageException("$missing tile(s) have no pixels (textures missing?); the UMA writer would refuse the save")
	}

	val pixels = UmaPixelSource({ id -> tilePngs[id] }, UmaRenderPagePixels.Stored(pageBytes, indexByDrawable), null)
	val document = UmaDocumentBridge.documentOf(UmaModel.create(UmaWriterInfo("umamo-connector", "0.1")), puppet, pixels)

	val outputFile = File(arguments[1])
	outputFile.parentFile?.mkdirs()
	outputFile.writeBytes(Uma.write(document))
	println("Wrote ${outputFile.path} (${outputFile.length()} bytes)")

	val reread = Uma.read(outputFile.readBytes())
	println(
		"verified: entries=${reread.entries.size} " +
			"puppet drawables=${reread.puppet?.drawables?.size ?: 0} " +
			"parameters=${reread.puppet?.parameters?.size ?: 0}",
	)

	return 0
}

/**
 * One tile's PNG, sampled from its render page through the placement's forward affine
 * (nearest neighbor; out-of-page samples stay transparent).
 *
 * @param AtlasTile tile The tile to sample.
 * @param AtlasPlacement? placement The packing transform, or null when the tile has none.
 * @param List pages The decoded render pages.
 * @return ByteArray? The PNG, or null when there is no page/placement to sample from.
 */
private fun tilePngOf(
	tile: org.umamo.runtime.model.AtlasTile,
	placement: org.umamo.runtime.model.AtlasPlacement?,
	pages: List<RasterImage>,
): ByteArray? {
	if (placement == null) {
		return null
	}

	val page = pages.getOrNull(placement.pageIndex) ?: return null
	val rgba = ByteArray(tile.width * tile.height * 4)

	for (y in 0 until tile.height) {
		for (x in 0 until tile.width) {
			val pagePixel = atlasPixelOf(placement, x + 0.5f, y + 0.5f)
			val sampleX = pagePixel[0].toInt()
			val sampleY = pagePixel[1].toInt()
			if (sampleX !in 0 until page.width || sampleY !in 0 until page.height) {
				continue
			}

			val source = (sampleY * page.width + sampleX) * 4
			val target = (y * tile.width + x) * 4
			page.rgba.copyInto(rgba, target, source, source + 4)
		}
	}

	return PngCodec.write(RasterImage(tile.width, tile.height, rgba))
}
