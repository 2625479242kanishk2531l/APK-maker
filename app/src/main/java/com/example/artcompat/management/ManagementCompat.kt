package com.example.artcompat.management

enum class MemoryType {
    HEAP,
    NON_HEAP
}

open class MemoryUsage(
    val init: Long = 0L,
    val used: Long = 0L,
    val committed: Long = 0L,
    val max: Long = -1L
)

interface CompilationMXBean {
    fun getName(): String
    fun isCompilationTimeMonitoringSupported(): Boolean
    fun getTotalCompilationTime(): Long
}

interface GarbageCollectorMXBean {
    fun getName(): String
    fun isValid(): Boolean
    fun getMemoryPoolNames(): Array<String>
    fun getCollectionCount(): Long
    fun getCollectionTime(): Long
}

interface MemoryMXBean {
    fun getHeapMemoryUsage(): MemoryUsage
    fun getNonHeapMemoryUsage(): MemoryUsage
    fun gc()
}

interface MemoryPoolMXBean {
    fun getName(): String
    fun getType(): MemoryType
    fun getUsage(): MemoryUsage
    fun isUsageThresholdSupported(): Boolean
    fun setUsageThreshold(threshold: Long)
    fun isCollectionUsageThresholdSupported(): Boolean
    fun setCollectionUsageThreshold(threshold: Long)
}

interface RuntimeMXBean {
    fun getName(): String
    fun getVmName(): String
    fun getVmVersion(): String
    fun getUptime(): Long
    fun getStartTime(): Long
    fun getInputArguments(): List<String>
}

open class ThreadInfo(
    private val threadId: Long,
    private val threadName: String,
    private val threadState: Thread.State,
    private val stackTrace: Array<StackTraceElement>,
    private val lockName: String? = null,
    private val lockOwnerId: Long = -1L,
    private val lockOwnerName: String? = null,
    private val suspended: Boolean = false,
    private val inNative: Boolean = false
) {
    fun getThreadId(): Long = threadId
    fun getThreadName(): String = threadName
    fun getThreadState(): Thread.State = threadState
    fun getStackTrace(): Array<StackTraceElement> = stackTrace
    fun getLockName(): String? = lockName
    fun getLockOwnerId(): Long = lockOwnerId
    fun getLockOwnerName(): String? = lockOwnerName
    fun isSuspended(): Boolean = suspended
    fun isInNative(): Boolean = inNative
}

interface ThreadMXBean {
    fun setThreadCpuTimeEnabled(enable: Boolean)
    fun isThreadCpuTimeEnabled(): Boolean
    fun isCurrentThreadCpuTimeSupported(): Boolean
    fun getCurrentThreadCpuTime(): Long
    fun getCurrentThreadUserTime(): Long
    fun getAllThreadIds(): LongArray
    fun getThreadInfo(ids: LongArray, maxDepth: Int): Array<ThreadInfo?>
    fun dumpAllThreads(lockedMonitors: Boolean, lockedSynchronizers: Boolean): Array<ThreadInfo>
}

object ManagementFactory {
    private val startMs = System.currentTimeMillis()

    private val compilationBean = object : CompilationMXBean {
        override fun getName(): String = "ART JIT"
        override fun isCompilationTimeMonitoringSupported(): Boolean = false
        override fun getTotalCompilationTime(): Long = -1L
    }

    private val memoryBean = object : MemoryMXBean {
        override fun getHeapMemoryUsage(): MemoryUsage {
            val rt = Runtime.getRuntime()
            val total = rt.totalMemory()
            val used = (total - rt.freeMemory()).coerceAtLeast(0L)
            return MemoryUsage(init = total, used = used, committed = total, max = rt.maxMemory())
        }

        override fun getNonHeapMemoryUsage(): MemoryUsage = MemoryUsage()

        override fun gc() {
            Runtime.getRuntime().gc()
        }
    }

    private val runtimeBean = object : RuntimeMXBean {
        override fun getName(): String = "android-art"
        override fun getVmName(): String = System.getProperty("java.vm.name") ?: "Dalvik"
        override fun getVmVersion(): String = System.getProperty("java.vm.version") ?: "2.1.0"
        override fun getUptime(): Long = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        override fun getStartTime(): Long = startMs
        override fun getInputArguments(): List<String> = emptyList()
    }

    private val threadBean = object : ThreadMXBean {
        @Volatile
        private var cpuEnabled = false

        override fun setThreadCpuTimeEnabled(enable: Boolean) {
            cpuEnabled = enable
        }

        override fun isThreadCpuTimeEnabled(): Boolean = cpuEnabled

        override fun isCurrentThreadCpuTimeSupported(): Boolean = false

        override fun getCurrentThreadCpuTime(): Long = 0L

        override fun getCurrentThreadUserTime(): Long = 0L

        @Suppress("DEPRECATION")
        override fun getAllThreadIds(): LongArray {
            return Thread.getAllStackTraces().keys.map { it.id }.toLongArray()
        }

        @Suppress("DEPRECATION")
        override fun getThreadInfo(ids: LongArray, maxDepth: Int): Array<ThreadInfo?> {
            val traces = Thread.getAllStackTraces()
            val byId = traces.entries.associateBy { it.key.id }
            return Array(ids.size) { idx ->
                val entry = byId[ids[idx]] ?: return@Array null
                val stack = if (maxDepth == Int.MAX_VALUE || entry.value.size <= maxDepth) {
                    entry.value
                } else {
                    entry.value.copyOf(maxDepth.coerceAtLeast(0))
                }
                ThreadInfo(
                    threadId = entry.key.id,
                    threadName = entry.key.name,
                    threadState = entry.key.state,
                    stackTrace = stack
                )
            }
        }

        @Suppress("DEPRECATION")
        override fun dumpAllThreads(
            lockedMonitors: Boolean,
            lockedSynchronizers: Boolean
        ): Array<ThreadInfo> {
            return Thread.getAllStackTraces().entries.map { (thread, stack) ->
                ThreadInfo(
                    threadId = thread.id,
                    threadName = thread.name,
                    threadState = thread.state,
                    stackTrace = stack
                )
            }.toTypedArray()
        }
    }

    @JvmStatic
    fun getCompilationMXBean(): CompilationMXBean = compilationBean

    @JvmStatic
    fun getGarbageCollectorMXBeans(): List<GarbageCollectorMXBean> = emptyList()

    @JvmStatic
    fun getMemoryMXBean(): MemoryMXBean = memoryBean

    @JvmStatic
    fun getMemoryPoolMXBeans(): List<MemoryPoolMXBean> = emptyList()

    @JvmStatic
    fun getRuntimeMXBean(): RuntimeMXBean = runtimeBean

    @JvmStatic
    fun getThreadMXBean(): ThreadMXBean = threadBean
}
