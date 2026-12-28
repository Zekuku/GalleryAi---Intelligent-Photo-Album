package com.galleryai.film

import android.content.Context
import com.galleryai.dcp.DcpCatalog
import com.galleryai.dcp.DcpLens
import com.galleryai.dcp.DcpParser
import com.galleryai.dcp.DcpProfile
import java.io.File

/**
 * 显影优先使用与原片匹配的导入或内置 Adobe Standard。
 * 两款已适配的手机还可先用内嵌校准把线性像素转换到 Find X8 的相机空间，
 * 然后把同一支 Find X8 镜头的 Adobe Standard 传给显影引擎。
 */
internal object FilmSourceDcp {

    class Missing(message: String) : IllegalStateException(message)

    sealed interface Resolved {
        val profile: DcpProfile
        /** 导出服务用的来源标识。 */
        val source: String
    }

    data class Imported(val selected: FilmDcpStore.Selected) : Resolved {
        override val profile get() = selected.profile
        override val source get() = "file:${selected.item.filePath}"
    }

    data class Builtin(val assetPath: String, override val profile: DcpProfile) : Resolved {
        override val source get() = "asset:$assetPath"
    }

    data class Bridged(
        val route: EmbeddedRawBridge.Route,
        override val profile: DcpProfile,
        val bridge: EmbeddedRawBridge,
    ) : Resolved {
        override val source get() = route.exportKey
    }

    private fun openBridge(context: Context, raw: File, route: EmbeddedRawBridge.Route, stage: String): Bridged {
        val (profile, bridge) = EmbeddedRawBridge.open(context, raw, route, stage)
        return Bridged(route, profile, bridge)
    }

    /** 内置资产：机身 → (镜头 → 资产)。 */
    private val BUILTIN: List<Pair<Regex, Map<DcpLens, String>>> = listOf(
        Regex("(?i)14 ?ultra|24031pn0d|2405cpx3d") to mapOf(
            DcpLens.ULTRAWIDE to "dcp/xiaomi14u_ultrawide.dcp",
            DcpLens.WIDE to "dcp/xiaomi14u_wide.dcp",
            DcpLens.TELE to "dcp/xiaomi14u_tele.dcp",
            DcpLens.SUPER_TELE to "dcp/xiaomi14u_supertele.dcp",
        ),
        Regex("(?i)find x9 ultra|pma110") to mapOf(
            DcpLens.ULTRAWIDE to "dcp/oppo_x9u_ultrawide.dcp",
            DcpLens.WIDE to "dcp/oppo_x9u_wide.dcp",
            DcpLens.TELE to "dcp/oppo_x9u_tele.dcp",
            DcpLens.SUPER_TELE to "dcp/oppo_x9u_supertele.dcp",
        ),
        Regex("(?i)find x9(?! ?(ultra|pro|s\\b))") to mapOf(
            DcpLens.ULTRAWIDE to "dcp/oppo_x9_ultrawide.dcp",
        ),
    )

    /** 内置资产里对应这台机这支镜头的路径；对不上返回 null。 */
    internal fun builtinAsset(guess: DcpCatalog.LensGuess): String? {
        if (guess.lens == DcpLens.UNKNOWN) return null
        val text = listOf(guess.camera, guess.uniqueCameraModel, guess.bodyLabel.orEmpty()).joinToString(" ")
        val body = BUILTIN.firstOrNull { it.first.containsMatchIn(text) } ?: return null
        return body.second[guess.lens]
    }

    fun resolve(
        context: Context,
        guess: DcpCatalog.LensGuess,
        raw: File,
        cache: MutableMap<String, DcpProfile>? = null,
        stage: String = "preview",
    ): Resolved {
        runCatching { FilmDcpStore.find(context, guess) }
            .onFailure { android.util.Log.w("Film", "Cannot read DCP library", it) }
            .getOrNull()?.let { return Imported(it) }
        builtinAsset(guess)?.let { asset ->
            val profile = cache?.getOrPut(asset) { DcpParser.parseAsset(context, asset, asset) }
                ?: DcpParser.parseAsset(context, asset, asset)
            return Builtin(asset, profile)
        }
        val camera = EmbeddedRawBridge.cameraFor(guess.camera, guess.uniqueCameraModel)
            ?: throw Missing(missingMessage(guess))
        val route = EmbeddedRawBridge.Route(camera, EmbeddedRawBridge.detectLens(raw, camera))
        return openBridge(context, raw, route, stage)
    }

    fun loadBridge(context: Context, raw: File, source: String): Bridged? =
        EmbeddedRawBridge.fromExportKey(source)?.let { route ->
            require(EmbeddedRawBridge.detectLens(raw, route.camera) == route.lens) { "原片镜头与中转配置不匹配" }
            openBridge(context, raw, route, "export")
        }

    /** 导出服务：按来源串重新读出 Adobe 配置。 */
    fun load(context: Context, source: String, engineId: String): DcpProfile = when {
        source.startsWith("file:") -> {
            val f = File(source.removePrefix("file:"))
            DcpParser.parse(f.readBytes(), "user_${f.nameWithoutExtension}")
        }
        source.startsWith("asset:") -> DcpParser.parseAsset(context, source.removePrefix("asset:"), engineId)
        else -> throw Missing("无效的配置来源：$source")
    }

    private fun missingMessage(guess: DcpCatalog.LensGuess): String {
        val body = guess.bodyLabel ?: guess.camera.ifBlank { guess.uniqueCameraModel }.ifBlank { "这台机" }
        val lens = if (guess.lens == DcpLens.UNKNOWN) "（镜头未识别）" else " ${guess.lens.label}"
        return "没有 $body$lens 的 Adobe Standard 配置；请在配置库导入后重试"
    }
}
