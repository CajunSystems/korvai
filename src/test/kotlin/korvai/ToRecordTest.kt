package korvai

import kotlin.test.Test
import kotlin.test.assertEquals

/** `toRecord`, which makes a record from texts. What it shares with `parseJson` is in [JsonTest]. */
class ToRecordTest : KorvaiTest() {
    private val decls = """
        type OrderError = BadSku | NoneOrdered | LateDay
        value Sku(text: String) where text.matches("[A-Z]{2}-[0-9]{4}") else BadSku
        value Quantity(count: Int) where count > 0 else NoneOrdered
        record Order(sku: Sku, quantity: Quantity, day: Date, note: Option[String])
          where quantity.count < 100 || note != None else LateDay
        record All(i: Int, d: Double, s: String, b: Boolean, day: Date, time: Time, at: Instant, type_: String)
        record Maybe(i: Option[Int], s: Option[String], sku: Option[Sku], day: Option[Date])
        record One(s: String)
        record Pair[A](first: A, second: A)
        fun texts(all: List[(String, String)]): Map[String, String] = all.fold(emptyMap(), { m, (k, v) -> m.put(k, v) })
        fun told[A](body: () -> A / {Fail[Invalid[Any]]}): String = recover({ body().toString }) { e -> e.message }
    """

    @Test
    fun `texts become the fields`() = assertEquals(
        """
        All(-3, 2.0, "", true, 2026-12-30, 14:05:00, 2026-12-30T12:05:00Z, "x")
        Order(Sku("AB-1234"), Quantity(3), 2026-12-30, None)
        Pair(1, 2)
        Pair(Sku("AB-1234"), Sku("CD-0001"))
        One("3")
        """.trimIndent(),
        main(
            """
            println(told { texts([("i", "-3"), ("d", "2"), ("s", ""), ("b", "true"), ("day", "2026-12-30"), ("time", "14:05"), ("at", "2026-12-30T14:05:00+02:00"), ("type", "x"), ("more", "?")]).toRecord[All]() })
            println(told { val o: Order = texts([("sku", "AB-1234"), ("quantity", "3"), ("day", "2026-12-30")]).toRecord; o })
            println(told { texts([("first", "1"), ("second", "2")]).toRecord[Pair[Int]]() })
            println(told { texts([("first", "AB-1234"), ("second", "CD-0001")]).toRecord[Pair[Sku]]() })
            println(told { texts([("s", "3")]).toRecord[One]() })
            """,
            decls,
        ),
    )

    @Test
    fun `all that is wrong comes at once, with its field`() = assertEquals(
        """
        sku: BadSku
        quantity: expected Int, found "two"
        day: expected a date such as 2026-12-30, found "2026-13-01"
        --
        quantity: NoneOrdered
        day: this is missing
        --
        LateDay
        --
        i: expected Int, found ""
        d: expected Double, found "NaN"
        s: this is missing
        b: expected true or false, found "True"
        day: expected a date such as 2026-12-30, found " 2026-12-30"
        time: expected a time such as 14:05:00, found "24:00"
        at: expected a time with its offset, such as 2026-12-30T14:05:00Z, found "2026-12-30T14:05:00"
        type: this is missing
        --
        i: expected Int, found "9223372036854775808"
        """.trimIndent(),
        main(
            """
            println(told { texts([("sku", "ab"), ("quantity", "two"), ("day", "2026-13-01")]).toRecord[Order]() })
            println("--")
            println(told { texts([("sku", "AB-1234"), ("quantity", "0")]).toRecord[Order]() })
            println("--")
            println(told { texts([("sku", "AB-1234"), ("quantity", "100"), ("day", "2026-12-30"), ("note", "")]).toRecord[Order]() })
            println("--")
            println(told { texts([("i", ""), ("d", "NaN"), ("b", "True"), ("day", " 2026-12-30"), ("time", "24:00"), ("at", "2026-12-30T14:05:00")]).toRecord[All]() })
            println("--")
            println(told { texts([("i", "9223372036854775808")]).toRecord[Maybe]() })
            """,
            decls,
        ),
    )

    @Test
    fun `what is left out is None for an Option`() = assertEquals(
        """
        Maybe(None, None, None, None)
        Maybe(None, None, None, None)
        Maybe(Some(1), Some(" "), Some(Sku("AB-1234")), Some(2026-12-30))
        sku: BadSku
        """.trimIndent(),
        main(
            """
            println(told { emptyMap().toRecord[Maybe]() })
            println(told { texts([("i", ""), ("s", ""), ("sku", ""), ("day", "")]).toRecord[Maybe]() })
            println(told { texts([("i", "1"), ("s", " "), ("sku", "AB-1234"), ("day", "2026-12-30")]).toRecord[Maybe]() })
            println(told { texts([("sku", " ")]).toRecord[Maybe]() })
            """,
            decls,
        ),
    )

    @Test
    fun `the errors are values, and more than twenty are not listed`() = assertEquals(
        "bad sku NoneOrdered\n[BadSku, NoneOrdered]\n20",
        main(
            """
            val wrong = texts([("sku", "x"), ("quantity", "0"), ("day", "2026-12-30")])
            println(recover({ wrong.toRecord[Order](); "good" }) { e: Invalid[Order] -> e.problems.map({ p -> match p.error { x: OrderError -> match x { BadSku -> "bad sku"; _ -> x.toString }; x: BuiltinError -> p.message } }).join(" ") })
            println(recover({ wrong.toRecord[Order](); "good" }) { e: Invalid[Order] -> e.errors[OrderError].toString })
            println(recover({ emptyMap().toRecord[Many](); 0 }) { e: Invalid[Many] -> e.problems.size }.toString)
            """,
            "$decls\nrecord Many(${(1..25).joinToString { "f$it: Int" }})",
        ),
    )

    @Test
    fun `JSON does not take texts for numbers`() = assertEquals(
        "i: expected Int, found \"3\"\nSome(\"\")",
        main(
            """
            println(told { "{\"i\": \"3\"}".parseJson[Maybe] })
            println(told { "{\"s\": \"\"}".parseJson[Maybe].s })
            """,
            decls,
        ),
    )

    @Test
    fun `what one text cannot be is an error`() {
        fun error(type: String, extra: String = "") = errors("record In(n: Int)\nvalue Tags(all: List[String])\nvalue Whole(b: In)\n${extra}record Bad(at: $type)\nfun f(m: Map[String, String]) = m.toRecord[Bad]()").map { it.substringAfter(' ') }
        val several = listOf("Bad cannot be made from texts: it is or contains a field that needs more than one text (in Bad.at)")
        for (type in listOf("List[Int]", "Map[String, Int]", "In", "Json", "Option[In]", "Option[List[Int]]", "Tags", "Whole")) assertEquals(several, error(type), type)
        assertEquals(listOf("Bad cannot be made from texts: it is or contains a Duration (in Bad.at)"), error("Duration"))
        for (type in listOf("Int", "List[Int]", "Name", "Option[One]")) assertEquals(
            listOf("$type cannot be made from texts: it is or contains no record with fields"),
            errors("value Name(s: String)\nrecord One(s: String)\nfun f(m: Map[String, String]) = m.toRecord[$type]()").map { it.substringAfter(' ') }, type,
        )
        assertEquals(1, errors("record One(s: String)\nfun f(m: Map[String, Int]) = m.toRecord[One]()").size)
        assertEquals(listOf("1:37 toRecord needs a type that is known here"), errors("fun f(m: Map[String, String]) = { m.toRecord; () }"))
    }
}
