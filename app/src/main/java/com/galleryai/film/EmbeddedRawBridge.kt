package com.galleryai.film

import android.content.Context
import androidx.exifinterface.media.ExifInterface
import com.galleryai.dcp.DcpLens
import com.galleryai.dcp.DcpParser
import com.galleryai.dcp.DcpProfile
import java.io.File
import java.io.FileNotFoundException

/** Source sensor RGB -> Embedded profiles -> Find X8 sensor RGB. Adobe DCP processing follows in FilmSession. */
internal class EmbeddedRawBridge private constructor(
    private val source: DcpProfile,
    private val reference: DcpProfile,
) {
    enum class Lens(val key: String, val display: DcpLens) {
        ULTRAWIDE("ultrawide", DcpLens.ULTRAWIDE),
        WIDE("main", DcpLens.WIDE),
        TELE("tele", DcpLens.TELE),
    }

    enum class Camera(val model: String, val uniqueModel: String, val key: String, val assets: String, val logName: String) {
        REALME("realme GT 8 Pro", "RMX5200-realme-realme", "realme", "realme_gt8_pro", "GT8Pro"),
        ONEPLUS("OnePlus 15T", "PLZ110-OnePlus-OnePlus", "oneplus15t", "oneplus_15t", "OnePlus15T");

        fun supports(lens: Lens) = this == REALME || lens != Lens.ULTRAWIDE
    }

    data class Route(val camera: Camera, val lens: Lens) {
        val exportKey get() = "${camera.key}:${lens.key}"
    }

    class Calibration(
        private val toProPhoto: FloatArray,
        private val toReference: FloatArray,
        private val table: FloatArray?,
        private val dims: IntArray,
        val camMul: FloatArray,
    ) {
        /** Each render worker owns its own pixel buffer and HueSatMap scratch. */
        fun worker(headroom: Float): (FloatArray, Int) -> Unit {
            val pixel = FloatArray(3)
            val hsm = HueSatOp(preserveHighlightHeadroom = true)
            return { rgb, count ->
                for (i in 0 until count * 3 step 3) {
                    FilmMath.mul(toProPhoto, rgb[i] * headroom, rgb[i + 1] * headroom, rgb[i + 2] * headroom, pixel)
                    if (table != null) hsm.applyInPlace(pixel, table, dims)
                    FilmMath.mulVec(toReference, pixel, pixel)
                    for (c in 0..2) rgb[i + c] = pixel[c] / headroom
                }
            }
        }
    }

    fun calibrate(camMul: FloatArray): Calibration {
        val white = LeicaDcpBridge.cameraWhite(source, camMul)
        val cct = LeicaColorTemperature.nearestKelvin(white)
        val srcWeight = weight(source, cct)
        val targetCm = colorMatrix(reference, weight(reference, cct))
        val referenceNeutral = FloatArray(3)
        FilmMath.mulVec(targetCm, white, referenceNeutral)
        require(referenceNeutral.all { it.isFinite() && it > 0f }) { "Find X8 中转白点无效" }
        val gains = FloatArray(4) { referenceNeutral[1] / referenceNeutral[if (it == 3) 1 else it] }
        val table = source.hueSat1?.let { LeicaDcpBridge.mix(it, source.hueSat2 ?: it, srcWeight) }
        return Calibration(
            toProPhoto(source, white, srcWeight),
            FilmMath.inv3(toProPhoto(reference, white, weight(reference, cct))),
            table, source.hueSatDims, gains,
        )
    }

    companion object {
        private const val FIND_X8_ASSETS = "film/realme_gt8_pro"
        private val xyzToProPhoto = FilmMath.XYZ_TO_PROPHOTO
        private val illuminants = mapOf(17 to 2856f, 21 to 6504f)

        fun cameraFor(model: String, uniqueModel: String): Camera? = Camera.entries.firstOrNull {
            model.equals(it.model, ignoreCase = true) || uniqueModel.equals(it.uniqueModel, ignoreCase = true)
        }

        fun detectLens(raw: File, camera: Camera = Camera.REALME): Lens {
            val exif = ExifInterface(raw)
            val name = exif.getAttribute(ExifInterface.TAG_LENS_MODEL).orEmpty()
            val physical = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, Double.NaN)
            val lens = when {
                name.contains("ultra wide", true) || name.contains("ultrawide", true) -> Lens.ULTRAWIDE
                name.contains("tele camera", true) -> Lens.TELE
                name.contains("wide camera", true) -> Lens.WIDE
                camera == Camera.REALME && physical in 2.0..3.0 -> Lens.ULTRAWIDE
                camera == Camera.REALME && physical in 14.0..17.0 -> Lens.TELE
                camera == Camera.REALME && physical in 4.0..6.0 -> Lens.WIDE
                else -> error("无法识别 ${camera.model} 的拍摄镜头")
            }
            require(camera.supports(lens)) { "${camera.model} 的镜头配置不匹配" }
            return lens
        }

        fun fromExportKey(key: String): Route? {
            val camera = Camera.entries.firstOrNull { it.key == key.substringBefore(':') } ?: return null
            val lens = Lens.entries.firstOrNull { it.key == key.substringAfter(':') } ?: return null
            return if (camera.supports(lens)) Route(camera, lens) else null
        }

        fun open(context: Context, raw: File, route: Route, stage: String): Pair<DcpProfile, EmbeddedRawBridge> {
            val (camera, lens) = route
            val source = DcpParser.parseEmbedded(raw)
            require(source.uniqueCameraModel.equals(camera.uniqueModel, true)) { "源 DNG 的机型校准与 ${camera.model} 不符" }
            val reference = readAsset(context, "$FIND_X8_ASSETS/${lens.key}/oppo_embedded.tif")
            require(listOfNotNull(reference.hueSat1, reference.hueSat2).all { table ->
                table.indices.all { table[it] == if (it % 3 == 0) 0f else 1f }
            }) { "Find X8 内嵌 HueSatMap 需要反解" }
            val calibratedSource = if (source.hueSat1 != null) source else {
                val filename = if (camera == Camera.REALME) "realme_embedded.tif" else "oneplus_embedded.tif"
                val donor = readAsset(context, "film/${camera.assets}/${lens.key}/$filename")
                require(sameCalibration(source, donor) && donor.hueSat1 != null) { "同镜头的 ${camera.model} 修正表与这张 DNG 的校准不匹配" }
                donor
            }
            require(calibratedSource.hueSatEncoding == 0) { "${camera.model} 中转只支持线性内嵌修正表" }
            val adobe = readAsset(context, "$FIND_X8_ASSETS/${lens.key}/oppo_adobe.dcp")
            val hueSatOrigin = if (calibratedSource === source) "photo" else "matching-lens-reference"
            android.util.Log.i(
                "FilmRoute",
                "stage=$stage source=${camera.logName} lens=${lens.key} " +
                    "huesat=$hueSatOrigin:${calibratedSource.hueSatDims.joinToString("x")} " +
                    "bridge=FindX8/${lens.key}/Embedded dcp=FindX8/${lens.key}/AdobeStandard",
            )
            return adobe to EmbeddedRawBridge(calibratedSource, reference)
        }

        private fun readAsset(context: Context, path: String): DcpProfile = try {
            DcpParser.parseAsset(context, path, path)
        } catch (_: FileNotFoundException) {
            throw FilmSourceDcp.Missing("缺少中转配置 $path，请按 README 准备资产后重新打包")
        }

        private fun sameCalibration(a: DcpProfile, b: DcpProfile) =
            a.uniqueCameraModel == b.uniqueCameraModel && a.illuminant1 == b.illuminant1 && a.illuminant2 == b.illuminant2 &&
                a.colorMatrix1.contentEquals(b.colorMatrix1) && a.colorMatrix2.contentEquals(b.colorMatrix2) &&
                a.forwardMatrix1.contentEquals(b.forwardMatrix1) && a.forwardMatrix2.contentEquals(b.forwardMatrix2)

        private fun weight(p: DcpProfile, cct: Float): Float =
            DcpCalibration.weight(cct, illuminants.getValue(p.illuminant1), illuminants.getValue(p.illuminant2))

        private fun colorMatrix(p: DcpProfile, w: Float): FloatArray {
            val first = requireNotNull(p.colorMatrix1) { "内嵌配置缺少 ColorMatrix1" }
            return LeicaDcpBridge.mix(first, p.colorMatrix2 ?: first, w)
        }

        private fun toProPhoto(p: DcpProfile, white: FloatArray, w: Float): FloatArray {
            val cm = colorMatrix(p, w)
            val green = cm[3] * white[0] + cm[4] * white[1] + cm[5] * white[2]
            val fm = p.forwardMatrix1
            if (fm != null) {
                val neutral = FloatArray(3)
                FilmMath.mulVec(cm, white, neutral)
                return FilmMath.matMul(xyzToProPhoto, LeicaDcpBridge.mix(fm, p.forwardMatrix2 ?: fm, w))
                    .also { for (i in it.indices) it[i] *= green / neutral[i % 3] }
            }
            val adapted = FilmMath.matMul(LeicaDcpBridge.adapt(white, LeicaDcpBridge.D50), FilmMath.inv3(cm))
            return FilmMath.matMul(xyzToProPhoto, adapted).also { for (i in it.indices) it[i] *= green }
        }
    }
}
