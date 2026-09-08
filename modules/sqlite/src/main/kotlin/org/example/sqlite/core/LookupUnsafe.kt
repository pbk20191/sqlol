package org.example.sqlite.core

import sun.misc.Unsafe
import java.lang.invoke.MethodHandles

/**
 * A trusted [MethodHandles.Lookup] provider with TWO strategies, tried in order **per target**:
 *
 *  1. **Opened module** - `MethodHandles.privateLookupIn(target, lookup())`. Supported and
 *     spec-clean. It succeeds whenever the target's module opens the target's package to us -
 *     which for anything on the **classpath** is automatic, because the unnamed module is open
 *     to everyone and we are in it too. No JVM flags, no warnings.
 *  2. **sun.misc.Unsafe** - grab `MethodHandles.Lookup.IMPL_LOOKUP` (the trusted lookup) via
 *     staticFieldBase/staticFieldOffset. Works even when the target's package is closed, but
 *     rides APIs deprecated for removal; when the JDK finally drops them this strategy dies and
 *     only (1) remains.
 *
 * ### Why (1) is tried per target, with no up-front probe
 * This used to probe once at init with `privateLookupIn(Thread.class, ...)` and cache the answer.
 * That asked the wrong question: `java.lang` is in `java.base`, which opens to nobody without
 * `--add-opens`, so strategy (1) was recorded as unavailable **even for targets we can reach
 * perfectly well**. Every call then fell through to (2), and on our target JVM (JEP 491,
 * JDK 24+) that prints
 * `WARNING: A terminally deprecated method in sun.misc.Unsafe has been called` to stderr
 * (measured on 27-ea). Openness is a property of the **target's** package, not a global fact,
 * so it has to be asked about the target.
 *
 * Strategy (2) is initialized **lazily** for the same reason: a caller that only ever touches
 * open targets must not pay the warning - or touch `Unsafe` at all.
 *
 * Both failing throws from [lookupIn] with the causes retained - never an
 * ExceptionInInitializerError (an eager `object` init would poison every consumer).
 */
internal object LookupUnsafe {

    /** IMPL_LOOKUP, or null with [unsafeFailure] set. Lazy: untouched unless a closed target needs it. */
    private val trusted: MethodHandles.Lookup? by lazy(::grabImplLookup)

    private var unsafeFailure: Throwable? = null

    private fun grabImplLookup(): MethodHandles.Lookup? = try {
        @Suppress("DEPRECATION")
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe")
            .apply { isAccessible = true } // sun.misc is opened by jdk.unsupported: no flags needed
            .get(null) as Unsafe
        val implLookup = MethodHandles.Lookup::class.java.getDeclaredField("IMPL_LOOKUP")
        // staticFieldBase, NOT the Class object: passing the class as the base only works
        // by HotSpot coincidence; the Unsafe contract routes statics through the base.
        @Suppress("DEPRECATION")
        unsafe.getObject(
            unsafe.staticFieldBase(implLookup),
            unsafe.staticFieldOffset(implLookup),
        ) as MethodHandles.Lookup
    } catch (t: Throwable) {
        unsafeFailure = t
        null
    }

    /** The `Unsafe` leg. **Touching this initializes it** - prefer [strategyFor] when you have a target. */
    val unsafeAvailable: Boolean get() = trusted != null

    /** Why the `Unsafe` leg is unavailable, if it was tried and failed. */
    val failure: Throwable? get() = if (trusted == null) unsafeFailure else null

    /** Which strategy [lookupIn] would use for [target]: `"opened"`, `"unsafe"`, or `"none"`. */
    fun strategyFor(target: Class<*>): String = when {
        openedLookupIn(target) != null -> "opened"
        trusted != null -> "unsafe"
        else -> "none"
    }

    /** Can [lookupIn] serve [target]? */
    fun isSupported(target: Class<*>): Boolean = strategyFor(target) != "none"

    /**
     * A lookup with PRIVATE access in [target].
     *
     * The opened-module lookup is minted **per target** ([MethodHandles.Lookup.in] would drop
     * PRIVATE across classes, so it cannot be cached and teleported). The IMPL_LOOKUP, by
     * contrast, keeps its trust across [MethodHandles.Lookup.in].
     */
    fun lookupIn(target: Class<*>): MethodHandles.Lookup {
        openedLookupIn(target)?.let { return it }
        trusted?.let { return it.`in`(target) }
        throw IllegalStateException(
            "No trusted lookup for ${target.name}: its module must open ${target.packageName} " +
                "(e.g. --add-opens=<module>/${target.packageName}=ALL-UNNAMED), " +
                "or sun.misc.Unsafe must be usable (jdk.unsupported)",
            failure,
        )
    }

    private fun openedLookupIn(target: Class<*>): MethodHandles.Lookup? =
        try {
            MethodHandles.privateLookupIn(target, MethodHandles.lookup())
        } catch (_: Throwable) {
            null
        }
}
