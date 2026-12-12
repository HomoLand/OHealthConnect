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
            val method = allMethods(instance.javaClass).firstOrNull { it.name == name && it.parameterCount == 0 }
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
        val method = allMethods(instance.javaClass).firstOrNull {
            it.name == name && it.parameterCount == args.size && it.parameterTypes.zip(args).all { (type, value) -> accepts(type, value) }
        } ?: throw NoSuchMethodException("${instance.javaClass.name}.$name/${args.size}")
        return invoke(method, instance, *args)
    }
    fun callStatic(clazz: Class<*>, name: String, vararg args: Any?): Any? {
        val method = allMethods(clazz).firstOrNull {
            Modifier.isStatic(it.modifiers) && it.name == name && it.parameterCount == args.size &&
                it.parameterTypes.zip(args).all { (type, value) -> accepts(type, value) }
        } ?: throw NoSuchMethodException("${clazz.name}.$name/${args.size}")
        method.isAccessible = true
        try { return method.invoke(null, *args) }
        catch (error: InvocationTargetException) { throw error.targetException }
    }
    fun readStatic(clazz: Class<*>, name: String): Any? = findField(clazz, name)?.let {
        it.isAccessible = true
        it.get(null)
    }
    fun callFirst(instance: Any, names: List<String>, vararg args: Any?): Boolean {
        for (name in names) try { call(instance, name, *args); return true }
        catch (_: NoSuchMethodException) { continue }
        catch (error: Exception) { BridgeLog.e("callback $name failed", error); return false }
        return false
    }
    fun set(instance: Any, property: String, value: Any?) {
        val name = "set" + property.replaceFirstChar { it.uppercase() }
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
    private fun accepts(type: Class<*>, value: Any?): Boolean {
        if (value == null) return !type.isPrimitive
        val boxed = when (type) {
            java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
            java.lang.Integer.TYPE -> java.lang.Integer::class.java
            java.lang.Long.TYPE -> java.lang.Long::class.java
            java.lang.Float.TYPE -> java.lang.Float::class.java
            java.lang.Double.TYPE -> java.lang.Double::class.java
            else -> type
        }
        return boxed.isInstance(value)
    }
    private fun invoke(method: Method, instance: Any, vararg args: Any?): Any? {
        method.isAccessible = true
        try { return method.invoke(instance, *args) }
        catch (error: InvocationTargetException) { throw error.targetException }
    }
}
