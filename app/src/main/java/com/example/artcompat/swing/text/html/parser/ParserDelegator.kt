package com.example.artcompat.swing.text.html.parser

import com.example.artcompat.swing.text.html.HTMLEditorKit
import java.io.Reader

open class ParserDelegator {
    open fun parse(r: Reader?, cb: HTMLEditorKit.ParserCallback?, ignoreCharSet: Boolean) {
        val text = r?.readText().orEmpty()
        if (cb != null && text.isNotEmpty()) {
            val stripped = text.replace(Regex("<[^>]*>"), "")
            cb.handleText(stripped.toCharArray(), 0)
            cb.flush()
        }
    }
}
