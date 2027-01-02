package korvai

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList

/** A function of the prelude that neither waits nor calls any of the program. */
fun interface Simple {
    operator fun invoke(args: Array<Any?>, pos: Pos): Any?
}

/** The values of the prelude's types, whose constructors are [prelude], and its [Simple] functions. */
class Library(prelude: List<Ctor>) {
    private val ctors = prelude.associateBy { it.name }
    val dates = Dates(this)

    fun data(ctor: String, vararg fields: Any?) = DataV(ctors.getValue(ctor), arrayOf(*fields))
    fun some(v: Any?) = data("Some", v)

    fun isError(error: Any?, type: Any?) = (error as DataV).ctor.type == type
    val none get() = data("None")

    /** [v] as an `Option`, where null is `None`. */
    fun option(v: Any?) = if (v == null) none else some(v)

    private fun duration(nanos: Long) = Simple { a, pos -> DurationV(times(int(a[0], pos), nanos)) }

    /** Those of `StrictMath` give the same on every computer, so a deterministic run does too. The ones of `Math` that are used here do as well. */
    private fun maths(f: (Double) -> Double) = Simple { a, _ -> oneZero(f(a[0] as Double)) }

    private fun count(v: Any?, pos: Pos) = int(v, pos).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    /** An empty [separator] splits [s] into its characters, and leaves those whole that take two places. */
    private fun split(s: String, separator: String): List<String> =
        if (separator.isEmpty()) s.codePoints().toArray().map(Character::toString) else s.split(separator)

    /** By name, or by `Type.method`. */
    val functions: Map<String, Simple> = mapOf(
        "Any.toString" to Simple { a, _ -> show(a[0]) },
        // An error is itself: what its type is, it knows. After the arguments comes the type that is asked for.
        "asError" to Simple { a, _ -> a[0] },
        "invalidFor" to Simple { a, _ -> (a[1] as DataV).ctor.let { c -> data("Invalid", a[0], runtimeName(c.type) { c.shape }) } },
        "Invalid.any" to Simple { a, _ -> a[0] },
        "Problem.any" to Simple { a, _ -> a[0] },
        "brokenRule" to Simple { a, _ -> data("Broken", a[0]) },
        "RuleError.to" to Simple { a, _ -> if (isError(a[0], a[1])) some(a[0]) else none },
        "RuleError.message" to Simple { a, _ -> errorText(a[0]) },
        "Invalid.errors" to Simple { a, _ -> list((a[0] as DataV)[0]).map { (it as DataV)[1] }.filter { isError(it, a[1]) }.toPersistentList() },

        "Double.isFinite" to Simple { a, _ -> (a[0] as Double).isFinite() },
        "Int.toDouble" to Simple { a, pos -> int(a[0], pos).toDouble() },
        "Int.millis" to duration(1_000_000),
        "Int.second" to duration(1_000_000_000),
        "Int.seconds" to duration(1_000_000_000),
        "Int.minute" to duration(60_000_000_000),
        "Int.minutes" to duration(60_000_000_000),
        "Int.hour" to duration(3_600_000_000_000),
        "Int.hours" to duration(3_600_000_000_000),
        "Double.toInt" to Simple { a, _ -> (a[0] as Double).toLong() },
        "Double.abs" to maths(Math::abs),
        "Double.floor" to maths(Math::floor),
        "Double.ceil" to maths(Math::ceil),
        "Double.round" to maths { x -> Math.floor(x).let { if (x - it >= 0.5) it + 1 else it } },
        "Double.sqrt" to maths(Math::sqrt),
        "Double.pow" to Simple { a, _ -> oneZero(StrictMath.pow(a[0] as Double, a[1] as Double)) },
        "Double.exp" to maths(StrictMath::exp),
        "Double.log" to maths(StrictMath::log),
        "Double.sin" to maths(StrictMath::sin),
        "Double.cos" to maths(StrictMath::cos),
        "Double.tan" to maths(StrictMath::tan),
        "Duration.toMillis" to Simple { a, pos -> duration(a[0], pos).nanos / 1_000_000 },
        "Duration.toSeconds" to Simple { a, pos -> duration(a[0], pos).nanos / 1_000_000_000 },
        "Duration.toMinutes" to Simple { a, pos -> duration(a[0], pos).nanos / 60_000_000_000 },
        "Duration.toHours" to Simple { a, pos -> duration(a[0], pos).nanos / 3_600_000_000_000 },
        "String.size" to Simple { a, pos -> string(a[0], pos).length.toLong() },
        "String.isEmpty" to Simple { a, pos -> string(a[0], pos).isEmpty() },
        "String.contains" to Simple { a, pos -> string(a[1], pos) in string(a[0], pos) },
        "String.startsWith" to Simple { a, pos -> string(a[0], pos).startsWith(string(a[1], pos)) },
        "String.endsWith" to Simple { a, pos -> string(a[0], pos).endsWith(string(a[1], pos)) },
        "String.trim" to Simple { a, pos -> string(a[0], pos).trim() },
        "String.substring" to Simple { a, pos ->
            val s = string(a[0], pos)
            val start = int(a[1], pos).coerceIn(0, s.length.toLong()).toInt()
            s.substring(start, int(a[2], pos).coerceIn(start.toLong(), s.length.toLong()).toInt())
        },
        "String.replace" to Simple { a, pos -> string(a[0], pos).replace(string(a[1], pos), string(a[2], pos)) },
        "String.split" to Simple { a, pos -> split(string(a[0], pos), string(a[1], pos)).toPersistentList() },
        "String.toInt" to Simple { a, pos ->
            option(whole(string(a[0], pos)))
        },
        "String.toDouble" to Simple { a, pos ->
            option(decimal(string(a[0], pos)))
        },

        "String.toLower" to Simple { a, pos -> string(a[0], pos).lowercase() },
        "String.toUpper" to Simple { a, pos -> string(a[0], pos).uppercase() },
        "String.matches" to Simple { a, pos ->
            val pattern = string(a[1], pos)
            try {
                TextPattern.of(pattern).matches(string(a[0], pos))
            } catch (e: BadPattern) {
                throw Panic("the pattern ${brief(pattern, true)} makes no sense: ${e.message}", pos)
            }
        },
        "String.isPattern" to Simple { a, pos ->
            try {
                TextPattern.of(string(a[0], pos))
                true
            } catch (_: BadPattern) {
                false
            }
        },
        "String.isEmail" to Simple { a, pos -> string(a[0], pos).let { it.length <= 254 && EMAIL.matches(it) } },
        "String.isUrl" to Simple { a, pos -> isUrl(string(a[0], pos)) },
        "String.isUuid" to Simple { a, pos -> UUID.matches(string(a[0], pos)) },

        "String.toBytes" to Simple { a, pos -> BytesV(string(a[0], pos).toByteArray()) },

        "Bytes.size" to Simple { a, _ -> bytes(a[0]).size.toLong() },
        "Bytes.isEmpty" to Simple { a, _ -> bytes(a[0]).size == 0 },
        "Bytes.get" to Simple { a, pos -> bytes(a[0]).let { b -> int(a[1], pos).let { if (it in 0 until b.size) some(b[it.toInt()].toLong()) else none } } },
        "Bytes.take" to Simple { a, pos -> bytes(a[0]).let { b -> b.part(0, minOf(count(a[1], pos), b.size)) } },
        "Bytes.drop" to Simple { a, pos -> bytes(a[0]).let { b -> b.part(minOf(count(a[1], pos), b.size), b.size) } },
        "Bytes.concat" to Simple { a, pos -> bytes(a[0]).concat(bytes(a[1]), pos) },
        "Bytes.toText" to Simple { a, _ -> option(bytes(a[0]).text()) },
        "Bytes.toList" to Simple { a, _ -> bytes(a[0]).let { b -> List(b.size) { b[it].toLong() } }.toPersistentList() },

        "List.size" to Simple { a, _ -> list(a[0]).size.toLong() },
        "List.isEmpty" to Simple { a, _ -> list(a[0]).isEmpty() },
        "List.first" to Simple { a, _ -> list(a[0]).let { if (it.isEmpty()) none else some(it[0]) } },
        "List.last" to Simple { a, _ -> list(a[0]).let { if (it.isEmpty()) none else some(it.last()) } },
        "List.get" to Simple { a, pos -> list(a[0]).let { xs -> int(a[1], pos).let { if (it in xs.indices) some(xs[it.toInt()]) else none } } },
        "List.contains" to Simple { a, _ -> list(a[0]).contains(a[1]) },
        "List.take" to Simple { a, pos -> list(a[0]).take(count(a[1], pos)).toPersistentList() },
        "List.drop" to Simple { a, pos -> Suffix.drop(a[0], count(a[1], pos)) },
        "List.append" to Simple { a, _ -> list(a[0]).adding(a[1]) },
        "List.prepend" to Simple { a, _ -> list(a[0]).addingAt(0, a[1]) },
        "List.concat" to Simple { a, _ -> list(a[0]).addingAll(list(a[1])) },
        "List.distinct" to Simple { a, _ -> list(a[0]).distinct().toPersistentList() },
        "List.zip" to Simple { a, _ -> list(a[0]).zip(list(a[1])) { x, y -> TupleV(arrayOf(x, y)) }.toPersistentList() },
        "List.join" to Simple { a, pos -> list(a[0]).joinToString(string(a[1], pos)) { string(it, pos) } },
        "List.toBytes" to Simple { a, pos -> BytesV.of(list(a[0]), pos) },
        "List.sort" to Simple { a, _ -> list(a[0]).sortedWith(::order).toPersistentList() },
        "List.reverse" to Simple { a, _ -> list(a[0]).reversed().toPersistentList() },
        "emptyMap" to Simple { _, _ -> persistentMapOf<Any?, Any?>() },
        "Map.size" to Simple { a, _ -> map(a[0]).size.toLong() },
        "Map.put" to Simple { a, _ -> map(a[0]).putting(a[1], a[2]) },
        "Map.remove" to Simple { a, _ -> map(a[0]).removing(a[1]) },
        "Map.get" to Simple { a, _ -> map(a[0]).let { if (it.containsKey(a[1])) some(it[a[1]]) else none } },
        "Map.contains" to Simple { a, _ -> map(a[0]).containsKey(a[1]) },
        "Map.keys" to Simple { a, _ -> map(a[0]).keys.toPersistentList() },
        "Map.values" to Simple { a, _ -> map(a[0]).values.toPersistentList() },

        "assert" to Simple { a, pos -> if (!bool(a[0], pos)) throw Panic(string(a[1], pos), pos) },

        "Runtimes.live" to Simple { _, _ -> RuntimeStackV("live") },
        "Runtimes.deterministic" to Simple { a, pos ->
            val max = int(a[2], pos)
            if (max < 1) throw Panic("maxSteps must be at least 1, but it is $max", pos)
            DeterministicV(int(a[1], pos), max)
        },
        "actorName" to Simple { _, pos -> throw Panic("actorName must be called directly", pos) },
        "stopCuts" to Simple { a, pos -> throw Panic(string(a[0], pos), null, isReport = true) },
        "childKey" to Simple { a, pos -> ChildKeyV(string(a[0], pos)) },
        "ChildKey.name" to Simple { a, _ -> (a[0] as ChildKeyV).name },
        // These two only change the static type.
        "ChildKey.any" to Simple { a, _ -> a[0] },
        "ChildKey.claim" to Simple { a, _ -> a[1] },
    ) + dates.natives()

    private companion object {
        /** What the HTML standard has for `<input type="email">`. */
        private val EMAIL = "[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?".let { TextPattern.of("[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@$it([.]$it)*") }
        private val UUID = TextPattern.of("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

        private fun isUrl(s: String) = try {
            java.net.URI(s).let { u -> u.scheme?.lowercase().let { it == "http" || it == "https" } && !u.host.isNullOrEmpty() && u.port <= 65535 }
        } catch (_: java.net.URISyntaxException) {
            false
        }
    }
}

// ---- Checked casts, which only fail if the type checker has let something wrong through ----

internal fun expected(what: String, v: Any?, pos: Pos): Nothing = throw Panic("expected $what but found ${typeName(v)}", pos)
internal fun string(v: Any?, pos: Pos) = v as? String ?: expected("String", v, pos)
internal fun int(v: Any?, pos: Pos) = v as? Long ?: expected("Int", v, pos)
internal fun bool(v: Any?, pos: Pos) = v as? Boolean ?: expected("Boolean", v, pos)
internal fun duration(v: Any?, pos: Pos) = v as? DurationV ?: expected("Duration", v, pos)
internal fun bytes(v: Any?) = v as BytesV

@Suppress("UNCHECKED_CAST")
internal fun list(v: Any?) = v as PersistentList<Any?>

@Suppress("UNCHECKED_CAST")
internal fun map(v: Any?) = v as PersistentMap<Any?, Any?>

/** What a `RuleError` tells people. */
fun errorText(error: Any?): String = (error as DataV).let { e ->
    when (if (e.ctor.type == "prelude.BuiltinError") e.ctor.name else "") {
        "Broken" -> "does not meet ${e[0]}"
        "MissingField" -> "this is missing"
        "Expected" -> "expected ${e[0]}, found ${e[1]}"
        "Unreadable" -> e[0] as String
        else -> show(e)
    }
}

private val DOUBLE = Regex("[+-]?([0-9]+([.][0-9]+)?([eE][+-]?[0-9]+)?)")

/** What `String.toInt` gives, or null. Kotlin would take the digits of other scripts too. */
internal fun whole(s: String): Long? = s.takeIf { it.all { c -> c in '0'..'9' || c == '-' || c == '+' } }?.toLongOrNull()

/** What `String.toDouble` gives, or null. The JVM would also take white space, hexadecimal digits and "1.0f". */
internal fun decimal(s: String): Double? = s.takeIf(DOUBLE::matches)?.toDouble()?.takeIf(Double::isFinite)?.let(::oneZero)
