package dev.hermeskotlin.ui.chat

import kotlin.test.Test
import kotlin.test.assertNull

class SvgSketchTest {
    @Test
    fun unsafeOrInvalidSketchesKeepTheFileFallback() {
        val start = """<svg xmlns="http://www.w3.org/2000/svg" width="100" height="50">"""
        for (source in listOf(
            "<svg/>", "<svg viewBox='0 0 1 0'/>", start, "<!DOCTYPE svg>$start</svg>",
            "$start<script>alert(1)</script></svg>",
            "$start<image href='https://example.org/image.png'/></svg>",
            "$start<use href='#self' id='self'/></svg>",
            "$start<rect fill='url(#paint)'/></svg>",
            start + "<g>".repeat(32) + "</g>".repeat(32) + "</svg>",
        )) assertNull(decodeSvg(source.encodeToByteArray(), 240), source)
    }
}
