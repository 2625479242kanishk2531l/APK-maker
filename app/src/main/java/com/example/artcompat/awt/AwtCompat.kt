package com.example.artcompat.awt

open class AWTEvent(val source: Any? = null, val id: Int = 0)

open class Color(val rgb: Int) {
    constructor(r: Int, g: Int, b: Int) : this(
        ((0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    )

    constructor(r: Int, g: Int, b: Int, a: Int) : this(
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    )

    override fun hashCode(): Int = rgb
    override fun equals(other: Any?): Boolean = other is Color && other.rgb == rgb
}

open class Component
open class Window : Component()
open class Dialog : Window()
interface Paint
open class Graphics
open class Graphics2D : Graphics()

open class Rectangle(
    @JvmField var x: Int = 0,
    @JvmField var y: Int = 0,
    @JvmField var width: Int = 0,
    @JvmField var height: Int = 0
) {
    constructor() : this(0, 0, 0, 0)
    constructor(width: Int, height: Int) : this(0, 0, width, height)
}

open class EventQueue {
    companion object {
        @JvmStatic
        fun isDispatchThread(): Boolean = false

        @JvmStatic
        fun invokeLater(runnable: Runnable) {
            runnable.run()
        }

        @JvmStatic
        fun invokeAndWait(runnable: Runnable) {
            runnable.run()
        }
    }

    open fun peekEvent(): AWTEvent? = null
}

open class Toolkit {
    companion object {
        private val defaultToolkit = Toolkit()
        private val eventQueue = EventQueue()

        @JvmStatic
        fun getDefaultToolkit(): Toolkit = defaultToolkit
    }

    open fun getSystemEventQueue(): EventQueue = eventQueue
}
