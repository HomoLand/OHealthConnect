package io.github.homoland.ohealthconnect.hook

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

internal object XposedApi {
    @Volatile
    var module: XposedModule? = null

    fun findClass(cl: ClassLoader, name: String): Class<*> = Class.forName(name, false, cl)

    fun hookAll(clazz: Class<*>, name: String, handler: (XposedInterface.Chain) -> Any?): Int {
        val m = checkNotNull(module) { "XposedModule not initialized" }
        val concrete = clazz.declaredMethods.filter {
            it.name == name && !java.lang.reflect.Modifier.isAbstract(it.modifiers)
        }
        val methods = concrete.filter { !it.isBridge && !it.isSynthetic }.ifEmpty { concrete }
        check(methods.isNotEmpty()) { "Missing method ${clazz.name}.$name" }
        methods.forEach { method ->
            m.hook(method).intercept { chain -> handler(chain) }
        }
        return methods.size
    }

    fun hookBefore(clazz: Class<*>, name: String, before: (XposedInterface.Chain) -> Unit) {
        hookAll(clazz, name) { chain ->
            before(chain)
            chain.proceed()
        }
    }

    fun hookAfter(clazz: Class<*>, name: String, after: (XposedInterface.Chain, Any?) -> Any?) {
        hookAll(clazz, name) { chain ->
            val result = chain.proceed()
            after(chain, result)
        }
    }
}
