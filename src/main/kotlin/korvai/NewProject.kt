package korvai

import java.io.File
import java.io.IOException

/** `korvai new`, which makes a small project that works, in a folder that is not there yet or empty. */
internal object NewProject {
    /** Gives the exit code, or null if [args] cannot be understood. */
    fun main(args: List<String>): Int? {
        val library = "--library" in args
        val folder = args.filter { it != "--library" }.singleOrNull()?.takeIf { !it.startsWith("-") && it.isNotBlank() } ?: return null
        val dir = File(folder).absoluteFile.normalize()
        if (dir.isFile || dir.list()?.isNotEmpty() == true) return 1.also { System.err.println("korvai: $folder is there already, and not empty") }
        // With a src/main.krv it would be a program.
        val name = Manifest.suggestion(dir.name).let { if (library && it == "main") "my_library" else it }
        val files = linkedMapOf(
            Manifest.NAME to "[project]\nname = \"$name\"\nkorvai = \"${Korvai.VERSION}\"\n",
            "src/${if (library) name else "main"}.krv" to if (library) LIBRARY else PROGRAM,
            // What korvai build makes.
            ".gitignore" to "/*.jar\n/*-libs/\n" + if (library) "" else "/$name\n",
        )
        try {
            for ((path, text) in files) File(dir, path).run {
                if (!parentFile.isDirectory && !parentFile.mkdirs()) throw IOException("cannot make the folder $parentFile")
                writeText(text)
            }
        } catch (e: IOException) {
            return 1.also { System.err.println("korvai: cannot make $folder: ${e.message}") }
        }
        println("made $folder with ${files.keys.first()} and ${files.keys.elementAt(1)}")
        println("to try it: cd $folder, and then korvai ${if (library) "test; other projects take it with korvai add <this folder>" else "run or korvai test"}")
        return 0
    }

    private val PROGRAM = """
        fun main() = println(greeting("korvai"))

        fun greeting(name: String): String = "hello, ${'$'}{name}"

        test "greets by name" {
          assert(greeting("ada") == "hello, ada")
        }
    """.trimIndent() + "\n"

    private val LIBRARY = """
        // What is pub is for those who use this library.
        pub fun greeting(name: String): String = "hello, ${'$'}{name}"

        test "greets by name" {
          assert(greeting("ada") == "hello, ada")
        }
    """.trimIndent() + "\n"
}
