package com.example.artcompat.awt.event

import com.example.artcompat.awt.AWTEvent

open class InvocationEvent(
    source: Any? = null,
    id: Int = 0,
    val runnable: Runnable? = null
) : AWTEvent(source, id)
