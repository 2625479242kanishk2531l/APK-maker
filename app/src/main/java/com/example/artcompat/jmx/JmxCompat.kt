package com.example.artcompat.jmx

open class Notification(
    private val type: String = "",
    private val source: Any? = null,
    private val sequenceNumber: Long = 0L,
    private val message: String? = null
) {
    private var userData: Any? = null

    fun getType(): String = type
    fun getSource(): Any? = source
    fun getSequenceNumber(): Long = sequenceNumber
    fun getMessage(): String? = message
    fun getUserData(): Any? = userData
    fun setUserData(userData: Any?) {
        this.userData = userData
    }
}

interface NotificationFilter {
    fun isNotificationEnabled(notification: Notification?): Boolean
}

interface NotificationListener {
    fun handleNotification(notification: Notification?, handback: Any?)
}

interface NotificationEmitter {
    fun addNotificationListener(
        listener: NotificationListener?,
        filter: NotificationFilter?,
        handback: Any?
    )

    fun removeNotificationListener(listener: NotificationListener?)
}
