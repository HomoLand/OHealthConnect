package io.github.homoland.ohealthconnect.hook.oppo

import android.content.Context
import android.os.*
import io.github.homoland.ohealthconnect.BridgeLog
import java.lang.reflect.*

object OppoReflect {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    fun context(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()
    fun postMain(block: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block) }
    fun read(instance: Any, vararg names: String): Any? {
        for (name in names) {
            val method = allMethods(instance.javaClass)
                .filter {
                    it.name == name &&
                        it.parameterCount == 0 &&
                        !Modifier.isStatic(it.modifiers) &&
                        !it.isBridge &&
                        !it.isSynthetic &&
                        it.returnType != Void.TYPE
                }
                .firstOrNull()
            if (method != null) return invoke(method, instance)
            findField(instance.javaClass, name)?.let { it.isAccessible = true; return it.get(instance) }
        }
        return null
    }
    fun readString(instance: Any, vararg names: String) = read(instance, *names) as? String
    fun readField(instance: Any, vararg names: String): Any? {
        for (name in names) {
            findField(instance.javaClass, name)?.let { it.isAccessible = true; return it.get(instance) }
        }
        return null
    }
    fun readFieldString(instance: Any, vararg names: String) = readField(instance, *names) as? String
    fun call(instance: Any, name: String, vararg args: Any?): Any? {
        val method = allMethods(instance.javaClass)
            .mapNotNull { method ->
                if (method.name != name || method.parameterCount != args.size) return@mapNotNull null
                val score = scoreParameters(method.parameterTypes, args) ?: return@mapNotNull null
                method to score
            }
            .sortedWith(
                compareBy<Pair<Method, Int>>(
                    { Modifier.isStatic(it.first.modifiers) },
                    { it.first.isBridge || it.first.isSynthetic },
                    { it.second },
                    { declaringClassDistance(instance.javaClass, it.first.declaringClass) },
                    { signatureKey(it.first) },
                ),
            )
            .firstOrNull()
            ?.first
            ?: throw NoSuchMethodException("${instance.javaClass.name}.$name/${args.size}")
        return invoke(method, instance, *args)
    }
    fun callStatic(clazz: Class<*>, name: String, vararg args: Any?): Any? {
        val method = allMethods(clazz)
            .mapNotNull { method ->
                if (!Modifier.isStatic(method.modifiers) || method.name != name || method.parameterCount != args.size) {
                    return@mapNotNull null
                }
                val score = scoreParameters(method.parameterTypes, args) ?: return@mapNotNull null
                method to score
            }
            .sortedWith(
                compareBy<Pair<Method, Int>>(
                    { it.first.isBridge || it.first.isSynthetic },
                    { it.second },
                    { declaringClassDistance(clazz, it.first.declaringClass) },
                    { signatureKey(it.first) },
                ),
            )
            .firstOrNull()
            ?.first
            ?: throw NoSuchMethodException("${clazz.name}.$name/${args.size}")
        method.isAccessible = true
        try { return method.invoke(null, *args) }
        catch (error: InvocationTargetException) { throw error.targetException }
    }
    fun readStatic(clazz: Class<*>, name: String): Any? = findStaticField(clazz, name)?.let {
        it.isAccessible = true
        it.get(null)
    }
    private fun findStaticField(clazz: Class<*>, name: String): Field? {
        var type: Class<*>? = clazz
        while (type != null) {
            type.declaredFields.firstOrNull { it.name == name && Modifier.isStatic(it.modifiers) }?.let { return it }
            type = type.superclass
        }
        return null
    }
    fun callFirst(instance: Any, names: List<String>, vararg args: Any?): Boolean {
        for (name in names) try { call(instance, name, *args); return true }
        catch (_: NoSuchMethodException) { continue }
        catch (error: Exception) { BridgeLog.e("callback $name failed", error); return false }
        return false
    }
    fun newProxy(
        cl: ClassLoader,
        iface: Class<*>,
        handler: (method: Method, args: Array<Any?>?) -> Any?,
    ): Any = Proxy.newProxyInstance(cl, arrayOf(iface)) { proxy, method, args ->
        when {
            method.declaringClass == Any::class.java -> when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "OHBProxy(${iface.simpleName})"
                else -> null
            }
            else -> handler(method, args)
        }
    }
    fun set(instance: Any, property: String, value: Any?) {
        val name = "set" + property.replaceFirstChar { it.uppercase(java.util.Locale.ROOT) }
        try { call(instance, name, value) }
        catch (_: NoSuchMethodException) {
            val field = findField(instance.javaClass, property) ?: throw NoSuchFieldException("${instance.javaClass.name}.$property")
            field.isAccessible = true
            field.set(instance, value)
        }
    }
    /** Instantiates a class even when R8/ProGuard has stripped its zero-arg constructor. */
    fun allocateInstance(clazz: Class<*>): Any {
        runCatching {
            return clazz.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }
        runCatching {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, clazz)!!
        }
        runCatching {
            val getConstructorId = java.io.ObjectStreamClass::class.java.getDeclaredMethod(
                "getConstructorId",
                Class::class.java,
            ).apply { isAccessible = true }
            val constructorId = (getConstructorId.invoke(null, Any::class.java) as Number).toLong()
            val newInstance = java.io.ObjectStreamClass::class.java.getDeclaredMethod(
                "newInstance",
                Class::class.java,
                Long::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            return newInstance.invoke(null, clazz, constructorId)!!
        }
        runCatching {
            val newInstance = java.io.ObjectInputStream::class.java.getDeclaredMethod(
                "newInstance",
                Class::class.java,
                Class::class.java,
            ).apply { isAccessible = true }
            return newInstance.invoke(null, clazz, Any::class.java)!!
        }
        throw IllegalStateException("cannot instantiate ${clazz.name}")
    }
    fun fieldByType(instance: Any, className: String) = fields(instance).firstOrNull { it.first.type.name == className }?.second
    fun fields(instance: Any): Sequence<Pair<Field, Any?>> = sequence {
        var type: Class<*>? = instance.javaClass
        while (type != null) {
            for (field in type.declaredFields) {
                field.isAccessible = true
                yield(field to field.get(instance))
            }
            type = type.superclass
        }
    }
    fun allMethods(clazz: Class<*>): List<Method> {
        val methods = mutableListOf<Method>()
        var type: Class<*>? = clazz
        while (type != null) { methods += type.declaredMethods; type = type.superclass }
        return methods
    }
    private fun findField(clazz: Class<*>, name: String): Field? {
        var type: Class<*>? = clazz
        while (type != null) {
            type.declaredFields.firstOrNull { it.name == name }?.let { return it }
            type = type.superclass
        }
        return null
    }
    private fun scoreParameters(paramTypes: Array<Class<*>>, args: Array<out Any?>): Int? {
        var total = 0
        for (i in paramTypes.indices) {
            val s = scoreParameter(paramTypes[i], args[i]) ?: return null
            total += s
        }
        return total
    }
    private fun scoreParameter(type: Class<*>, value: Any?): Int? {
        if (value == null) {
            if (type.isPrimitive) return null
            if (type == Any::class.java) return 2000
            if (type.isInterface) return 1500 - interfaceDepth(type).coerceAtMost(100)
            return 1000 - classDepth(type).coerceAtMost(100)
        }
        val argClass = value.javaClass
        if (type == argClass) return 0
        if (type.isPrimitive) {
            val exactWrapper = primitiveWrapper(type)
            if (exactWrapper == argClass) return 1
            return wideningDistance(argClass, type)
        }
        if (!type.isAssignableFrom(argClass)) return null
        if (type == Any::class.java) return 200
        val dist = supertypeDistance(argClass, type) ?: 50
        return 10 + dist * 2 + if (type.isInterface) 1 else 0
    }
    private fun primitiveWrapper(type: Class<*>): Class<*>? = when (type) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        else -> null
    }
    private fun wideningDistance(argClass: Class<*>, targetPrimitive: Class<*>): Int? {
        val steps = when (argClass) {
            java.lang.Byte::class.java -> when (targetPrimitive) {
                java.lang.Short.TYPE -> 1
                java.lang.Integer.TYPE -> 2
                java.lang.Long.TYPE -> 3
                java.lang.Float.TYPE -> 4
                java.lang.Double.TYPE -> 5
                else -> null
            }
            java.lang.Short::class.java, java.lang.Character::class.java -> when (targetPrimitive) {
                java.lang.Integer.TYPE -> 1
                java.lang.Long.TYPE -> 2
                java.lang.Float.TYPE -> 3
                java.lang.Double.TYPE -> 4
                else -> null
            }
            java.lang.Integer::class.java -> when (targetPrimitive) {
                java.lang.Long.TYPE -> 1
                java.lang.Float.TYPE -> 2
                java.lang.Double.TYPE -> 3
                else -> null
            }
            java.lang.Long::class.java -> when (targetPrimitive) {
                java.lang.Float.TYPE -> 1
                java.lang.Double.TYPE -> 2
                else -> null
            }
            java.lang.Float::class.java -> when (targetPrimitive) {
                java.lang.Double.TYPE -> 1
                else -> null
            }
            else -> null
        } ?: return null
        return 1 + steps
    }
    private fun supertypeDistance(from: Class<*>, target: Class<*>): Int? {
        if (from == target) return 0
        val visited = HashSet<Class<*>>()
        val queue = ArrayDeque<Pair<Class<*>, Int>>()
        queue.addLast(from to 0)
        visited.add(from)
        while (queue.isNotEmpty()) {
            val (cur, dist) = queue.removeFirst()
            cur.superclass?.let { sup ->
                if (sup == target) return dist + 1
                if (visited.add(sup)) queue.addLast(sup to dist + 1)
            }
            for (iface in cur.interfaces) {
                if (iface == target) return dist + 1
                if (visited.add(iface)) queue.addLast(iface to dist + 1)
            }
        }
        return null
    }
    private fun classDepth(type: Class<*>): Int {
        var depth = 0
        var cur: Class<*>? = type
        while (cur != null && cur != Any::class.java) {
            depth++
            cur = cur.superclass
        }
        return depth
    }
    private fun interfaceDepth(iface: Class<*>): Int {
        val parents = iface.interfaces
        if (parents.isEmpty()) return 1
        return 1 + parents.maxOf { interfaceDepth(it) }
    }
    private fun declaringClassDistance(instanceClass: Class<*>, declaringClass: Class<*>): Int {
        var dist = 0
        var cur: Class<*>? = instanceClass
        while (cur != null) {
            if (cur == declaringClass) return dist
            dist++
            cur = cur.superclass
        }
        return Int.MAX_VALUE
    }
    private fun signatureKey(method: Method): String =
        method.parameterTypes.joinToString(",") { it.name }
    private fun invoke(method: Method, instance: Any, vararg args: Any?): Any? {
        method.isAccessible = true
        try { return method.invoke(instance, *args) }
        catch (error: InvocationTargetException) { throw error.targetException }
    }
}
