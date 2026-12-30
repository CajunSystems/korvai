package korvai

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.toPersistentList

/** All of [base] but its first [from] items, which are not copied. To go through a list with `[first, ..rest]` would take quadratic time otherwise. */
@Suppress("OVERRIDE_DEPRECATION")
internal class Suffix private constructor(private val base: PersistentList<Any?>, private val from: Int) : AbstractList<Any?>(), PersistentList<Any?> {
    override val size get() = base.size - from
    override fun get(index: Int): Any? {
        if (index < 0) throw IndexOutOfBoundsException(index)
        return base[from + index]
    }
    override fun iterator() = base.listIterator(from)
    override fun subList(fromIndex: Int, toIndex: Int): ImmutableList<Any?> {
        if (fromIndex < 0) throw IndexOutOfBoundsException(fromIndex)
        return base.subList(from + fromIndex, from + toIndex)
    }

    override fun adding(element: Any?): PersistentList<Any?> = Suffix(base.adding(element), from)
    override fun addingAll(elements: Collection<Any?>): PersistentList<Any?> = Suffix(base.addingAll(elements), from)

    private fun copy() = copy(base, from)
    override fun builder() = copy().builder()
    override fun removing(element: Any?) = copy().removing(element)
    override fun removingAll(elements: Collection<Any?>) = copy().removingAll(elements)
    override fun removingAll(predicate: (Any?) -> Boolean) = copy().removingAll(predicate)
    override fun retainingAll(elements: Collection<Any?>) = copy().retainingAll(elements)
    override fun cleared() = base.cleared()
    override fun addingAllAt(index: Int, elements: Collection<Any?>) = copy().addingAllAt(index, elements)
    override fun replacingAt(index: Int, element: Any?) = copy().replacingAt(index, element)
    override fun addingAt(index: Int, element: Any?) = copy().addingAt(index, element)
    override fun removingAt(index: Int) = copy().removingAt(index)

    override fun add(element: Any?) = adding(element)
    override fun addAll(elements: Collection<Any?>) = addingAll(elements)
    override fun remove(element: Any?) = removing(element)
    override fun removeAll(elements: Collection<Any?>) = removingAll(elements)
    override fun removeAll(predicate: (Any?) -> Boolean) = removingAll(predicate)
    override fun retainAll(elements: Collection<Any?>) = retainingAll(elements)
    override fun clear() = cleared()
    override fun addAll(index: Int, elements: Collection<Any?>) = addingAllAt(index, elements)
    override fun set(index: Int, element: Any?) = replacingAt(index, element)
    override fun add(index: Int, element: Any?) = addingAt(index, element)
    override fun removeAt(index: Int) = removingAt(index)

    companion object {
        /** Up to so many items are copied anyway. */
        private const val SMALL = 32

        private fun copy(base: PersistentList<Any?>, from: Int) = base.subList(from, base.size).toPersistentList()

        /**
         * [xs] without the first [count] items, or as many as there are. Copies what is left once that is less than what it would keep
         * in memory for nothing. As that many were dropped before, dropping one after the other takes linear time.
         */
        @JvmStatic
        fun drop(xs: Any?, count: Int): Any {
            val all = list(xs)
            if (count <= 0) return all
            if (count >= all.size) return all.cleared()
            val base = if (all is Suffix) all.base else all
            val from = count + if (all is Suffix) all.from else 0
            val left = base.size - from
            return if (left <= SMALL || left < from) copy(base, from) else Suffix(base, from)
        }

        /** Whether [xs] has [size] items, or at least that many if there can be [more]. For list patterns. */
        @JvmStatic
        fun fits(xs: Any?, size: Int, more: Boolean) = list(xs).size.let { if (more) it >= size else it == size }

        @JvmStatic
        fun item(xs: Any?, index: Int) = list(xs)[index]
    }
}
