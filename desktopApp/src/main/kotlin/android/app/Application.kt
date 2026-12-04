package android.app

import android.content.Context
import java.io.File

open class Application @JvmOverloads constructor(
    root: File = Context.getBaseDir(),
    sourceArchive: File? = null,
    internal val spiderProxyUrl: String? = null,
) : Context(root, sourceArchive) {
    interface ActivityLifecycleCallbacks
    open fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) = Unit
    open fun unregisterActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) = Unit
}
