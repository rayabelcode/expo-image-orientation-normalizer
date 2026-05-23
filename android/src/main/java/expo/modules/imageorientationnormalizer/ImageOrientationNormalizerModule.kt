package expo.modules.imageorientationnormalizer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class ImageOrientationNormalizerModule : Module() {
	override fun definition() = ModuleDefinition {
		Name("ImageOrientationNormalizer")

		AsyncFunction("normalizePickedImage") { options: NormalizePickedImageOptions ->
			normalize(options)
		}
	}

	private fun normalize(options: NormalizePickedImageOptions): NormalizedImage {
		validate(options)
		val quality = clampedQuality(options.quality)
		val maxLongEdge = options.maxLongEdge.toInt()

		val inputPath = resolveLocalPath(options.uri)
		val inputFile = File(inputPath)
		if (!inputFile.exists()) {
			throw NormalizationError("Input file does not exist: $inputPath")
		}

		// 1. Source dims (no pixel allocation).
		val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
		BitmapFactory.decodeFile(inputPath, bounds)
		if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
			throw NormalizationError("Cannot decode source: $inputPath")
		}

		// 2. Sample-size pre-decode for OOM safety on large sources.
		val sampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, maxLongEdge)
		val decodeOpts = BitmapFactory.Options().apply {
			inSampleSize = sampleSize
			inPreferredConfig = Bitmap.Config.ARGB_8888
		}
		val raw = BitmapFactory.decodeFile(inputPath, decodeOpts)
			?: throw NormalizationError("Decode returned null: $inputPath")

		// 3. Apply EXIF orientation. Metadata-faithful — trusts the tag.
		val orientation = readExifOrientation(inputPath)
		val oriented = applyOrientation(raw, orientation)
		if (oriented !== raw) raw.recycle()

		// 4. Long-edge scale.
		val finalBitmap = applyMaxLongEdge(oriented, maxLongEdge)
		if (finalBitmap !== oriented) oriented.recycle()

		// 5. Write JPEG to app cache.
		val cacheDir = appContext.reactContext?.cacheDir
			?: throw NormalizationError("No reactContext.cacheDir available")
		val outFile = File(cacheDir, "normalized_${UUID.randomUUID()}.jpg")
		FileOutputStream(outFile).use { os ->
			val ok = finalBitmap.compress(Bitmap.CompressFormat.JPEG, (quality * 100).toInt(), os)
			if (!ok) throw NormalizationError("Failed to encode JPEG: ${outFile.absolutePath}")
		}

		// 6. Clear EXIF orientation on output.
		ExifInterface(outFile.absolutePath).apply {
			resetOrientation()
			saveAttributes()
		}

		val width = finalBitmap.width
		val height = finalBitmap.height
		finalBitmap.recycle()

		return NormalizedImage().apply {
			uri = "file://${outFile.absolutePath}"
			this.width = width.toDouble()
			this.height = height.toDouble()
			this.orientation = 1
			source = "exifinterface"
		}
	}

	private fun resolveLocalPath(uri: String): String {
		if (uri.startsWith("file://")) return Uri.parse(uri).path
			?: throw NormalizationError("Cannot resolve file URI: $uri")
		if (uri.startsWith("/")) return uri
		if (uri.startsWith("content://")) return copyContentToTemp(Uri.parse(uri))
		throw NormalizationError("Unsupported URI scheme: $uri")
	}

	private fun copyContentToTemp(uri: Uri): String {
		val resolver = appContext.reactContext?.contentResolver
			?: throw NormalizationError("No contentResolver available")
		val cacheDir = appContext.reactContext?.cacheDir
			?: throw NormalizationError("No reactContext.cacheDir available")
		val temp = File(cacheDir, "picker_${UUID.randomUUID()}.bin")
		resolver.openInputStream(uri).use { input ->
			if (input == null) throw NormalizationError("Cannot open content URI: $uri")
			FileOutputStream(temp).use { output -> input.copyTo(output) }
		}
		return temp.absolutePath
	}

	private fun readExifOrientation(path: String): Int {
		return try {
			ExifInterface(path).getAttributeInt(
				ExifInterface.TAG_ORIENTATION,
				ExifInterface.ORIENTATION_NORMAL,
			)
		} catch (e: Throwable) {
			ExifInterface.ORIENTATION_NORMAL
		}
	}

	private fun applyOrientation(src: Bitmap, orientation: Int): Bitmap {
		val matrix = Matrix()
		when (orientation) {
			ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
			ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
			ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
			ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
			ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
			ExifInterface.ORIENTATION_TRANSPOSE -> {
				matrix.postRotate(90f)
				matrix.postScale(-1f, 1f)
			}
			ExifInterface.ORIENTATION_TRANSVERSE -> {
				matrix.postRotate(-90f)
				matrix.postScale(-1f, 1f)
			}
			else -> return src
		}
		return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
	}

	private fun computeSampleSize(width: Int, height: Int, maxLongEdge: Int): Int {
		// Decode at the smallest sample size where the larger edge is still ≥ 2x maxLongEdge,
		// leaving the final long-edge resize a clean pass over high-quality pixels.
		val longestEdge = maxOf(width, height)
		var sample = 1
		while (longestEdge / sample > maxLongEdge * 2) {
			sample *= 2
		}
		return sample
	}

	private fun applyMaxLongEdge(src: Bitmap, maxLongEdge: Int): Bitmap {
		val longest = maxOf(src.width, src.height)
		if (longest <= maxLongEdge) return src
		val scale = maxLongEdge.toDouble() / longest.toDouble()
		val targetW = (src.width * scale).toInt().coerceAtLeast(1)
		val targetH = (src.height * scale).toInt().coerceAtLeast(1)
		return Bitmap.createScaledBitmap(src, targetW, targetH, true)
	}

	private fun validate(options: NormalizePickedImageOptions) {
		if (options.uri.isEmpty()) throw NormalizationError("uri is required")
		if (options.maxLongEdge <= 0.0) throw NormalizationError("maxLongEdge must be > 0")
	}

	private fun clampedQuality(q: Double): Double = q.coerceIn(0.0, 1.0)
}

class NormalizePickedImageOptions : Record {
	@Field var uri: String = ""
	@Field var assetId: String? = null
	@Field var mimeType: String? = null
	@Field var maxLongEdge: Double = 2000.0
	@Field var quality: Double = 0.9
}

class NormalizedImage : Record {
	@Field var uri: String = ""
	@Field var width: Double = 0.0
	@Field var height: Double = 0.0
	@Field var orientation: Int = 1
	@Field var source: String = "fallback"
}

class NormalizationError(message: String) : CodedException(message)
