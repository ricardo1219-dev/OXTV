package android.app

import android.content.Context
import com.github.catvod.net.Net
import java.io.File

open class Application @JvmOverloads constructor(
    root: File = Context.getBaseDir(),
    sourceArchive: File? = null,
    internal val spiderProxyUrl: String? = null,
) : Context(root, sourceArchive) {
    internal var spiderNet: Net? = null
    internal var spiderLocalRoot: File = root

    interface ActivityLifecycleCallbacks
    open fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) = Unit
    open fun unregisterActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) = Unit
}
