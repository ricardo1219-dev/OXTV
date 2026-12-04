package android.content

import android.app.ActivityThread
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Looper
import java.io.File

open class Context @JvmOverloads constructor(
    internal val root: File = getBaseDir(),
    private val sourceArchive: File? = null,
) {
    @Volatile private var loader: ClassLoader? = null

    open fun getApplicationContext(): Context = this
    open fun getBaseContext(): Context = this
    open fun getFilesDir(): File = directory("files")
    open fun getCacheDir(): File = directory("cache")
    open fun getCodeCacheDir(): File = directory("code_cache")
    open fun getNoBackupFilesDir(): File = directory("no_backup")
    open fun getExternalFilesDir(type: String?): File = directory("external/files").resolve(safeName(type ?: "default"))
        .apply { ensureDirectory() }
    open fun getExternalCacheDir(): File = directory("external/cache")
    open fun getDir(name: String, mode: Int): File = directory("app_${safeName(name)}")
    open fun getDatabasePath(name: String): File = directory("databases").resolve(safeName(name))
    open fun getPackageName(): String = "com.znyh.muti.ox.tv"
    open fun getOpPackageName(): String = getPackageName()
    open fun getFileStreamPath(name: String): File = getFilesDir().resolve(safeName(name))
    open fun getClassLoader(): ClassLoader = loader ?: Thread.currentThread().contextClassLoader ?: javaClass.classLoader
    fun setClassLoader(value: ClassLoader) { loader = value }

    open fun getAssets(): AssetManager = assets
    open fun getResources(): Resources = resources
    open fun getPackageManager(): PackageManager = packageManager
    open fun getApplicationInfo(): ApplicationInfo = ApplicationInfo().apply {
        packageName = getPackageName()
        sourceDir = sourceArchive?.path.orEmpty()
        dataDir = root.path
        nativeLibraryDir = root.resolve("lib").path
    }
    open fun getContentResolver(): ContentResolver = ContentResolver(this)
    open fun getMainLooper(): Looper = Looper.getMainLooper()
    open fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        SharedPreferences.Mem.get(root, name ?: "default")
    open fun getString(id: Int): String = resources.getString(id)
    open fun getSystemService(name: String): Any? = null

    private fun directory(name: String): File = root.resolve(name).apply { ensureDirectory() }

    private fun File.ensureDirectory() {
        check(isDirectory || mkdirs() || isDirectory) { "无法创建蜘蛛目录" }
    }

    private fun safeName(name: String): String {
        require(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name)
        return name
    }

    companion object {
        const val MODE_PRIVATE = 0
        private val assets = AssetManager()
        private val resources = Resources()
        private val packageManager = PackageManager()

        @JvmStatic fun getBaseDir(): File = ActivityThread.currentApplication()?.root
            ?: File(System.getProperty("java.io.tmpdir"), "oxtv-context")
    }
}
