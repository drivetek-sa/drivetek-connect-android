package sa.drivetek.connect.tethering

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.util.Log

/**
 * Creates a Context whose package attribution is `com.android.shell`, matching the UID that the
 * Shizuku user service runs as. Android has no public API for this; framework calls made through
 * the plain user-service context would otherwise carry this app's package name and fail their
 * AppOps checks.
 */
internal object ShellContextCompat {
    private const val TAG = "DrivetekTethering"
    private const val SHELL_PACKAGE_NAME = "com.android.shell"

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    fun create(context: Context): Context {
        val baseContext = (context as? ContextWrapper)?.baseContext ?: context
        val contextImplClass = Class.forName("android.app.ContextImpl")
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val loadedApkClass = Class.forName("android.app.LoadedApk")
        val mainThread = contextImplClass.getDeclaredField("mMainThread").run {
            isAccessible = true
            get(baseContext)
        }
        val systemContext = activityThreadClass.getDeclaredMethod("getSystemContext")
            .invoke(mainThread) as Context
        val packageContext = systemContext.createPackageContext(
            SHELL_PACKAGE_NAME,
            Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY,
        )
        val loadedApk = contextImplClass.getDeclaredField("mPackageInfo").run {
            isAccessible = true
            get(packageContext)
        }
        val createAppContext = contextImplClass.declaredMethods.firstOrNull {
            it.name == "createAppContext" && it.parameterTypes.contentEquals(
                arrayOf(activityThreadClass, loadedApkClass, String::class.java),
            )
        } ?: contextImplClass.getDeclaredMethod(
            "createAppContext",
            activityThreadClass,
            loadedApkClass,
        )
        createAppContext.isAccessible = true

        return (if (createAppContext.parameterCount == 3) {
            createAppContext.invoke(null, mainThread, loadedApk, SHELL_PACKAGE_NAME)
        } else {
            createAppContext.invoke(null, mainThread, loadedApk)
        }) as Context
    }
}
