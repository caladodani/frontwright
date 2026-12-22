package io.cwmobile.gfx

import io.cwmobile.script.ScriptParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic .gfx / .fnt text only; no game files. */
class GfxParsingTest {
    private val gfx = """
        spriteTypes = {
            SpriteType = { name = "GFX_a" texturefile = "gfx//interface//a.dds" noOfFrames = 3 effectFile = "x.lua" }
            frameAnimatedSpriteType = { name = "GFX_anim" texturefile = "gfx/interface/anim.dds" noOfFrames = 4 animation_rate_fps = 2 looping = yes }
            corneredTileSpriteType = { name = "GFX_win" size = { x=48 y=40 } textureFile = "gfx/interface/w.dds" borderSize = { x=16 y=12 } tilingCenter = yes }
            progressbartype = { name = "GFX_bar" textureFile1 = "gfx/interface/full.dds" textureFile2 = "gfx/interface/empty.dds" size = { x=33 y=9 } horizontal = no }
            maskedShieldType = { name = "GFX_shield" textureFile1 = "gfx/interface/o.dds" textureFile2 = "gfx/interface/m.tga" }
            textSpriteType = { name = "GFX_txt" texturefile = "gfx/interface/t.dds" }
        }
        bitmapfonts = {
            textcolors = { R = { 255 50 50 } }
            bitmapfont = { name = "hoi_x" fontfiles = { "gfx/fonts/hoi_x" "gfx/fonts/hoi_x_cyr" } color = 0xff7799ff }
            bitmapfont = { name = "Main_Y" path = "gfx/fonts/y" color = 0xffffffff }
        }
    """.trimIndent()

    private val db = GfxDatabase.fromBlocks(listOf(ScriptParser.parse(gfx).root))

    @Test
    fun spriteKindsAndLookup() {
        assertEquals(6, db.spriteCount)
        val a = db.sprite("gfx_A")!!   // case-insensitive
        assertEquals(SpriteKind.SPRITE, a.kind); assertEquals(3, a.frames)
        assertEquals("gfx//interface//a.dds", a.texture)
        assertEquals(SpriteKind.FRAME_ANIMATED, db.sprite("GFX_anim")!!.kind)
        assertEquals(2f, db.sprite("GFX_anim")!!.fps)
        assertTrue(db.sprite("GFX_anim")!!.looping)
        val w = db.sprite("GFX_win")!!
        assertEquals(SpriteKind.CORNERED_TILE, w.kind)
        assertEquals(16, w.borderX); assertEquals(12, w.borderY); assertEquals(48, w.sizeX); assertTrue(w.tilingCenter)
        val b = db.sprite("GFX_bar")!!
        assertEquals("gfx/interface/full.dds", b.texture); assertEquals("gfx/interface/empty.dds", b.texture2)
        assertEquals(false, b.horizontal)
        val s = db.sprite("GFX_shield")!!
        assertEquals(SpriteKind.MASKED_SHIELD, s.kind); assertEquals("gfx/interface/m.tga", s.texture2)
        assertEquals(SpriteKind.TEXT_SPRITE, db.sprite("GFX_txt")!!.kind)
        assertNull(db.sprite("GFX_nope"))
    }

    @Test
    fun fontDefinitions() {
        val f = db.font("HOI_X")!!
        assertEquals(listOf("gfx/fonts/hoi_x", "gfx/fonts/hoi_x_cyr"), f.files)
        assertEquals(0x7799FFFF, f.color)
        assertEquals(listOf("gfx/fonts/y"), db.font("main_y")!!.files)
        assertEquals(0xFF3232, db.textColors['R'])
    }

    @Test
    fun bmFontTextFormat() {
        val txt = """
            info face="Some Face" size=16 bold=1 italic=0 charset="" unicode=1 padding=2,2,2,2 spacing=1,1
            common lineHeight=16 base=13 scaleW=256 scaleH=128 pages=1 packed=0
            page id=0 file="my font.dds"
            chars count=2
            char id=65   x=1   y=2   width=10   height=12   xoffset=-1   yoffset=3   xadvance=9   page=0  chnl=15
            char id=1055 x=20  y=2   width=10   height=12   xoffset=0    yoffset=3   xadvance=11  page=0  chnl=15
            kernings count=1
            kerning first=65 second=1055 amount=-2
        """.trimIndent()
        val f = BmFontFile.parse(txt)
        assertEquals("Some Face", f.face); assertEquals(16, f.lineHeight); assertEquals(13, f.base)
        assertEquals(128, f.scaleH)
        assertEquals("my font.dds", f.pages[0])
        assertEquals(2, f.chars.size)
        assertEquals(1055, f.chars[1].id); assertEquals(11, f.chars[1].xadvance)
        assertEquals(Triple(65, 1055, -2), f.kerning[0])
        assertNotNull(f.chars.firstOrNull { it.xoffset == -1 })
    }

    @Test
    fun bmFontWithoutPageLines() {
        val f = BmFontFile.parse("info face=\"x\" size=18\ncommon lineHeight=18 base=13 scaleW=256 scaleH=256 pages=1\nchar id=32 x=0 y=0 width=1 height=0 xoffset=0 yoffset=18 xadvance=4 page=0\n")
        assertTrue(f.pages.isEmpty()); assertEquals(1, f.chars.size)
    }
}
