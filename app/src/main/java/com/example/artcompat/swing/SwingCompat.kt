package com.example.artcompat.swing

import com.example.artcompat.awt.Component
import com.example.artcompat.awt.Graphics

interface Icon {
    fun paintIcon(c: Component?, g: Graphics?, x: Int, y: Int)
    fun getIconWidth(): Int
    fun getIconHeight(): Int
}

open class JComponent : Component()

open class RepaintManager {
    companion object {
        private val instance = RepaintManager()

        @JvmStatic
        fun currentManager(component: Component?): RepaintManager = instance
    }
}

object SwingUtilities {
    @JvmStatic
    fun isEventDispatchThread(): Boolean = false

    @JvmStatic
    fun invokeLater(doRun: Runnable) {
        doRun.run()
    }

    @JvmStatic
    fun invokeAndWait(doRun: Runnable) {
        doRun.run()
    }
}
