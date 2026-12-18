package com.example.artcompat.swing.text.html

import com.example.artcompat.swing.text.MutableAttributeSet

open class HTML {
    open class Tag(private val name: String = "tag") {
        open fun breaksFlow(): Boolean = false
        override fun toString(): String = name
    }
}

open class HTMLEditorKit {
    open class ParserCallback {
        open fun flush() {}
        open fun handleText(data: CharArray?, pos: Int) {}
        open fun handleComment(data: CharArray?, pos: Int) {}
        open fun handleStartTag(t: HTML.Tag?, a: MutableAttributeSet?, pos: Int) {}
        open fun handleEndTag(t: HTML.Tag?, pos: Int) {}
        open fun handleSimpleTag(t: HTML.Tag?, a: MutableAttributeSet?, pos: Int) {}
    }
}
