package com.anthropic.rattle.ide.rattle.resolve

import com.intellij.openapi.util.Key
import com.intellij.openapi.util.ModificationTracker
import com.intellij.psi.PsiElement
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager

/**
 * An answer about an element that is kept on the element, and that may need itself on the way: an import of a
 * block that names itself, a macro whose expansion calls it again, an alias of itself.
 *
 * The answer that needs itself gets [onCycle] in the place of itself, and neither it nor any answer that was
 * being worked out around it is kept: each is right only for the question that was asked first. The platform's
 * `RecursionManager` does the same, but it is not asked: a cycle is noticed here before a kept value is entered
 * a second time, so that a caller who keeps values of its own (the inference of types, which asks for names in
 * the middle of its work) never hears of a cycle that is not its own.
 */
internal object RattleCycles {
    private class State {
        val active = HashSet<Pair<Any, PsiElement>>()
        var broken = 0
    }

    private val state = ThreadLocal.withInitial { State() }

    /**
     * The value of [key] for [element], worked out by [compute] and kept until one of [dependencies] changes.
     * [dependencies] is asked after [compute], so it may depend on what was found.
     */
    fun <T> cached(element: PsiElement, key: Key<CachedValue<T>>, onCycle: T, dependencies: () -> Array<Any>, compute: () -> T): T {
        val marker = Pair<Any, PsiElement>(key, element)
        val asking = state.get()
        if (marker in asking.active) {
            asking.broken++
            return onCycle
        }
        return CachedValuesManager.getManager(element.project).getCachedValue(element, key, {
            // the value may be worked out again later, on another thread: the state is that thread's
            val working = state.get()
            working.active += marker
            val before = working.broken
            try {
                val value = compute()
                if (working.broken != before) {
                    CachedValueProvider.Result.create(value, ModificationTracker.EVER_CHANGED)
                } else {
                    CachedValueProvider.Result.create(value, *dependencies())
                }
            } finally {
                working.active -= marker
            }
        }, false)
    }
}
