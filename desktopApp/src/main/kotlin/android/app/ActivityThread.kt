package android.app

class ActivityThread {
    @JvmField val mActivities = mutableMapOf<Any, Any>()
    fun getApplication(): Application? = currentApplication()

    companion object {
        private val current = InheritableThreadLocal<Application>()
        private val threads = ThreadLocal.withInitial(::ActivityThread)

        @JvmStatic fun currentActivityThread(): ActivityThread = threads.get()
        @JvmStatic fun currentApplication(): Application? = current.get()
        @JvmStatic fun setCurrentApplication(application: Application?) {
            if (application == null) current.remove() else current.set(application)
        }
    }
}
