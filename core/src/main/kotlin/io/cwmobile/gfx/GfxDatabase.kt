package io.cwmobile.gfx

import io.cwmobile.data.DataRoot
import io.cwmobile.script.Block
import io.cwmobile.script.Scalar

enum class SpriteKind { SPRITE, FRAME_ANIMATED, CORNERED_TILE, PROGRESS_BAR, MASKED_SHIELD, TEXT_SPRITE }

/** One entry of a `spriteTypes` block in the interface folder .gfx files. Texture paths are relative to the data root. */
class SpriteDef(
    val name: String,
    val kind: SpriteKind,
    /** texturefile / textureFile / textureFile1 (progress bar: full bar; masked shield: overlay). */
    val texture: String?,
    /** textureFile2 (progress bar: empty/background; masked shield: mask). */
    val texture2: String?,
    val frames: Int,
    /** Cornered tile: size of the 9-slice borders in texture pixels. */
    val borderX: Int,
    val borderY: Int,
    /** Explicit size = { x y } (cornered tile, progress bar) or 0. */
    val sizeX: Int,
    val sizeY: Int,
    val tilingCenter: Boolean,
    val horizontal: Boolean,
    val fps: Float,
    val looping: Boolean,
    val alwaysTransparent: Boolean,
    /** progress bar colour/colortwo as packed 0xRRGGBBAA when no textures are given. */
    val color: Int?,
    val color2: Int?,
    val source: String,
)

/** `bitmapfont = { name path|fontfiles color ... }` from core.gfx. */
class FontDef(
    val name: String,
    /** Paths without extension, relative to the data root; several files are merged (first wins). */
    val files: List<String>,
    /** Default tint 0xRRGGBBAA. */
    val color: Int,
    val borderColor: Int?,
    /** Per-font `§X` text colours (RGB packed 0xRRGGBB). */
    val textColors: Map<Char, Int>,
)

/**
 * Sprite and font definitions parsed from the interface folder .gfx files (all of them, recursively) at runtime.
 * Lookup is case-insensitive by GFX_ name.
 */
class GfxDatabase private constructor(
    private val sprites: Map<String, SpriteDef>,
    private val fonts: Map<String, FontDef>,
    /** Global `textcolors` of the bitmapfonts block (letter -> RGB). */
    val textColors: Map<Char, Int>,
    val fileCount: Int,
) {
    val spriteCount: Int get() = sprites.size
    val fontNames: Set<String> get() = fonts.keys
    val allSprites: Collection<SpriteDef> get() = sprites.values

    // callers pass mixed-case names every frame; remember the answer per exact spelling instead of lowercasing each time
    private val spriteByExact = HashMap<String, SpriteDef?>(2048)
    private val fontByExact = HashMap<String, FontDef?>(64)

    fun sprite(name: String): SpriteDef? {
        if (spriteByExact.containsKey(name)) return spriteByExact[name]
        return sprites[name.lowercase()].also { spriteByExact[name] = it }
    }

    fun font(name: String): FontDef? {
        if (fontByExact.containsKey(name)) return fontByExact[name]
        return fonts[name.lowercase()].also { fontByExact[name] = it }
    }
    fun spritesOfKind(kind: SpriteKind): List<SpriteDef> = sprites.values.filter { it.kind == kind }

    companion object {
        val EMPTY = GfxDatabase(emptyMap(), emptyMap(), emptyMap(), 0)

        fun load(root: DataRoot): GfxDatabase {
            if (root.dir == null) return EMPTY
            val files = root.listFiles("interface", "gfx", recursive = true)
            val sprites = HashMap<String, SpriteDef>(8192)
            val fonts = HashMap<String, FontDef>()
            val globalColors = HashMap<Char, Int>()
            for (f in files) {
                val rel = f.name
                // the CJK variants only override language specific fonts; english uses core.gfx
                if (rel.equals("core_chinese.gfx", true) || rel.equals("core_korean.gfx", true) ||
                    rel.equals("core_japanese.gfx", true)
                ) continue
                val parsed = try { root.parse(f) } catch (t: Throwable) { continue }
                for (n in parsed.root.entries) {
                    val key = n.key?.lowercase() ?: continue
                    val b = n.block ?: continue
                    when (key) {
                        "spritetypes" -> readSpriteTypes(b, rel, sprites)
                        "bitmapfonts" -> readFonts(b, fonts, globalColors)
                    }
                }
            }
            return GfxDatabase(sprites, fonts, globalColors, files.size)
        }

        /** Parse from already-parsed text (used by tests). */
        fun fromBlocks(blocks: List<Block>): GfxDatabase {
            val sprites = HashMap<String, SpriteDef>()
            val fonts = HashMap<String, FontDef>()
            val colors = HashMap<Char, Int>()
            for (root in blocks) for (n in root.entries) {
                val b = n.block ?: continue
                when (n.key?.lowercase()) {
                    "spritetypes" -> readSpriteTypes(b, "test", sprites)
                    "bitmapfonts" -> readFonts(b, fonts, colors)
                }
            }
            return GfxDatabase(sprites, fonts, colors, blocks.size)
        }

        private fun kindOf(key: String): SpriteKind? = when (key) {
            "spritetype" -> SpriteKind.SPRITE
            "frameanimatedspritetype" -> SpriteKind.FRAME_ANIMATED
            "corneredtilespritetype" -> SpriteKind.CORNERED_TILE
            "progressbartype" -> SpriteKind.PROGRESS_BAR
            "maskedshieldtype" -> SpriteKind.MASKED_SHIELD
            "textspritetype" -> SpriteKind.TEXT_SPRITE
            else -> null
        }

        private fun readSpriteTypes(b: Block, source: String, out: MutableMap<String, SpriteDef>) {
            for (n in b.entries) {
                val kind = kindOf(n.key?.lowercase() ?: continue) ?: continue
                val d = n.block ?: continue
                val def = readSprite(d, kind, source) ?: continue
                out[def.name.lowercase()] = def
            }
        }

        /** Case-insensitive scalar lookup. */
        private fun str(b: Block, vararg keys: String): String? {
            for (e in b.entries) {
                val k = e.key ?: continue
                for (want in keys) if (k.equals(want, true)) return (e.value as? Scalar)?.text
            }
            return null
        }

        private fun sub(b: Block, key: String): Block? {
            for (e in b.entries) if (e.key.equals(key, true)) return e.value as? Block
            return null
        }

        private fun yes(b: Block, key: String): Boolean = str(b, key) == "yes"

        private fun xy(b: Block?): Pair<Int, Int> {
            if (b == null) return 0 to 0
            val x = b.double("x") ?: b.double("X") ?: 0.0
            val y = b.double("y") ?: b.double("Y") ?: 0.0
            return x.toInt() to y.toInt()
        }

        private fun colour(b: Block?): Int? {
            if (b == null) return null
            val v = b.numberItems()
            if (v.size < 3) return null
            val mx = v.max()
            val f = if (mx > 1.0) 1.0 else 255.0
            fun c(i: Int) = (v[i] * f).toInt().coerceIn(0, 255)
            val a = if (v.size > 3) (v[3] * f).toInt().coerceIn(0, 255) else 255
            return (c(0) shl 24) or (c(1) shl 16) or (c(2) shl 8) or a
        }

        private fun readSprite(d: Block, kind: SpriteKind, source: String): SpriteDef? {
            val name = str(d, "name") ?: return null
            val tex1 = str(d, "texturefile", "texturefile1")
            val tex2 = str(d, "texturefile2")
            val (bx, by) = xy(sub(d, "bordersize"))
            val (sx, sy) = xy(sub(d, "size"))
            val frames = (str(d, "noofframes")?.toIntOrNull() ?: 1).coerceAtLeast(1)
            return SpriteDef(
                name = name, kind = kind, texture = tex1, texture2 = tex2, frames = frames,
                borderX = bx, borderY = by, sizeX = sx, sizeY = sy,
                tilingCenter = yes(d, "tilingcenter"),
                horizontal = str(d, "horizontal") != "no",
                fps = str(d, "animation_rate_fps")?.toFloatOrNull() ?: 0f,
                looping = yes(d, "looping"),
                alwaysTransparent = yes(d, "alwaystransparent"),
                color = colour(sub(d, "color")), color2 = colour(sub(d, "colortwo")),
                source = source,
            )
        }

        private fun readTextColors(b: Block?, out: MutableMap<Char, Int>) {
            if (b == null) return
            for (e in b.entries) {
                val k = e.key ?: continue
                if (k.length != 1) continue
                val v = (e.value as? Block)?.numberItems() ?: continue
                if (v.size < 3) continue
                out[k[0]] = (v[0].toInt().coerceIn(0, 255) shl 16) or (v[1].toInt().coerceIn(0, 255) shl 8) or v[2].toInt().coerceIn(0, 255)
            }
        }

        private fun hex(s: String?): Int? {
            s ?: return null
            val t = s.removePrefix("0x").removePrefix("0X")
            return t.toLongOrNull(16)?.toInt()
        }

        private fun readFonts(b: Block, out: MutableMap<String, FontDef>, globalColors: MutableMap<Char, Int>) {
            readTextColors(sub(b, "textcolors"), globalColors)
            for (n in b.entries) {
                if (!n.key.equals("bitmapfont", true)) continue
                val d = n.block ?: continue
                val name = str(d, "name") ?: continue
                val files = ArrayList<String>()
                str(d, "path")?.let { files.add(it) }
                sub(d, "fontfiles")?.let { fb -> fb.entries.forEach { e -> (e.value as? Scalar)?.let { files.add(it.text) } } }
                if (files.isEmpty()) continue
                val argb = hex(str(d, "color")) ?: 0xFFFFFFFF.toInt()
                val rgba = (argb shl 8) or (argb ushr 24 and 0xFF)  // 0xAARRGGBB -> 0xRRGGBBAA
                val tc = HashMap<Char, Int>()
                readTextColors(sub(d, "textcolors"), tc)
                out[name.lowercase()] = FontDef(name, files, rgba, hex(str(d, "border_color")), tc)
            }
        }
    }
}
